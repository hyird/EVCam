#include "preview_output.h"

#include "diagnostics/log.h"
#include "gl.h"

#include <cinttypes>

namespace evcam {
namespace {
using Clock = TimingWindow::Clock;

bool previewSurfaceFailure(const char* operation) {
    const EGLint error = eglGetError();
    if (error == EGL_BAD_ALLOC || error == EGL_BAD_NATIVE_WINDOW || error == EGL_BAD_SURFACE) {
        logWarn("%s transient surface loss (EGL 0x%x); dropping surface", operation, error);
    } else {
        setError("%s failed (EGL 0x%x)", operation, error);
    }
    return false;
}
}  // namespace

PreviewContext::~PreviewContext() {
    if (display_ == EGL_NO_DISPLAY) return;
    if (current_ != EGL_NO_SURFACE) unbind();
    if (pbuffer_ != EGL_NO_SURFACE) eglDestroySurface(display_, pbuffer_);
    if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
    eglTerminate(display_);
    eglReleaseThread();
}

bool PreviewContext::initialize() {
    const EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (d == EGL_NO_DISPLAY) return eglFailure("eglGetDisplay");
    if (!eglInitialize(d, nullptr, nullptr)) return eglFailure("eglInitialize");
    display_ = d;
    constexpr EGLint kEs3Bit = 0x00000040;  // EGL_OPENGL_ES3_BIT_KHR
    const auto tryCreate = [&](EGLint renderableBit, int version) {
        const EGLint attributes[] = {
            EGL_RENDERABLE_TYPE, renderableBit, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_RECORDABLE_ANDROID, EGL_TRUE, EGL_NONE};
        EGLint count = 0;
        if (!eglChooseConfig(display_, attributes, &config_, 1, &count) || !count) return false;
        const EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, version, EGL_NONE};
        context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, contextAttrs);
        if (context_ == EGL_NO_CONTEXT) return false;
        clientVersion_ = version;
        return true;
    };
    if (!tryCreate(kEs3Bit, 3) && !tryCreate(EGL_OPENGL_ES2_BIT, 2)) {
        setError("No recordable GLES3/GLES2 EGL configuration");
        return false;
    }
    constexpr EGLint size[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    pbuffer_ = eglCreatePbufferSurface(display_, config_, size);
    if (pbuffer_ == EGL_NO_SURFACE) return eglFailure("eglCreatePbufferSurface");
    return makeCurrent(pbuffer_);
}

bool PreviewContext::ensureCurrent() {
    return current_ != EGL_NO_SURFACE || (pbuffer_ != EGL_NO_SURFACE && makeCurrent(pbuffer_));
}

bool PreviewContext::makeCurrent(EGLSurface surface, bool windowSurface) {
    if (current_ == surface) return true;
    if (!eglMakeCurrent(display_, surface, surface, context_))
        return windowSurface ? previewSurfaceFailure("eglMakeCurrent") : eglFailure("eglMakeCurrent");
    current_ = surface;
    return true;
}

void PreviewContext::unbind() {
    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    current_ = EGL_NO_SURFACE;
}

void PreviewContext::destroySurface(EGLSurface surface) {
    if (current_ == surface) {
        invalidateViewport();
        if (!makeCurrent(pbuffer_)) unbind();
    }
    eglDestroySurface(display_, surface);
}

void PreviewContext::viewport(int32_t width, int32_t height) {
    if (viewportW_ == width && viewportH_ == height) return;
    glViewport(0, 0, width, height);
    viewportW_ = width;
    viewportH_ = height;
}

PreviewOutput::~PreviewOutput() {
    detach();
}

void PreviewOutput::dropSurface() {
    if (surface_ == EGL_NO_SURFACE) return;
    context_->destroySurface(surface_);
    surface_ = EGL_NO_SURFACE;
    started_ = false;
}

void PreviewOutput::detach() {
    if (!window_) return;
    dropSurface();
    context_->outputs_.lost(bit_, false);
    window_.reset();
    context_ = nullptr;
    retry_ = {};
    backoff_ = {};
    timing_ = {};
}

