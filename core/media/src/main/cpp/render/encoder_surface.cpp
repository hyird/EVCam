#include "encoder_surface.h"

#include <android/native_window.h>
#include <pthread.h>

#include <system_error>
#include <utility>

namespace evcam {
namespace {

// Both directions of synchronization are paid for by the consumer. A bank
// is not returned to the producer until this context has finished reading it.
bool awaitFence(EGLDisplay display, EGLSyncKHR fence) {
    const EGLint result = eglClientWaitSyncKHR(display, fence, 0, 2'000'000'000);
    if (result == EGL_TIMEOUT_EXPIRED_KHR) setError("Timed out waiting for a recording fence");
    else if (result != EGL_CONDITION_SATISFIED_KHR) eglFailure("eglClientWaitSyncKHR");
    eglDestroySyncKHR(display, fence);
    return result == EGL_CONDITION_SATISFIED_KHR;
}

}  // namespace

EncoderSurface::EncoderSurface(EGLDisplay display, EGLConfig config, EGLContext shared, int width, int height)
    : display_(display), config_(config), shared_(shared), width_(width), height_(height) {}

EncoderSurface::~EncoderSurface() { stop(); }

bool EncoderSurface::start(ANativeWindow* window, WatermarkSource source, std::function<void()> resume) {
    try {
        worker_ = std::thread(&EncoderSurface::run, this, window, source, std::move(resume));
    } catch (const std::system_error& error) {
        setError("Cannot start encoder surface thread: %s", error.what());
        return false;
    }
    std::unique_lock lock(initMutex_);
    initialized_.wait(lock, [this] { return ready_ || failed(); });
    return ready_;
}

bool EncoderSurface::stop(const std::function<void()>& interrupt) {
    if (worker_.joinable()) {
        frames_.close();
        if (interrupt) {
            std::unique_lock lock(initMutex_);
            if (!initialized_.wait_for(lock, std::chrono::seconds(2), [this] { return finished_; })) {
                lock.unlock();
                failed_ = true;
                setError("Timed out presenting the final encoder input");
                interrupt();
            }
        }
        worker_.join();
    }
    return !failed();
}

bool EncoderSurface::initialize(JNIEnv* env, jclass watermark) {
    if (!scene_.initialize(GL_TEXTURE_2D) || !watermark_.initialize(env, watermark, width_, height_)) return false;
    for (auto& bank : frames_.banks()) {
        auto& input = bank.image;
        input.width = (width_ + 1) / 2;
        input.height = (height_ + 1) / 2;
        for (auto& image : input.images) {
            image.texture = newTexture(GL_TEXTURE_2D);
            if (!image.texture) return false;
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, input.width, input.height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        }
    }
    glViewport(0, 0, width_, height_);
    glFinish(); // One-time publication of texture storage, on the encoder thread only.
    return glOk("initialize shared capture banks");
}

void EncoderSurface::releaseInputs() {
    for (auto& bank : frames_.banks()) {
        auto& input = bank.image;
        if (input.fence) eglDestroySyncKHR(display_, input.fence);
        glDeleteFramebuffers(kCameraCount, input.framebuffers.data());
        for (auto& image : input.images) glDeleteTextures(1, &image.texture);
    }
}

bool EncoderSurface::offer(Renderer& renderer, std::optional<int64_t> ptsNs, int64_t dequeued, int64_t& dropped) {
    const auto selection = frames_.select(ptsNs);
    if (selection.dropped) ++dropped;
    if (selection.retired) {
        // This fence never reached the consumer. Subsequent writes are ordered
        // in the same producer GL stream, so destruction needs no client wait.
        eglDestroySyncKHR(display_, std::exchange(selection.retired->image.fence, EGL_NO_SYNC_KHR));
    }
    if (!selection.write) return true;
    if (!backlog_.admit(selection.write->ptsNs, presented(), dequeued)) {
        ++dropped;
        return true;
    }
    auto& input = selection.write->image;
    if (!renderer.capture(input)) return false;
    input.fence = eglCreateSyncKHR(display_, EGL_SYNC_FENCE_KHR, nullptr);
    if (!input.fence) return eglFailure("eglCreateSyncKHR (capture)");
    glFlush();
    frames_.submit();
    return true;
}

bool EncoderSurface::present(JNIEnv* env, EGLSurface surface, Frames::Frame& frame) {
    auto& capture = frame.image;
    if (!awaitFence(display_, std::exchange(capture.fence, EGL_NO_SYNC_KHR))) return false;
    scene_.render(capture.images);
    if (!watermark_.drawTime(env)) return false;
    if (!eglPresentationTimeANDROID(display_, surface, frame.ptsNs)) return eglFailure("eglPresentationTimeANDROID");
    const auto read = eglCreateSyncKHR(display_, EGL_SYNC_FENCE_KHR, nullptr);
    if (!read) return eglFailure("eglCreateSyncKHR (encoder)");
    // BufferQueue backpressure belongs exclusively to this thread.
    if (!eglSwapBuffers(display_, surface)) {
        eglFailure("eglSwapBuffers (encoder)");
        eglDestroySyncKHR(display_, read);
        return false;
    }
    ++presented_;
    return awaitFence(display_, read);
}

void EncoderSurface::run(ANativeWindow* window, WatermarkSource source, const std::function<void()>& resume) {
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamEncode"), nullptr};
    const bool attached = source.vm->AttachCurrentThread(&env, &args) == JNI_OK;
    pthread_setname_np(pthread_self(), "EVCamEncode");
    constexpr EGLint attributes[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    bool current = false;
    if (!attached) setError("Cannot attach encoding thread to the VM");
    else if ((context = eglCreateContext(display_, config_, shared_, attributes)) == EGL_NO_CONTEXT)
        eglFailure("eglCreateContext (encoder)");
    else if ((surface = eglCreateWindowSurface(display_, config_, window, nullptr)) == EGL_NO_SURFACE)
        eglFailure("eglCreateWindowSurface (encoder)");
    else if (!eglMakeCurrent(display_, surface, surface, context)) eglFailure("eglMakeCurrent (encoder)");
    else current = true;

    const bool started = current && initialize(env, source.type);
    {
        std::scoped_lock lock(initMutex_);
        ready_ = started;
        failed_ = !started;
    }
    initialized_.notify_one();
    if (started) {
        while (auto* frame = frames_.wait(resume)) {
            if (!present(env, surface, *frame)) {
                failed_ = true;
                resume();
                break;
            }
        }
    }
    if (current) {
        watermark_.release();
        scene_.release();
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    if (surface != EGL_NO_SURFACE) eglDestroySurface(display_, surface);
    if (context != EGL_NO_CONTEXT) eglDestroyContext(display_, context);
    eglReleaseThread();
    if (attached) {
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            setError("Recording watermark failed");
        }
        source.vm->DetachCurrentThread();
    }
    {
        std::scoped_lock lock(initMutex_);
        finished_ = true;
    }
    initialized_.notify_one();
}

}  // namespace evcam
