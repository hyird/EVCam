#include "renderer.h"

#include "camera/camera_input.h"
#include "encoder_surface.h"
#include "frame_clock.h"
#include "scene.h"
#include "trace.h"
#include "window_policy.h"

#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>
#include <poll.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cinttypes>
#include <utility>

namespace evcam {
namespace {

using geometry::Quad;
using Clock = std::chrono::steady_clock;

struct Window {
    ANativeWindow* window = nullptr;
    EGLSurface surface = EGL_NO_SURFACE;
    bool started = false;
    SurfaceRetry retry;
    PreviewBackoff backoff;
    SwapTiming timing;
};

struct Preview {
    Window output;
    PreviewOptions options;
    Correction correction;
    Quad quad{};
    bool coversScreen = true;
};

struct Camera {
    std::shared_ptr<ImageReaderHandle> input;
    HardwareBufferCache<std::shared_ptr<EglImageSlot>> imageCache;
    uint64_t imageCacheMisses = 0;
    uint64_t nextCacheMissWarn = 16;
    bool bufferFormatLogged = false;
    Clock::time_point nextFenceWarn{};
    std::shared_ptr<HardwareFrame> currentFrame;
    FrameClock clock;
    InputHealth health;
    LensUniforms blindSpot;
    std::atomic<int64_t> lastSensorNs{0};
    std::array<Preview, 2> previews;
};

const char* ahbFormatName(uint32_t format) {
    switch (format) {
        case AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM: return "RGBA_8888";
        case AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM: return "RGBX_8888";
        case AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM: return "RGB_888";
        case AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM: return "RGB_565";
        case AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420: return "YCbCr_420_888";
        case 0x22: return "IMPLEMENTATION_DEFINED";
        case 0x11: return "NV21";
        case 0x32315659: return "YV12";
        default: return "VENDOR_OR_OTHER";
    }
}

bool validSlot(int slot) {
    return slot >= 0 && slot < kCameraCount;
}

bool quadCoversScreen(const Correction& c) {
    return c.scaleX >= 1.f && c.scaleY >= 1.f &&
           c.translateX == 0.f && c.translateY == 0.f && c.rotation == 0.f;
}

}  // namespace

struct Renderer::Impl {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLContext context = EGL_NO_CONTEXT;
    int clientVersion = 2;
    int32_t viewportW = -1, viewportH = -1;
    bool nativeFenceSupported = false;
    bool eglWaitSyncSupported = false;
    EGLSurface pbuffer = EGL_NO_SURFACE, current = EGL_NO_SURFACE;
    SceneProgram scene;
    std::shared_ptr<const LensTable> sharedLenses = std::make_shared<LensTable>();
    uint64_t lensRevision = 1;
    uint64_t nextFrameId = 1;
    CameraImages images{};
    std::array<Camera, kCameraCount> cameras;
    Window composite;

    ~Impl() {
        if (display == EGL_NO_DISPLAY) return;
        const bool active = current != EGL_NO_SURFACE || makeCurrent(pbuffer);
        for (int i = 0; i < kCameraCount; ++i) {
            auto& camera = cameras[i];
            if (camera.input) camera.input->disableListener();
            camera.imageCache.clear();
            camera.currentFrame.reset();
            camera.input.reset();
            if (active && images[i].texture) {
                glDeleteTextures(1, &images[i].texture);
                images[i].texture = 0;
            }
            for (auto& preview : camera.previews) detach(preview.output);
        }
        if (active) scene.release();
        if (current != EGL_NO_SURFACE) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            current = EGL_NO_SURFACE;
        }
        detach(composite);
        if (pbuffer != EGL_NO_SURFACE) eglDestroySurface(display, pbuffer);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        eglTerminate(display);
        eglReleaseThread();
    }

