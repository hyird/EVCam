#include "renderer.h"

#include "camera/camera_input.h"
#include "diagnostics/log.h"
#include "diagnostics/trace.h"
#include "encoder_surface.h"
#include "gpu_timing.h"
#include "hardware_frame.h"
#include "image_acquirer.h"
#include "preview_output.h"
#include "scene.h"

#include <utility>

namespace evcam {
namespace {

using Clock = std::chrono::steady_clock;

struct Preview {
    PreviewOutput output;
    PreviewOptions options;
    Correction correction;
    geometry::Quad quad{};
    bool coversScreen = true;
};

struct Camera {
    ImageAcquirer input;
    LensUniforms blindSpot;
    std::array<Preview, 2> previews;
    uint64_t boundFrameId = 0;

    // Keep preview reads local so the last owner never blocks merging native fds.
    // Bound retention per reader, not per window. Repeated draws of the same
    // image on this context need only their newest fence.
    struct PendingRead {
        std::shared_ptr<HardwareFrame> frame;
        std::shared_ptr<GpuFence> fence;
    };
    std::array<PendingRead, 2> reads;

    PendingRead* previewSlot() {
        PendingRead* free = nullptr;
        for (auto& read : reads) {
            if (read.frame == input.frame()) return &read;
            if (!read.frame) free = &read;
        }
        return free;
    }

    void collect(PreviewContext& egl, bool drain = false) {
        for (auto& read : reads) {
            if (!read.frame || (!drain && read.frame == input.frame())) continue;
            if (read.fence && *read.fence) {
                if (!egl.ensureCurrent()) return;
                if (!read.fence->ready()) {
                    if (!drain) continue;
                    read.fence->reset();
                    glFinish();
                }
            }
            read = {};
        }
    }
};

bool validSlot(int slot) {
    return slot >= 0 && slot < kCameraCount;
}

bool quadCoversScreen(const Correction& c) {
    return c.scaleX >= 1.f && c.scaleY >= 1.f &&
           c.translateX == 0.f && c.translateY == 0.f && c.rotation == 0.f;
}

}  // namespace

struct Renderer::Impl {
    // Constructed first so outputs and cached EGL images retire before eglTerminate.
    PreviewContext egl;
    ImageImportContext imports;
    SceneProgram scene;
    GpuTiming gpuTiming;
    std::shared_ptr<const LensPlan> sharedLenses;
    uint64_t lensRevision = 0;
    CameraImages images{};
    std::array<Camera, kCameraCount> cameras;
    PreviewOutput composite;
    WarningGate previewBusyWarnings;

    ~Impl() {
        if (!egl.ensureCurrent()) return;
        for (auto& camera : cameras) camera.collect(egl, true);
        for (auto& image : images) {
            if (image.texture) glDeleteTextures(1, &image.texture);
        }
        gpuTiming.release();
        scene.release();
    }

    bool initialize() {
        if (!egl.initialize()) return false;
        imports.display = egl.display();
        const char* eglExts = eglQueryString(egl.display(), EGL_EXTENSIONS);
        imports.nativeFenceSupported = hasExtension(eglExts, "EGL_ANDROID_native_fence_sync");
        const bool nativeRelease = EglExt::get().canExportFence(imports.nativeFenceSupported);
        imports.eglWaitSyncSupported = hasExtension(eglExts, "EGL_KHR_wait_sync");
        if (!EglExt::get().hasHardwareBufferImport()) {
            setError("Missing EGL_ANDROID_get_native_client_buffer / GL_OES_EGL_image");
            return false;
        }

        for (int i = 0; i < kCameraCount; ++i) images[i].lensSlot = i;
        if (!scene.initialize(GL_TEXTURE_EXTERNAL_OES, egl.clientVersion())) return false;
        gpuTiming.initialize("preview");
        const auto* vendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
        const auto* glRenderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
        const auto* version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
        const bool yuvSurfaceExt = hasExtension(eglExts, "EGL_EXT_yuv_surface");
        const bool yuvImageExt = hasExtension(eglExts, "EGL_EXT_image_dma_buf_import");
        logInfo("Renderer EGL initialized: gles=%d nativeFence=%d nativeRelease=%d eglWaitSync=%d yuvSurface=%d dmaBuf=%d gpu=\"%s / %s\" ver=\"%s\"",
                egl.clientVersion(), imports.nativeFenceSupported ? 1 : 0, nativeRelease, imports.eglWaitSyncSupported ? 1 : 0,
                yuvSurfaceExt ? 1 : 0, yuvImageExt ? 1 : 0,
                vendor ? vendor : "?", glRenderer ? glRenderer : "?", version ? version : "?");
        return true;
    }