bool PreviewOutput::bind(PreviewContext& context, unsigned bit, ANativeWindow* window) {
    if (!window) {
        detach();
        return true;
    }
    if (window_.get() == window) return true;
    if (!context.outputs_.bind(bit)) {
        setError("Preview output 0x%x already bound; detach before replacement", bit);
        return false;
    }
    surface_ = eglCreateWindowSurface(context.display(), context.config(), window, nullptr);
    if (surface_ == EGL_NO_SURFACE) {
        context.outputs_.lost(bit, false);
        return eglFailure("eglCreateWindowSurface");
    }
    context_ = &context;
    bit_ = bit;
    window_ = retainWindow(window);
    return true;
}

bool PreviewOutput::failed() {
    dropSurface();
    backoff_ = {};
    if (retry_.failed(Clock::now())) {
        context_->outputs_.lost(bit_, true);
    } else {
        logWarn("Preview output 0x%x exhausted surface retries; detaching", bit_);
        detach();
    }
    return false;
}

bool PreviewOutput::beginPreview(Clock::time_point now, bool redraw, bool online) {
    if (!window_) return false;
    if (!backoff_.admit(now, redraw, online)) {
        timing_.skip();
        return false;
    }
    return begin();
}

bool PreviewOutput::begin() {
    if (!window_) return false;
    const auto display = context_->display();
    if (surface_ == EGL_NO_SURFACE) {
        if (!retry_.ready(Clock::now())) {
            timing_.skip();
            return false;
        }
        if (ANativeWindow_getWidth(window_.get()) <= 0 || ANativeWindow_getHeight(window_.get()) <= 0) {
            detach();
            return false;
        }
        surface_ = eglCreateWindowSurface(display, context_->config(), window_.get(), nullptr);
        if (surface_ == EGL_NO_SURFACE) {
            previewSurfaceFailure("eglCreateWindowSurface");
            return failed();
        }
    }
    if (!context_->makeCurrent(surface_, true)) return failed();
    if (!started_) {
        // Camera arrivals drive rendering; do not wait an extra vsync per target.
        if (!eglSwapInterval(display, 0)) {
            previewSurfaceFailure("eglSwapInterval");
            return failed();
        }
        started_ = true;
        context_->invalidateViewport();
    }
    // Prefer the native dimensions to avoid libEGL's display lock on every frame.
    int32_t width = ANativeWindow_getWidth(window_.get());
    int32_t height = ANativeWindow_getHeight(window_.get());
    if (width <= 0 || height <= 0) {
        if (!eglQuerySurface(display, surface_, EGL_WIDTH, &width) ||
            !eglQuerySurface(display, surface_, EGL_HEIGHT, &height)) {
            previewSurfaceFailure("eglQuerySurface");
            return failed();
        }
    }
    if (width <= 0 || height <= 0) return failed();
    context_->viewport(width, height);
    return true;
}

bool PreviewOutput::swap(int slot, bool secondary, bool online) {
    if (!glOk(slot < 0 ? "render composite" : "render camera preview")) return failed();
    const auto start = Clock::now();
    const bool presented = eglSwapBuffers(context_->display(), surface_);
    const auto end = Clock::now();
    const auto elapsed = end - start;
    const char* target = slot < 0 ? "composite" : secondary ? "secondary" : "primary";
    if (const auto report = timing_.record(end, elapsed)) {
        const auto log = report->p99Us >= 16'000 || report->skips > 0 ? logWarn : logInfo;
        log("EGL swap %s slot=%d count=%u skips=%u p95Us=%" PRId64 " p99Us=%" PRId64 " maxUs=%" PRId64,
            target, slot, report->count, report->skips, report->p95Us, report->p99Us, report->maxUs);
    }
    if (!presented) {
        previewSurfaceFailure("eglSwapBuffers");
        return failed();
    }
    context_->outputs_.presented(bit_);
    retry_.presented();
    if (slot >= 0 && online) {
        const auto transition = backoff_.presented(end, elapsed);
        if (transition == PreviewBackoff::Transition::Entered) {
            logWarn("Preview backoff entered: %s slot=%d swapUs=%" PRId64 " delayMs=%" PRId64,
                    target, slot, elapsedUs(elapsed), backoff_.delayMs());
        } else if (transition == PreviewBackoff::Transition::Recovered) {
            logInfo("Preview backoff recovered: %s slot=%d swapUs=%" PRId64, target, slot, elapsedUs(elapsed));
        }
    }
    return true;
}

}  // namespace evcam