    bool initialize() {
        const EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (d == EGL_NO_DISPLAY) return eglFailure("eglGetDisplay");
        if (!eglInitialize(d, nullptr, nullptr)) return eglFailure("eglInitialize");
        display = d;
        constexpr EGLint kEs3Bit = 0x00000040;  // EGL_OPENGL_ES3_BIT_KHR
        const auto tryCreate = [&](EGLint renderableBit, int version) {
            const EGLint attributes[] = {
                EGL_RENDERABLE_TYPE, renderableBit, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                EGL_RECORDABLE_ANDROID, EGL_TRUE, EGL_NONE};
            EGLint count = 0;
            if (!eglChooseConfig(display, attributes, &config, 1, &count) || !count) return false;
            const EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, version, EGL_NONE};
            context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttrs);
            if (context == EGL_NO_CONTEXT) return false;
            clientVersion = version;
            return true;
        };
        if (!tryCreate(kEs3Bit, 3) && !tryCreate(EGL_OPENGL_ES2_BIT, 2)) {
            setError("No recordable GLES3/GLES2 EGL configuration");
            return false;
        }
        constexpr EGLint size[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        pbuffer = eglCreatePbufferSurface(display, config, size);
        if (pbuffer == EGL_NO_SURFACE) return eglFailure("eglCreatePbufferSurface");
        if (!makeCurrent(pbuffer)) return false;

        const char* eglExts = eglQueryString(display, EGL_EXTENSIONS);
        nativeFenceSupported = hasExtension(eglExts, "EGL_ANDROID_native_fence_sync");
        eglWaitSyncSupported = hasExtension(eglExts, "EGL_KHR_wait_sync");
        if (!EglExt::get().hasHardwareBufferImport()) {
            setError("Missing EGL_ANDROID_get_native_client_buffer / GL_OES_EGL_image");
            return false;
        }

        for (int i = 0; i < kCameraCount; ++i) images[i].lensSlot = i;
        if (!scene.initialize(GL_TEXTURE_EXTERNAL_OES, clientVersion)) return false;
        const auto* vendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
        const auto* glRenderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
        const auto* version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
        const bool yuvSurfaceExt = hasExtension(eglExts, "EGL_EXT_yuv_surface");
        const bool yuvImageExt = hasExtension(eglExts, "EGL_EXT_image_dma_buf_import");
        logInfo("Renderer EGL initialized: gles=%d nativeFence=%d eglWaitSync=%d yuvSurface=%d dmaBuf=%d gpu=\"%s / %s\" ver=\"%s\"",
                clientVersion, nativeFenceSupported ? 1 : 0, eglWaitSyncSupported ? 1 : 0,
                yuvSurfaceExt ? 1 : 0, yuvImageExt ? 1 : 0,
                vendor ? vendor : "?", glRenderer ? glRenderer : "?", version ? version : "?");
        return true;
    }

    bool makeCurrent(EGLSurface surface) {
        if (current == surface) return true;
        if (!eglMakeCurrent(display, surface, surface, context)) return eglFailure("eglMakeCurrent");
        current = surface;
        return true;
    }

    void dropSurface(Window& output) {
        if (output.surface == EGL_NO_SURFACE) return;
        if (current == output.surface) {
            viewportW = viewportH = -1;
            if (!makeCurrent(pbuffer)) {
                eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                current = EGL_NO_SURFACE;
            }
        }
        eglDestroySurface(display, output.surface);
        output.surface = EGL_NO_SURFACE;
        output.started = false;
    }

    void detach(Window& output) {
        if (!output.window) return;
        dropSurface(output);
        ANativeWindow_release(output.window);
        output = {};
    }

    bool replace(Window& output, ANativeWindow* window) {
        if (!window) {
            detach(output);
            return true;
        }
        if (output.window == window && output.surface != EGL_NO_SURFACE) return true;
        const EGLSurface surface = eglCreateWindowSurface(display, config, window, nullptr);
        if (surface == EGL_NO_SURFACE) return eglFailure("eglCreateWindowSurface");
        ANativeWindow_acquire(window);
        detach(output);
        output.window = window;
        output.surface = surface;
        return true;
    }

    bool failed(Window& output) {
        dropSurface(output);
        output.backoff = {};
        if (!output.retry.failed(Clock::now())) detach(output);
        return false;
    }

    bool begin(Window& output) {
        if (!output.window) return false;
        if (output.surface == EGL_NO_SURFACE) {
            if (!output.retry.ready(Clock::now())) {
                output.timing.skip();
                return false;
            }
            if (ANativeWindow_getWidth(output.window) <= 0 || ANativeWindow_getHeight(output.window) <= 0) {
                detach(output);
                return false;
            }
            output.surface = eglCreateWindowSurface(display, config, output.window, nullptr);
            if (output.surface == EGL_NO_SURFACE) {
                eglFailure("eglCreateWindowSurface");
                return failed(output);
            }
        }
        if (!makeCurrent(output.surface)) return failed(output);
        if (!output.started) {
            // Camera arrivals drive rendering; do not wait an extra vsync per target.
            if (!eglSwapInterval(display, 0)) {
                eglFailure("eglSwapInterval");
                return failed(output);
            }
            output.started = true;
            viewportW = viewportH = -1;
        }
        // Query ANativeWindow directly to bypass per-frame libEGL display lock + surface table
        // lookups, falling back to eglQuerySurface only if the native window reports <= 0.
        int32_t w = ANativeWindow_getWidth(output.window);
        int32_t h = ANativeWindow_getHeight(output.window);
        if (w <= 0 || h <= 0) {
            EGLint eglW = 0, eglH = 0;
            if (!eglQuerySurface(display, output.surface, EGL_WIDTH, &eglW) ||
                !eglQuerySurface(display, output.surface, EGL_HEIGHT, &eglH)) {
                eglFailure("eglQuerySurface");
                return failed(output);
            }
            w = eglW;
            h = eglH;
        }
        if (w <= 0 || h <= 0) {
            output.timing.skip();
            return false;
        }
        if (viewportW != w || viewportH != h) {
            glViewport(0, 0, w, h);
            viewportW = w;
            viewportH = h;
        }
        return true;
    }

    bool swap(Window& output, int slot = -1, bool secondary = false) {
        if (!glOk(slot < 0 ? "render composite" : "render camera preview")) return failed(output);
        const auto start = Clock::now();
        const bool presented = eglSwapBuffers(display, output.surface);
        const auto end = Clock::now();
        const auto elapsed = end - start;
        const char* target = slot < 0 ? "composite" : secondary ? "secondary" : "primary";
        if (const auto report = output.timing.record(end, elapsed)) {
            if (report->p99Us >= 16'000 || report->skips > 0) {
                logWarn("EGL swap %s slot=%d count=%u skips=%u p95Us=%" PRId64 " p99Us=%" PRId64 " maxUs=%" PRId64,
                        target, slot, report->count, report->skips, report->p95Us, report->p99Us, report->maxUs);
            } else {
                logInfo("EGL swap %s slot=%d count=%u skips=%u p95Us=%" PRId64 " p99Us=%" PRId64 " maxUs=%" PRId64,
                        target, slot, report->count, report->skips, report->p95Us, report->p99Us, report->maxUs);
            }
        }
        if (!presented) {
            eglFailure("eglSwapBuffers");
            return failed(output);
        }
        output.retry.presented();
        if (slot >= 0 && images[slot].online) {
            const auto transition = output.backoff.presented(end, elapsed);
            const int64_t swapUs = std::chrono::duration_cast<std::chrono::microseconds>(elapsed).count();
            if (transition == PreviewBackoff::Transition::Entered) {
                logWarn("Preview backoff entered: %s slot=%d swapUs=%" PRId64 " delayMs=%" PRId64,
                        target, slot, swapUs, output.backoff.delayMs());
            } else if (transition == PreviewBackoff::Transition::Recovered) {
                logInfo("Preview backoff recovered: %s slot=%d swapUs=%" PRId64, target, slot, swapUs);
            }
        }
        return true;
    }
};

