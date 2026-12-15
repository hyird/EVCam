#include "renderer.h"

#include "encoder_surface.h"
#include "frame_clock.h"
#include "scene.h"
#include "window_policy.h"

#include <GLES2/gl2ext.h>
#include <android/native_window.h>
#include <android/surface_texture.h>

#include <cinttypes>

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
};

struct Camera {
    ASurfaceTexture* input = nullptr;
    FrameClock clock;
    InputHealth health;
    LensUniforms blindSpot;
    uint64_t version = 0;
    std::array<Preview, 2> previews;
};

bool validSlot(int slot) {
    return slot >= 0 && slot < kCameraCount;
}

}  // namespace

struct Renderer::Impl {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface pbuffer = EGL_NO_SURFACE, current = EGL_NO_SURFACE;
    SceneProgram scene;
    CameraImages images{};
    std::array<Camera, kCameraCount> cameras;
    Window composite;

    ~Impl() {
        if (display == EGL_NO_DISPLAY) return;
        if (current != EGL_NO_SURFACE) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            current = EGL_NO_SURFACE;
        }
        for (auto& camera : cameras) {
            if (camera.input) ASurfaceTexture_release(camera.input);
            for (auto& preview : camera.previews) detach(preview.output);
        }
        detach(composite);
        if (pbuffer != EGL_NO_SURFACE) eglDestroySurface(display, pbuffer);
        // The encoder context has already joined; this frees the shared objects too.
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        eglTerminate(display);
        eglReleaseThread();
    }

    bool initialize() {
        const EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (d == EGL_NO_DISPLAY) return eglFailure("eglGetDisplay");
        if (!eglInitialize(d, nullptr, nullptr)) return eglFailure("eglInitialize");
        display = d;
        constexpr EGLint attributes[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_RECORDABLE_ANDROID, EGL_TRUE, EGL_NONE};
        EGLint count = 0;
        if (!eglChooseConfig(display, attributes, &config, 1, &count)) return eglFailure("eglChooseConfig");
        if (!count) {
            setError("No recordable GLES2 EGL configuration");
            return false;
        }
        constexpr EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttrs);
        if (context == EGL_NO_CONTEXT) return eglFailure("eglCreateContext");
        constexpr EGLint size[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        pbuffer = eglCreatePbufferSurface(display, config, size);
        if (pbuffer == EGL_NO_SURFACE) return eglFailure("eglCreatePbufferSurface");
        if (!makeCurrent(pbuffer)) return false;

        return scene.initialize(GL_TEXTURE_EXTERNAL_OES);
    }

    bool makeCurrent(EGLSurface surface) {
        if (current == surface) return true;
        if (!eglMakeCurrent(display, surface, surface, context)) return eglFailure("eglMakeCurrent");
        current = surface;
        return true;
    }

    void dropSurface(Window& output) {
        if (output.surface == EGL_NO_SURFACE) return;
        if (current == output.surface && !makeCurrent(pbuffer)) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            current = EGL_NO_SURFACE;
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
        // Retain only our acquired window lease, not the failed EGL binding.
        // A hide, replacement or explicit release cancels recovery via detach().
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
        }
        EGLint w, h;
        if (!eglQuerySurface(display, output.surface, EGL_WIDTH, &w) ||
            !eglQuerySurface(display, output.surface, EGL_HEIGHT, &h)) {
            eglFailure("eglQuerySurface");
            return failed(output);
        }
        if (w <= 0 || h <= 0) {
            output.timing.skip();
            return false;
        }
        glViewport(0, 0, w, h);
        return true;
    }

    bool swap(Window& output, int slot = -1, bool secondary = false) {
        if (!glOk(slot < 0 ? "render composite" : "render camera preview")) return failed(output);
        const auto start = Clock::now();
        const bool presented = eglSwapBuffers(display, output.surface);
        const auto end = Clock::now();
        const auto elapsed = end - start;
        if (const auto report = output.timing.record(end, elapsed)) {
            const char* target = slot < 0 ? "composite" : secondary ? "secondary" : "primary";
            logInfo("EGL swap %s slot=%d count=%u skips=%u p95Us=%" PRId64 " p99Us=%" PRId64 " maxUs=%" PRId64,
                    target, slot, report->count, report->skips, report->p95Us, report->p99Us, report->maxUs);
        }
        if (!presented) {
            eglFailure("eglSwapBuffers");
            return failed(output);
        }
        output.retry.presented();
        if (slot >= 0 && images[slot].online) output.backoff.presented(end, elapsed);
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
    for (int i = 0; i < kCameraCount; ++i) {
        Camera& camera = r.cameras[i];
        r.images[i].profile = LensUniforms::from(scene.main[i]);
        camera.blindSpot = LensUniforms::from(scene.blindSpot[i]);
    }
}

unsigned Renderer::createTexture(int slot) {
    if (!validSlot(slot)) return 0;
    const GLuint texture = newTexture(GL_TEXTURE_EXTERNAL_OES);
    if (!texture) return 0;
    destroyInput(slot);
    impl_->images[slot].texture = texture;
    return texture;
}

