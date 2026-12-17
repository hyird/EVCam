#pragma once

#include "diagnostics/timing.h"
#include "native_window.h"
#include "renderer.h"
#include "window_policy.h"

#include <EGL/egl.h>

namespace evcam {

// One render-thread context for the scene, input textures and every output.
// Surface bindings and viewport state are shared, not per-window state.
class PreviewContext {
public:
    PreviewContext() = default;
    ~PreviewContext();
    PreviewContext(const PreviewContext&) = delete;
    PreviewContext& operator=(const PreviewContext&) = delete;

    bool initialize();
    bool ensureCurrent();
    EGLDisplay display() const { return display_; }
    EGLConfig config() const { return config_; }
    int clientVersion() const { return clientVersion_; }
    OutputMasks outputs() const { return outputs_; }

private:
    friend class PreviewOutput;
    bool makeCurrent(EGLSurface surface, bool windowSurface = false);
    void unbind();
    void invalidateViewport() { viewportW_ = viewportH_ = -1; }
    void destroySurface(EGLSurface surface);
    void viewport(int32_t width, int32_t height);

    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    int clientVersion_ = 2;
    EGLSurface pbuffer_ = EGL_NO_SURFACE, current_ = EGL_NO_SURFACE;
    int32_t viewportW_ = -1, viewportH_ = -1;
    OutputMasks outputs_;
};

// Owns a window reference across transient surface failures. The context must
// outlive every attached output, including the composite.
class PreviewOutput {
public:
    PreviewOutput() = default;
    ~PreviewOutput();
    PreviewOutput(const PreviewOutput&) = delete;
    PreviewOutput& operator=(const PreviewOutput&) = delete;

    ANativeWindow* window() const { return window_.get(); }
    bool bind(PreviewContext& context, unsigned bit, ANativeWindow* window);
    bool beginPreview(TimingWindow::Clock::time_point now, bool redraw, bool online);
    bool begin();
    bool swap(int slot = -1, bool secondary = false, bool online = false);

private:
    void dropSurface();
    void detach();
    bool failed();

    PreviewContext* context_ = nullptr;
    unsigned bit_ = 0;
    NativeWindow window_;
    EGLSurface surface_ = EGL_NO_SURFACE;
    bool started_ = false;
    SurfaceRetry retry_;
    PreviewBackoff backoff_;
    TimingWindow timing_;
};

}  // namespace evcam