Renderer::Renderer() = default;
Renderer::~Renderer() = default;

bool Renderer::initialize() {
    impl_ = std::make_unique<Impl>();
    return impl_->initialize();
}

void Renderer::configure(const Scene& scene) {
    auto& r = *impl_;
    auto nextTable = std::make_shared<LensTable>();
    for (int i = 0; i < kCameraCount; ++i) {
        Camera& camera = r.cameras[i];
        r.images[i].profile = LensUniforms::from(scene.main[i]);
        r.images[i].lensSlot = i;
        camera.blindSpot = LensUniforms::from(scene.blindSpot[i]);
        (*nextTable)[i] = r.images[i].profile;
        (*nextTable)[kCameraCount + i] = camera.blindSpot;
    }
    (*nextTable)[kIdentityLensSlot] = {};
    r.scene.updateLenses(*nextTable);
    r.sharedLenses = std::move(nextTable);
    ++r.lensRevision;
}

bool Renderer::bindInput(int slot, std::shared_ptr<ImageReaderHandle> input) {
    if (!validSlot(slot) || !input || !input->reader) {
        setError("Missing AImageReader input for camera %d", slot);
        return false;
    }
    auto& r = *impl_;
    if (r.current == EGL_NO_SURFACE && !r.makeCurrent(r.pbuffer)) return false;
    auto& image = r.images[slot];
    if (!image.texture) {
        image.texture = newTexture(GL_TEXTURE_EXTERNAL_OES);
        if (!image.texture) return false;
    }
    auto& camera = r.cameras[slot];
    if (camera.input && camera.input != input) camera.input->disableListener();
    camera.imageCache.clear();
    camera.imageCacheMisses = 0;
    camera.nextCacheMissWarn = 16;
    camera.bufferFormatLogged = false;
    camera.nextFenceWarn = {};
    camera.currentFrame.reset();
    camera.input = std::move(input);
    camera.clock = {};
    camera.health = {};
    camera.lastSensorNs.store(0, std::memory_order_release);
    image.online = false;
    return true;
}

