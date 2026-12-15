#include "encoder_surface.h"
#include "recording/segment_writer.h"
#include "recording/gop_order.h"

#include <android/native_window.h>
#include <pthread.h>

#include <cstring>
#include <system_error>
#include <utility>

namespace evcam {
namespace {

// Only the encoding thread may block on a fence.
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

bool EncoderSurface::start(SegmentWriter& writer, WatermarkSource source, std::function<void()> resume) {
    // Allow the second codec to start while the first GOP is still draining.
    if (writer.window(1)) extraFrames_ = writer::GopOrder::kFrames;
    try {
        worker_ = std::thread(&EncoderSurface::run, this, std::ref(writer), source, std::move(resume));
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
    const char* extensions = eglQueryString(display_, EGL_EXTENSIONS);
    gpuWait_ = extensions && std::strstr(extensions, "EGL_KHR_wait_sync");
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

bool EncoderSurface::offer(Renderer& renderer, std::optional<int64_t> ptsNs, const SegmentWriter& writer, int64_t& dropped) {
    const auto selection = frames_.select(ptsNs);
    if (selection.dropped) ++dropped;
    if (selection.retired) {
        // This fence never reached the consumer. Subsequent writes are ordered
        // in the same producer GL stream, so destruction needs no client wait.
        eglDestroySyncKHR(display_, std::exchange(selection.retired->image.fence, EGL_NO_SYNC_KHR));
    }
    if (!selection.write) return true;
    if (extraFrames_) {
        // Measure lost capture time, not time spent sleeping on Render (it never waits).
        if (!writer.canSubmit()) {
            if (blockedSinceNs_ < 0) blockedSinceNs_ = selection.write->ptsNs;
            ++gopRejected_;
            ++dropped;
            return true;
        }
        if (blockedSinceNs_ >= 0) {
            gopWaitUs_ += (selection.write->ptsNs - blockedSinceNs_) / 1000;
            blockedSinceNs_ = -1;
        }
    }
    if (!backlog_.admit(selection.write->ptsNs, presented(), writer.dequeuedSamples(), extraFrames_)) {
        ++backlogRejected_;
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

bool EncoderSurface::waitForCapture(EGLSyncKHR fence) {
    // Queue a dependency in this context so the CPU can submit the mosaic
    // while the GPU is still copying camera images in the preview context.
    if (gpuWait_) {
        if (eglWaitSyncKHR(display_, fence, 0) == EGL_TRUE) {
            eglDestroySyncKHR(display_, fence);
            return true;
        }
        logInfo("Encoder GPU wait unavailable (EGL 0x%x), using client waits", eglGetError());
        gpuWait_ = false;
    }
    return awaitFence(display_, fence);
}

bool EncoderSurface::present(JNIEnv* env, EGLSurface surface, Frames::Frame& frame) {
    auto& capture = frame.image;
    if (!waitForCapture(std::exchange(capture.fence, EGL_NO_SYNC_KHR))) return false;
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
    capture.fence = read;
    ++presented_;
    return true;
}

void EncoderSurface::run(SegmentWriter& writer, WatermarkSource source, const std::function<void()>& resume) {
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamEncode"), nullptr};
    const bool attached = source.vm->AttachCurrentThread(&env, &args) == JNI_OK;
    pthread_setname_np(pthread_self(), "EVCamEncode");
    constexpr EGLint attributes[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    EGLContext context = EGL_NO_CONTEXT;
    std::array<EGLSurface, 2> surfaces{EGL_NO_SURFACE, EGL_NO_SURFACE};
    bool current = false;
    if (!attached) setError("Cannot attach encoding thread to the VM");
    else if ((context = eglCreateContext(display_, config_, shared_, attributes)) == EGL_NO_CONTEXT)
        eglFailure("eglCreateContext (encoder)");
    else {
        for (int i = 0; i < 2; ++i) {
            auto* window = writer.window(i);
            if (!window) break;
            surfaces[i] = eglCreateWindowSurface(display_, config_, window, nullptr);
            if (!surfaces[i]) {
                eglFailure("eglCreateWindowSurface (encoder)");
                break;
            }
        }
        if (surfaces[0] && (!writer.window(1) || surfaces[1])) {
            current = eglMakeCurrent(display_, surfaces[0], surfaces[0], context);
            if (!current) eglFailure("eglMakeCurrent (encoder)");
        }
    }

    const bool started = current && initialize(env, source.type);
    if (!started) writer.fault().record(RecordingStage::Present, lastError());
    {
        std::scoped_lock lock(initMutex_);
        ready_ = started;
        failed_ = !started;
    }
    initialized_.notify_one();
    if (started) {
        int active = 0;
        const auto submit = [&](Frames::Frame& frame) {
            const int lane = writer.submitInput(frame.ptsNs);
            if (lane < 0) {
                // Neither lane can start the next independent GOP yet. This
                // capture was never sampled, so no GPU read fence is needed.
                eglDestroySyncKHR(display_, std::exchange(frame.image.fence, EGL_NO_SYNC_KHR));
                ++skipped_;
                return true;
            }
            if (lane != active) {
                if (!eglMakeCurrent(display_, surfaces[lane], surfaces[lane], context))
                    return eglFailure("eglMakeCurrent (GOP switch)");
                active = lane;
            }
            return present(env, surfaces[lane], frame);
        };
        const auto finish = [this](Frames::Frame& frame) {
            if (!frame.image.fence) return true;
            return awaitFence(display_, std::exchange(frame.image.fence, EGL_NO_SYNC_KHR));
        };
        if (!frames_.consume(resume, submit, finish)) {
            writer.fault().record(RecordingStage::Present, lastError());
            failed_ = true;
            resume();
        }
    }
    if (current) {
        watermark_.release();
        scene_.release();
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    for (const auto surface : surfaces) {
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display_, surface);
    }
    if (context != EGL_NO_CONTEXT) eglDestroyContext(display_, context);
    eglReleaseThread();
    if (attached) {
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            setError("Recording watermark failed");
            writer.fault().record(RecordingStage::Present, lastError());
            failed_ = true;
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