    bool previewReady(unsigned mask) {
        for (int i = 0; i < kCameraCount; ++i) {
            if (!(mask & (1u << i)) || cameras[i].previewSlot()) continue;
            if (previewBusyWarnings.admit(Clock::now()))
                logWarn("Preview GPU reads busy: slot=%d; skipping preview only", i);
            return false;
        }
        return true;
    }

    bool bindPreviewTexture(int slot) {
        auto& camera = cameras[slot];
        const auto& frame = camera.input.frame();
        if (!images[slot].online || !frame || !frame->eglSlot) return false;
        if (camera.boundFrameId == frame->id) return true;
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, images[slot].texture);
        EglExt::get().imageTargetTexture2DOES(
            GL_TEXTURE_EXTERNAL_OES, static_cast<GLeglImageOES>(frame->eglSlot->image));
        if (!frame->eglSlot->isVerified(EglImageSlot::kVerifiedPreview)) {
            if (!glOk("glEGLImageTargetTexture2DOES")) return false;
            frame->eglSlot->markVerified(EglImageSlot::kVerifiedPreview);
        }
        camera.boundFrameId = frame->id;
        return true;
    }

    // A window swap is not a release fence for the camera textures. Protect
    // the draw before even attempting swap, including its surface-loss path.
    void finishPreview(unsigned mask) {
        if (!mask) return;
        auto fence = std::make_shared<GpuFence>(GpuFence::create(egl.display(), egl.clientVersion()));
        if (!*fence) {
            glFinish();  // A failed fence allocation cannot justify early reuse.
            return;
        }
        for (int i = 0; i < kCameraCount; ++i) {
            if (!(mask & (1u << i))) continue;
            auto& camera = cameras[i];
            auto& read = *camera.previewSlot();
            if (!read.frame) read.frame = camera.input.frame();
            read.fence = fence;
        }
    }
};

Renderer::Renderer() = default;
Renderer::~Renderer() = default;

bool Renderer::initialize() {
    impl_ = std::make_unique<Impl>();
    return impl_->initialize();
}

bool Renderer::supportsLut() const { return impl_->egl.clientVersion() >= 3; }

void Renderer::configure(const std::shared_ptr<const LensPlan>& lenses) {
    auto& r = *impl_;
    bool mainChanged = false;
    for (int i = 0; i < kCameraCount; ++i) {
        mainChanged |= r.images[i].profile != lenses->profiles[i];
        r.images[i].profile = lenses->profiles[i];
        r.cameras[i].blindSpot = lenses->profiles[kCameraCount + i];
    }
    r.scene.updateLenses(*lenses, kActiveLensSlots);
    r.sharedLenses = lenses;
    if (mainChanged) ++r.lensRevision;
}

bool Renderer::bindInput(int slot, std::shared_ptr<ImageReaderHandle> input) {
    if (!validSlot(slot) || !input || !input->reader) {
        setError("Missing AImageReader input for camera %d", slot);
        return false;
    }
    auto& r = *impl_;
    if (!r.egl.ensureCurrent()) return false;
    auto& image = r.images[slot];
    if (!image.texture) {
        image.texture = newTexture(GL_TEXTURE_EXTERNAL_OES);
        if (!image.texture) return false;
    }
    r.cameras[slot].collect(r.egl, true);
    r.cameras[slot].input.bind(std::move(input));
    r.cameras[slot].boundFrameId = 0;
    image.online = false;
    return true;
}

bool Renderer::destroyInput(int slot, const ImageReaderHandle* expected) {
    if (!validSlot(slot)) return false;
    auto& r = *impl_;
    if (!r.cameras[slot].input.detach(expected)) return false;
    r.cameras[slot].collect(r.egl, true);
    r.cameras[slot].boundFrameId = 0;
    auto& image = r.images[slot];
    if (image.texture) {
        if (r.egl.ensureCurrent()) glDeleteTextures(1, &image.texture);
        image.texture = 0;
    }
    image.online = false;
    return true;
}

std::optional<int64_t> Renderer::latch(int slot, int64_t arrivalNs) {
    ScopedTrace trace("EVCamRender::latch");
    if (!validSlot(slot)) return std::nullopt;
    auto& r = *impl_;
    auto& image = r.images[slot];
    if (!image.texture || (r.imports.nativeFenceSupported && !r.egl.ensureCurrent())) return std::nullopt;
    const auto timestamp = r.cameras[slot].input.latch(r.imports, arrivalNs);
    if (timestamp) image.online = true;
    return timestamp;
}