bool Renderer::destroyInput(int slot, const ImageReaderHandle* expected) {
    if (!validSlot(slot)) return false;
    auto& r = *impl_;
    auto& camera = r.cameras[slot];
    if (expected && camera.input.get() != expected) return false;
    if (camera.input) camera.input->disableListener();
    camera.imageCache.clear();
    camera.currentFrame.reset();
    camera.input.reset();
    camera.clock = {};
    camera.health = {};
    camera.lastSensorNs.store(0, std::memory_order_release);
    auto& image = r.images[slot];
    if (image.texture) {
        if (r.current != EGL_NO_SURFACE || r.makeCurrent(r.pbuffer)) {
            glDeleteTextures(1, &image.texture);
        }
        image.texture = 0;
    }
    image.online = false;
    return true;
}

std::optional<int64_t> Renderer::latch(int slot, int64_t arrivalNs) {
    ScopedTrace trace("EVCamRender::latch");
    if (!validSlot(slot)) return std::nullopt;
    auto& r = *impl_;
    auto& camera = r.cameras[slot];
    if (!camera.input || !camera.input->reader || !r.images[slot].texture) return std::nullopt;
    if (r.current == EGL_NO_SURFACE && !r.makeCurrent(r.pbuffer)) return std::nullopt;

    AImage* rawImage = nullptr;
    int fenceFd = -1;
    const media_status_t status = AImageReader_acquireLatestImageAsync(
        camera.input->reader, &rawImage, &fenceFd);
    if (status == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) return std::nullopt;
    if (status != AMEDIA_OK || !rawImage) {
        if (fenceFd >= 0) close(fenceFd);
        if (rawImage) AImage_delete(rawImage);
        setError("Camera %d acquireLatestImageAsync failed (%d)", slot, status);
        return std::nullopt;
    }

    auto frame = std::make_shared<HardwareFrame>();
    frame->owner = camera.input;
    frame->image = rawImage;
    frame->display = r.display;
    frame->id = r.nextFrameId++;

    const auto& ext = EglExt::get();
    if (fenceFd >= 0) {
        EGLSyncKHR sync = EGL_NO_SYNC_KHR;
        if (r.nativeFenceSupported && ext.createSyncKHR && ext.destroySyncKHR) {
            const EGLint attrs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, fenceFd, EGL_NONE};
            sync = ext.createSyncKHR(r.display, EGL_SYNC_NATIVE_FENCE_ANDROID, attrs);
        }
        if (sync != EGL_NO_SYNC_KHR) {
            // EGL now owns fenceFd. Keep sync on HardwareFrame if GPU-waited so the
            // independent encoder context also waits on the ISP fence without CPU stall.
            frame->acquireSync = sync;
            if (!(r.eglWaitSyncSupported && ext.waitSyncKHR &&
                  ext.waitSyncKHR(r.display, sync, 0) == EGL_TRUE)) {
                const auto waitStart = Clock::now();
                if (ext.clientWaitSyncKHR) {
                    ext.clientWaitSyncKHR(r.display, sync, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR,
                                          2'000'000'000ULL);
                }
                const auto waitEnd = Clock::now();
                const int64_t waitUs = std::chrono::duration_cast<std::chrono::microseconds>(
                    waitEnd - waitStart).count();
                if (waitUs >= 5'000 && waitEnd >= camera.nextFenceWarn) {
                    logWarn("Camera %d ISP fence CPU clientWait: %" PRId64 " us", slot, waitUs);
                    camera.nextFenceWarn = waitEnd + std::chrono::seconds(5);
                }
                ext.destroySyncKHR(r.display, std::exchange(frame->acquireSync, EGL_NO_SYNC_KHR));
            }
        } else {
            const auto waitStart = Clock::now();
            pollfd pfd{.fd = fenceFd, .events = POLLIN, .revents = 0};
            TEMP_FAILURE_RETRY(poll(&pfd, 1, 2000));
            close(fenceFd);
            const auto waitEnd = Clock::now();
            const int64_t waitUs = std::chrono::duration_cast<std::chrono::microseconds>(
                waitEnd - waitStart).count();
            if (waitUs >= 5'000 && waitEnd >= camera.nextFenceWarn) {
                logWarn("Camera %d ISP fence poll fallback: %" PRId64 " us", slot, waitUs);
                camera.nextFenceWarn = waitEnd + std::chrono::seconds(5);
            }
        }
    }

    int64_t sensorNs = 0;
    if (AImage_getTimestamp(rawImage, &sensorNs) != AMEDIA_OK) {
        setError("Camera %d AImage_getTimestamp failed", slot);
        return std::nullopt;
    }
    AHardwareBuffer* ahb = nullptr;
    if (AImage_getHardwareBuffer(rawImage, &ahb) != AMEDIA_OK || !ahb) {
        setError("Camera %d AImage_getHardwareBuffer failed", slot);
        return std::nullopt;
    }
    if (!camera.bufferFormatLogged) {
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(ahb, &desc);
        camera.bufferFormatLogged = true;
        logInfo("Camera %d AHardwareBuffer: %ux%u stride=%u layers=%u format=0x%x(%s) usage=0x%" PRIx64,
                slot, desc.width, desc.height, desc.stride, desc.layers,
                desc.format, ahbFormatName(desc.format), static_cast<uint64_t>(desc.usage));
    }
    auto cachedSlot = camera.imageCache.findOrCreate(ahb, [&]() -> std::shared_ptr<EglImageSlot> {
        ++camera.imageCacheMisses;
        if (camera.imageCacheMisses >= camera.nextCacheMissWarn) {
            logWarn("Camera %d EGLImage cache churn: misses=%" PRIu64 " hits=%" PRIu64,
                    slot, camera.imageCacheMisses, static_cast<uint64_t>(camera.imageCache.hits()));
            camera.nextCacheMissWarn *= 2;
        }
        const EGLClientBuffer clientBuf = ext.getNativeClientBufferANDROID(ahb);
        if (!clientBuf) {
            eglFailure("eglGetNativeClientBufferANDROID");
            return nullptr;
        }
        constexpr EGLint kImageAttrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        const EGLImageKHR image = ext.createImageKHR(
            r.display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, clientBuf, kImageAttrs);
        if (image == EGL_NO_IMAGE_KHR) {
            eglFailure("eglCreateImageKHR");
            return nullptr;
        }
        return std::make_shared<EglImageSlot>(r.display, image);
    });
    if (!cachedSlot) return std::nullopt;
    frame->eglSlot = std::move(cachedSlot);
    frame->eglImage = frame->eglSlot->image;

    glBindTexture(GL_TEXTURE_EXTERNAL_OES, r.images[slot].texture);
    ext.imageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, static_cast<GLeglImageOES>(frame->eglImage));
    if (camera.imageCache.hits() == 0 && !glOk("glEGLImageTargetTexture2DOES")) return std::nullopt;

    camera.currentFrame = std::move(frame);
    const auto timestamp = camera.clock.latch(sensorNs, arrivalNs);
    if (timestamp) {
        camera.lastSensorNs.store(sensorNs, std::memory_order_release);
        camera.health.received(InputHealth::Time(std::chrono::nanoseconds(arrivalNs)));
        r.images[slot].online = true;
    }
    return timestamp;
}

