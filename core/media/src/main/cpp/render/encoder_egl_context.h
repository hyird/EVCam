#pragma once

#include <EGL/egl.h>
#include <android/native_window.h>

#include <array>
#include <cstdint>

namespace evcam {

// Encode-thread scope. Renderer owns the display, SegmentWriter owns the codec
// windows until after join. Only the context and its surfaces belong here.
class EncoderEglContext final {
public:
    using Windows = std::array<ANativeWindow*, 2>;

    EncoderEglContext(EGLDisplay display, EGLConfig fallback, int clientVersion, const Windows& windows);
    ~EncoderEglContext();
    EncoderEglContext(const EncoderEglContext&) = delete;
    EncoderEglContext& operator=(const EncoderEglContext&) = delete;

    bool current() const { return active_ != EGL_NO_SURFACE; }
    bool select(int lane);
    bool setPresentationTime(int64_t ptsNs) const;
    bool swap() const;

private:
    const char* tryConfig(EGLConfig config, int clientVersion, const Windows& windows);
    void reset();

    const EGLDisplay display_;
    EGLContext context_ = EGL_NO_CONTEXT;
    std::array<EGLSurface, 2> surfaces_{EGL_NO_SURFACE, EGL_NO_SURFACE};
    EGLSurface active_ = EGL_NO_SURFACE;
};

}  // namespace evcam