int64_t Renderer::inputTimestamp(int slot) const {
    if (!validSlot(slot) || !impl_) return 0;
    return impl_->cameras[slot].input.sensorTimestamp();
}

bool Renderer::setPreview(int slot, bool secondary, ANativeWindow* window, PreviewOptions options) {
    if (!validSlot(slot)) return false;
    auto& camera = impl_->cameras[slot];
    auto& preview = camera.previews[secondary ? 1 : 0];
    const bool changed = preview.output.window() != window;
    if (!preview.output.replace(impl_->egl, window)) return false;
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
    return impl_->composite.replace(impl_->egl, window);
}

std::unique_ptr<EncoderSurface> Renderer::prepareEncoder(int width, int height) {
    const auto& egl = impl_->egl;
    return std::make_unique<EncoderSurface>(egl.display(), egl.config(), egl.clientVersion(), width, height);
}

void Renderer::capture(CapturedInputs& bank) const {
    const auto& r = *impl_;
    bank.lenses = r.sharedLenses;
    bank.lensRevision = r.lensRevision;
    uint8_t mask = 0;
    for (int i = 0; i < kCameraCount; ++i) {
        const auto& frame = r.cameras[i].input.frame();
        if (r.images[i].online && frame) {
            bank.frames[i] = frame;
            mask |= static_cast<uint8_t>(1u << i);
        } else {
            bank.frames[i].reset();
        }
    }
    bank.enableMask = mask;
}

bool Renderer::expireInput(int slot, InputHealth::Time now) {
    auto& camera = impl_->cameras[slot];
    const bool expired = camera.input.expire(now);
    camera.collect(impl_->egl);
    if (!expired) return false;
    impl_->images[slot].online = false;
    return true;
}

InputHealth::Time Renderer::inputDeadline(int slot) const {
    return impl_->cameras[slot].input.deadline();
}

bool Renderer::hasPreview(int slot) const {
    const auto& targets = impl_->cameras[slot].previews;
    return targets[0].output.window() || targets[1].output.window();
}

unsigned Renderer::previewMask() const {
    unsigned mask = 0;
    for (int i = 0; i < kCameraCount; ++i) {
        if (hasPreview(i)) mask |= 1u << i;
    }
    return mask;
}

bool Renderer::hasComposite() const { return impl_->composite.window() != nullptr; }

bool Renderer::renderPreview(int slot, bool redraw) {
    ScopedTrace trace("EVCamRender::renderPreview");
    if (!validSlot(slot)) return false;
    auto& r = *impl_;
    auto& camera = r.cameras[slot];
    const bool online = r.images[slot].online;
    if (online && !r.previewReady(1u << slot)) return false;
    const auto now = Clock::now();
    bool drawn = false;
    for (std::size_t i = 0; i < camera.previews.size(); ++i) {
        auto& preview = camera.previews[i];
        auto& output = preview.output;
        if (!output.beginPreview(now, redraw, online)) continue;
        if (online) {
            if (!r.bindPreviewTexture(slot)) return false;
            if (!preview.coversScreen) glClear(GL_COLOR_BUFFER_BIT);
            const auto& image = r.images[slot];
            const bool blind = preview.options.useBlindSpotFisheye;
            const auto& profile = blind ? camera.blindSpot : image.profile;
            const int lensSlot = blind ? kCameraCount + slot : slot;
            r.gpuTiming.measure([&] { r.scene.previewCamera(image.texture, preview.quad, lensSlot, profile); });
            r.finishPreview(1u << slot);
        } else {
            r.scene.offlineBlit();
        }
        if (output.swap(slot, i == 1, online)) drawn = true;
    }
    return drawn;
}

bool Renderer::renderComposite() {
    ScopedTrace trace("EVCamRender::renderComposite");
    auto& r = *impl_;
    unsigned mask = 0;
    for (int i = 0; i < kCameraCount; ++i) {
        if (r.images[i].online) mask |= 1u << i;
    }
    if (!r.previewReady(mask) || !r.composite.begin()) return false;
    for (int i = 0; i < kCameraCount; ++i) {
        if ((mask & (1u << i)) && !r.bindPreviewTexture(i)) return false;
    }
    r.gpuTiming.measure([&] { r.scene.render(r.images); });
    r.finishPreview(mask);
    return r.composite.swap();
}

}  // namespace evcam