int64_t Renderer::inputTimestamp(int slot) const {
    if (!validSlot(slot) || !impl_) return 0;
    return impl_->cameras[slot].lastSensorNs.load(std::memory_order_acquire);
}

bool Renderer::setPreview(int slot, bool secondary, ANativeWindow* window, PreviewOptions options) {
    if (!validSlot(slot)) return false;
    auto& camera = impl_->cameras[slot];
    auto& preview = camera.previews[secondary ? 1 : 0];
    const bool changed = preview.output.window != window;
    if (!impl_->replace(preview.output, window)) return false;
    if (changed || !window || !options.useBlindSpotFisheye) preview.correction = {};
    preview.options = options;
    if (window) {
        preview.quad = geometry::preview(slot, options, preview.correction);
        preview.coversScreen = quadCoversScreen(preview.correction);
    }
    return true;
}

void Renderer::setCorrection(int slot, bool secondary, Correction correction) {
    if (!validSlot(slot)) return;
    auto& camera = impl_->cameras[slot];
    auto& target = camera.previews[secondary ? 1 : 0];
    target.correction = correction;
    target.quad = geometry::preview(slot, target.options, correction);
    target.coversScreen = quadCoversScreen(correction);
}

bool Renderer::setComposite(ANativeWindow* window) {
    return impl_->replace(impl_->composite, window);
}

