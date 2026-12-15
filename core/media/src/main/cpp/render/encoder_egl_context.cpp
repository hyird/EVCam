#include "encoder_egl_context.h"

#include "diagnostics/log.h"
#include "diagnostics/pixel_format.h"
#include "gl.h"
#include "window_policy.h"

#include <android/hardware_buffer.h>

#include <algorithm>
#include <utility>
#include <vector>

namespace evcam {
namespace {

EGLint configAttrib(EGLDisplay display, EGLConfig config, EGLint attribute, EGLint fallback = 0) {
    EGLint value = fallback;
    return eglGetConfigAttrib(display, config, attribute, &value) ? value : fallback;
}

EncoderConfigAttr describeConfig(EGLDisplay display, EGLConfig config, int index, bool isSharedFallback) {
    return {
        .index = index,
        .colorBufferType = configAttrib(display, config, EGL_COLOR_BUFFER_TYPE, kEglRgbBuffer),
        .red = configAttrib(display, config, EGL_RED_SIZE),
        .green = configAttrib(display, config, EGL_GREEN_SIZE),
        .blue = configAttrib(display, config, EGL_BLUE_SIZE),
        .alpha = configAttrib(display, config, EGL_ALPHA_SIZE),
        .depth = configAttrib(display, config, EGL_DEPTH_SIZE),
        .stencil = configAttrib(display, config, EGL_STENCIL_SIZE),
        .samples = configAttrib(display, config, EGL_SAMPLES),
        .bufferSize = configAttrib(display, config, EGL_BUFFER_SIZE),
        .visualId = configAttrib(display, config, EGL_NATIVE_VISUAL_ID),
        .isSharedFallback = isSharedFallback,
    };
}

std::vector<EGLConfig> recordableConfigs(EGLDisplay display, int clientVersion, EGLConfig fallback) {
    const EGLint filter[] = {
        EGL_RENDERABLE_TYPE, clientVersion >= 3 ? EGL_OPENGL_ES3_BIT_KHR : EGL_OPENGL_ES2_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RECORDABLE_ANDROID, EGL_TRUE,
        EGL_NONE,
    };
    std::vector<EGLConfig> configs;
    EGLint count = 0;
    if (eglChooseConfig(display, filter, nullptr, 0, &count) && count > 0) {
        configs.reserve(static_cast<std::size_t>(count) + 1);
        configs.resize(static_cast<std::size_t>(count));
        if (!eglChooseConfig(display, filter, configs.data(), count, &count)) count = 0;
        configs.resize(static_cast<std::size_t>(count));
    }
    // The preview config is usable even on drivers that omit it from the query.
    if (std::find(configs.begin(), configs.end(), fallback) == configs.end()) configs.push_back(fallback);
    return configs;
}

void logConfig(const EncoderConfigAttr& config, int initialFormat, int activeFormat, int yuvCount) {
    const bool rgba = config.alpha > 0 || activeFormat == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    const auto log = rgba ? logWarn : logInfo;
    log("Encoder EGL config (%s): tier=%d rgb=%d/%d/%d alpha=%d yuv=%d(avail=%d) "
        "visual=0x%x(%s) windowFormat=0x%x(%s)->0x%x(%s)",
        rgba ? "RGBA fallback" : "native/YUV/RGBX", config.tier(initialFormat),
        config.red, config.green, config.blue, config.alpha, config.colorBufferType == kEglYuvBufferExt,
        yuvCount, config.visualId, pixelFormatName(config.visualId), initialFormat, pixelFormatName(initialFormat),
        activeFormat, pixelFormatName(activeFormat));
}

}  // namespace

EncoderEglContext::EncoderEglContext(EGLDisplay display, EGLConfig fallback, int clientVersion, const Windows& windows)
    : display_(display) {
    std::array<int32_t, 2> originalFormats{-1, -1};
    for (std::size_t i = 0; i < windows.size(); ++i) {
        if (windows[i]) originalFormats[i] = ANativeWindow_getFormat(windows[i]);
    }
    const auto configs = recordableConfigs(display_, clientVersion, fallback);
    std::vector<EncoderConfigAttr> candidates;
    candidates.reserve(configs.size());
    for (std::size_t i = 0; i < configs.size(); ++i) {
        candidates.push_back(describeConfig(display_, configs[i], static_cast<int>(i), configs[i] == fallback));
    }
    rankEncoderConfigs(candidates, originalFormats[0]);

    const char* failedOp = "eglChooseConfig (encoder)";
    EGLint error = EGL_SUCCESS;
    for (const auto& candidate : candidates) {
        failedOp = tryConfig(configs[candidate.index], clientVersion, windows);
        if (!failedOp) {
            const auto yuvCount = std::count_if(candidates.begin(), candidates.end(),
                [](const EncoderConfigAttr& c) { return c.colorBufferType == kEglYuvBufferExt; });
            logConfig(candidate, originalFormats[0], ANativeWindow_getFormat(windows[0]), static_cast<int>(yuvCount));
            return;
        }
        error = eglGetError();  // Preserve the failing operation's error across rollback.
        if (context_ == EGL_NO_CONTEXT) continue;
        reset();
        // Creating even a failed surface can change the codec window's format.
        // Disconnect all surfaces before retrying with the original formats.
        for (std::size_t i = 0; i < windows.size(); ++i) {
            const int32_t format = originalFormats[i];
            if (format > 0 && ANativeWindow_getFormat(windows[i]) != format) {
                ANativeWindow_setBuffersGeometry(windows[i], 0, 0, format);
            }
        }
    }
    setError("%s failed (EGL 0x%x)", failedOp, error);
}

const char* EncoderEglContext::tryConfig(EGLConfig config, int clientVersion, const Windows& windows) {
    const EGLint attributes[] = {EGL_CONTEXT_CLIENT_VERSION, clientVersion, EGL_NONE};
    context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, attributes);
    if (context_ == EGL_NO_CONTEXT) return "eglCreateContext (encoder)";
    for (std::size_t i = 0; i < windows.size() && windows[i]; ++i) {
        surfaces_[i] = eglCreateWindowSurface(display_, config, windows[i], nullptr);
        if (surfaces_[i] == EGL_NO_SURFACE) return "eglCreateWindowSurface (encoder)";
    }
    if (!eglMakeCurrent(display_, surfaces_[0], surfaces_[0], context_)) return "eglMakeCurrent (encoder)";
    active_ = surfaces_[0];
    return nullptr;
}

bool EncoderEglContext::select(int lane) {
    const auto surface = surfaces_[lane];
    if (surface == active_) return true;
    if (!eglMakeCurrent(display_, surface, surface, context_)) return eglFailure("eglMakeCurrent (GOP switch)");
    active_ = surface;
    return true;
}

bool EncoderEglContext::setPresentationTime(int64_t ptsNs) const {
    const auto timestamp = EglExt::get().presentationTimeANDROID;
    return (timestamp && timestamp(display_, active_, ptsNs)) || eglFailure("eglPresentationTimeANDROID");
}

bool EncoderEglContext::swap() const {
    return eglSwapBuffers(display_, active_) || eglFailure("eglSwapBuffers (encoder)");
}

void EncoderEglContext::reset() {
    if (current()) {
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        active_ = EGL_NO_SURFACE;
    }
    for (auto& surface : surfaces_) {
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display_, std::exchange(surface, EGL_NO_SURFACE));
    }
    if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, std::exchange(context_, EGL_NO_CONTEXT));
}

EncoderEglContext::~EncoderEglContext() {
    reset();
    eglReleaseThread();
}

}  // namespace evcam