bool Renderer::bindInput(int slot, ASurfaceTexture* texture) {
    if (!validSlot(slot)) return false;
    auto& camera = impl_->cameras[slot];
    if (!impl_->images[slot].texture || !texture) {
        setError("Missing OES input or texture for camera %d", slot);
        return false;
    }
    // SurfaceTexture(textureId) already owns the GL attachment; no JNI reference is needed.
    if (camera.input == texture) return true;
    if (camera.input) ASurfaceTexture_release(camera.input);
    camera.input = texture;
    impl_->images[slot].online = false;
    camera.clock = {};
    camera.health = {};
    return true;
}

void Renderer::destroyInput(int slot) {
    if (!validSlot(slot)) return;
    auto& camera = impl_->cameras[slot];
    if (camera.input) ASurfaceTexture_release(camera.input);
    auto& image = impl_->images[slot];
    if (image.texture) glDeleteTextures(1, &image.texture);
    camera.input = nullptr;
    image.texture = 0;
    image.online = false;
    camera.health = {};
}

std::optional<int64_t> Renderer::latch(int slot, int64_t arrivalNs) {
    auto& camera = impl_->cameras[slot];
    if (!camera.input) return std::nullopt;
    const int status = ASurfaceTexture_updateTexImage(camera.input);
    if (status != 0) {
        setError("Camera %d updateTexImage failed (%d)", slot, status);
        return std::nullopt;
    }
    const auto timestamp = camera.clock.latch(ASurfaceTexture_getTimestamp(camera.input), arrivalNs);
    if (timestamp) {
        camera.health.received(InputHealth::Time(std::chrono::nanoseconds(arrivalNs)));
        ++camera.version;
        impl_->images[slot].online = true;
    }
    return timestamp;
}

bool Renderer::setPreview(int slot, bool secondary, ANativeWindow* window, PreviewOptions options) {
    if (!validSlot(slot)) return false;
    auto& camera = impl_->cameras[slot];
    auto& preview = camera.previews[secondary];
    const bool changed = preview.output.window != window;
    if (!impl_->replace(preview.output, window)) return false;
    if (changed || !window) preview.correction = {};
    preview.options = options;
    if (window) preview.quad = geometry::preview(slot, options, preview.correction);
    return true;
}

void Renderer::setCorrection(int slot, Correction correction) {
    if (!validSlot(slot)) return;
    auto& camera = impl_->cameras[slot];
    auto& secondary = camera.previews[1];
    secondary.correction = correction;
    secondary.quad = geometry::preview(slot, secondary.options, correction);
}

bool Renderer::setComposite(ANativeWindow* window) {
    return impl_->replace(impl_->composite, window);
}

std::unique_ptr<EncoderSurface> Renderer::prepareEncoder(int width, int height) {
    auto& r = *impl_;
    return std::make_unique<EncoderSurface>(r.display, r.config, r.context, width, height);
}

bool Renderer::capture(CapturedInputs& bank) {
    // An OES name is mutable: the next updateTexImage can replace its backing
    // buffer. Freeze only changed raw inputs. No layout, lens or text pass here.
    auto& r = *impl_;
    glViewport(0, 0, bank.width, bank.height);
    for (int i = 0; i < kCameraCount; ++i) {
        const auto& source = r.images[i];
        auto& target = bank.images[i];
        target.online = source.online;
        target.profile = source.profile;
        const auto version = r.cameras[i].version;
        if (!source.online || bank.versions[i] == version) continue;
        auto& framebuffer = bank.framebuffers[i];
        if (!framebuffer) {
            glGenFramebuffers(1, &framebuffer);
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target.texture, 0);
            if (!framebuffer || glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                glBindFramebuffer(GL_FRAMEBUFFER, 0);
                setError("Incomplete capture framebuffer for camera %d", i);
                return false;
            }
        } else {
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        }
        // Preserve the top-left origin of the external image in the 2D sampler.
        r.scene.camera(source.texture, geometry::kBlit, {});
        bank.versions[i] = version;
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return glOk("capture camera inputs");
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
    if (!validSlot(slot)) return false;
    auto& r = *impl_;
    auto& camera = r.cameras[slot];
    const bool online = camera.health.online();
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
            if (preview.quad.position != geometry::kScreen) glClear(GL_COLOR_BUFFER_BIT);
            const auto& image = r.images[slot];
            const auto& profile = preview.options.useBlindSpotFisheye ? camera.blindSpot : image.profile;
            r.scene.camera(image.texture, preview.quad, profile);
        } else {
            r.scene.offline(geometry::kBlit);
        }
        if (r.swap(output, slot, i == 1)) drawn = true;
    }
    return drawn;
}

bool Renderer::renderComposite() {
    auto& r = *impl_;
    if (!r.begin(r.composite)) return false;
    r.scene.render(r.images);
    return r.swap(r.composite);
}

}  // namespace evcam