std::unique_ptr<EncoderSurface> Renderer::prepareEncoder(int width, int height) {
    auto& r = *impl_;
    return std::make_unique<EncoderSurface>(r.display, r.config, r.clientVersion, width, height);
}

void Renderer::capture(CapturedInputs& bank) const {
    const auto& r = *impl_;
    bank.lenses = r.sharedLenses;
    bank.lensRevision = r.lensRevision;
    uint8_t mask = 0;
    for (int i = 0; i < kCameraCount; ++i) {
        if (r.images[i].online && r.cameras[i].currentFrame) {
            bank.frames[i] = r.cameras[i].currentFrame;
            mask |= static_cast<uint8_t>(1u << i);
        } else {
            bank.frames[i].reset();
        }
    }
    bank.enableMask = mask;
}

bool Renderer::expireInput(int slot, InputHealth::Time now) {
    if (!impl_->cameras[slot].health.expire(now)) return false;
    impl_->images[slot].online = false;
    return true;
}

InputHealth::Time Renderer::inputDeadline(int slot) const {
    return impl_->cameras[slot].health.deadline();
}

bool Renderer::hasPreview(int slot) const {
    const auto& targets = impl_->cameras[slot].previews;
    return targets[0].output.window || targets[1].output.window;
}

bool Renderer::hasComposite() const { return impl_->composite.window != nullptr; }

bool Renderer::renderPreview(int slot, bool redraw) {
    ScopedTrace trace("EVCamRender::renderPreview");
    if (!validSlot(slot)) return false;
    auto& r = *impl_;
    auto& camera = r.cameras[slot];
    const bool online = camera.health.online() && r.images[slot].online;
    const auto now = Clock::now();
    bool drawn = false;
    for (std::size_t i = 0; i < camera.previews.size(); ++i) {
        auto& preview = camera.previews[i];
        auto& output = preview.output;
        if (!output.window) continue;
        if (!output.backoff.admit(now, redraw, online)) {
            output.timing.skip();
            continue;
        }
        if (!r.begin(output)) continue;
        if (online) {
            if (!preview.coversScreen) glClear(GL_COLOR_BUFFER_BIT);
            const auto& image = r.images[slot];
            const bool blind = preview.options.useBlindSpotFisheye;
            const auto& profile = blind ? camera.blindSpot : image.profile;
            const int lensSlot = blind ? kCameraCount + slot : slot;
            r.scene.previewCamera(image.texture, preview.quad, lensSlot, profile);
        } else {
            r.scene.offlineBlit();
        }
        if (r.swap(output, slot, i == 1)) drawn = true;
    }
    return drawn;
}

bool Renderer::renderComposite() {
    ScopedTrace trace("EVCamRender::renderComposite");
    auto& r = *impl_;
    if (!r.begin(r.composite)) return false;
    r.scene.render(r.images);
    return r.swap(r.composite);
}

}  // namespace evcam
