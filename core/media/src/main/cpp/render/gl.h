#pragma once

#include "acquire_fence.h"
#include "diagnostics/log.h"
#include "diagnostics/timing.h"
#include "release_fence.h"
#include "renderer_geometry.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <chrono>
#include <cstdint>
#include <cstring>
#include <memory>
#include <type_traits>
#include <utility>

namespace evcam {

inline bool eglFailure(const char* operation) {
    setError("%s failed (EGL 0x%x)", operation, eglGetError());
    return false;
}

inline bool glOk(const char* operation) {
    const GLenum error = glGetError();
    if (error == GL_NO_ERROR) return true;
    setError("%s failed (GL 0x%x)", operation, error);
    while (glGetError() != GL_NO_ERROR) {}
    return false;
}

inline bool hasExtension(const char* extensions, const char* name) {
    if (!extensions || !name) return false;
    const auto len = std::strlen(name);
    for (const char* pos = extensions; (pos = std::strstr(pos, name)) != nullptr; pos += len) {
        const bool startOk = pos == extensions || pos[-1] == ' ';
        const bool endOk = pos[len] == '\0' || pos[len] == ' ';
        if (startOk && endOk) return true;
    }
    return false;
}

// Resolved dynamically via eglGetProcAddress; never link directly against
// KHR/OES/ANDROID symbols that libEGL.so / libGLESv3.so need not export.
struct EglExt {
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getNativeClientBufferANDROID = nullptr;
    PFNEGLCREATEIMAGEKHRPROC createImageKHR = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC destroyImageKHR = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC imageTargetTexture2DOES = nullptr;
    PFNEGLCREATESYNCKHRPROC createSyncKHR = nullptr;
    PFNEGLDESTROYSYNCKHRPROC destroySyncKHR = nullptr;
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC dupNativeFenceFDANDROID = nullptr;
    PFNEGLWAITSYNCKHRPROC waitSyncKHR = nullptr;
    PFNEGLCLIENTWAITSYNCKHRPROC clientWaitSyncKHR = nullptr;
    PFNEGLPRESENTATIONTIMEANDROIDPROC presentationTimeANDROID = nullptr;

    static const EglExt& get() {
        static const EglExt instance = [] {
            EglExt ext;
            ext.getNativeClientBufferANDROID = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
                eglGetProcAddress("eglGetNativeClientBufferANDROID"));
            ext.createImageKHR = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
                eglGetProcAddress("eglCreateImageKHR"));
            ext.destroyImageKHR = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
                eglGetProcAddress("eglDestroyImageKHR"));
            ext.imageTargetTexture2DOES = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
                eglGetProcAddress("glEGLImageTargetTexture2DOES"));
            ext.createSyncKHR = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(
                eglGetProcAddress("eglCreateSyncKHR"));
            ext.destroySyncKHR = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(
                eglGetProcAddress("eglDestroySyncKHR"));
            ext.dupNativeFenceFDANDROID = reinterpret_cast<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>(
                eglGetProcAddress("eglDupNativeFenceFDANDROID"));
            ext.waitSyncKHR = reinterpret_cast<PFNEGLWAITSYNCKHRPROC>(
                eglGetProcAddress("eglWaitSyncKHR"));
            ext.clientWaitSyncKHR = reinterpret_cast<PFNEGLCLIENTWAITSYNCKHRPROC>(
                eglGetProcAddress("eglClientWaitSyncKHR"));
            ext.presentationTimeANDROID = reinterpret_cast<PFNEGLPRESENTATIONTIMEANDROIDPROC>(
                eglGetProcAddress("eglPresentationTimeANDROID"));
            return ext;
        }();
        return instance;
    }

    bool hasHardwareBufferImport() const {
        return getNativeClientBufferANDROID && createImageKHR && destroyImageKHR && imageTargetTexture2DOES;
    }

    bool canExportFence(bool nativeFenceSupported) const {
        return nativeFenceSupported && createSyncKHR && destroySyncKHR && dupNativeFenceFDANDROID;
    }
};

enum class AcquireWait { Queued, Ready, Failed };

inline AcquireWait waitForIsp(EGLDisplay display, EGLSyncKHR sync, bool gpuWait, int slot,
                              WarningGate& warning) {
    const auto& ext = EglExt::get();
    if (gpuWait && ext.waitSyncKHR && ext.waitSyncKHR(display, sync, 0) == EGL_TRUE)
        return AcquireWait::Queued;

    using namespace std::chrono;
    const auto start = steady_clock::now();
    const EGLint status = ext.clientWaitSyncKHR
        ? ext.clientWaitSyncKHR(display, sync, 0, kAcquireTimeoutMs * 1'000'000ULL)
        : EGL_FALSE;
    const auto error = status == EGL_FALSE && ext.clientWaitSyncKHR ? eglGetError() : EGL_SUCCESS;
    const auto end = steady_clock::now();
    const bool ready = status == EGL_CONDITION_SATISFIED_KHR;
    if ((!ready || end - start >= milliseconds(kAcquireTimeoutMs)) && warning.admit(end)) {
        logWarn("ISP fence CPU wait: slot=%d status=0x%x error=0x%x clientWait=%d us=%lld drop=%d",
                slot, status, error, ext.clientWaitSyncKHR != nullptr,
                static_cast<long long>(elapsedUs(end - start)), !ready);
    }
    return ready ? AcquireWait::Ready : AcquireWait::Failed;
}

constexpr GLuint kPosition = 0, kUv = 1;

inline void packQuad(const geometry::Quad& quad, InterleavedVertex (&out)[4]) {
    for (int i = 0; i < 4; ++i) {
        out[i] = {quad.position[2 * i], quad.position[2 * i + 1],
                  quad.uv[2 * i], quad.uv[2 * i + 1]};
    }
}

// EGL syncs belong to their display. GL syncs must instead be retired on
// the originating context, before it is unbound. Neither handle can be copied.
class EglSync {
public:
    EGLSyncKHR get() const { return handle_.get(); }
    EGLDisplay display() const { return handle_.get_deleter().display; }

    void reset(EGLDisplay display = EGL_NO_DISPLAY, EGLSyncKHR raw = EGL_NO_SYNC_KHR) {
        handle_.reset(raw);
        handle_.get_deleter().display = display;
    }

private:
    struct Release {
        EGLDisplay display = EGL_NO_DISPLAY;
        void operator()(EGLSyncKHR sync) const noexcept { EglExt::get().destroySyncKHR(display, sync); }
    };
    std::unique_ptr<std::remove_pointer_t<EGLSyncKHR>, Release> handle_{nullptr, Release{}};
};

using ReadTargets = std::array<ReleaseFence*, kCameraCount>;

inline bool exportReadFence(EGLDisplay display, const ReadTargets& targets, WarningGate& warnings) {
    const auto& ext = EglExt::get();
    EglSync sync;
    sync.reset(display, ext.createSyncKHR(display, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr));
    if (sync.get() != EGL_NO_SYNC_KHR) {
        // A native fd exists only after the command stream containing the fence is flushed.
        glFlush();
        if (publishReadFences(targets, [&] { return ext.dupNativeFenceFDANDROID(display, sync.get()); })) return true;
    }
    const auto error = eglGetError();
    if (warnings.admit(TimingWindow::Clock::now())) {
        logWarn("Encode native read fence %s failed (EGL 0x%x); using local GPU fence",
                sync.get() == EGL_NO_SYNC_KHR ? "creation" : "export", error);
    }
    return false;
}

class GpuFence {
public:
    explicit operator bool() const { return gl_ || egl_.get() != EGL_NO_SYNC_KHR; }

    static GpuFence create(EGLDisplay display, int clientVersion) {
        GpuFence fence;
        if (clientVersion >= 3) {
            fence.gl_.reset(glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0));
            if (!fence.gl_) glOk("glFenceSync");
        } else if (const auto& ext = EglExt::get();
                   ext.createSyncKHR && ext.destroySyncKHR && ext.clientWaitSyncKHR) {
            fence.egl_.reset(display, ext.createSyncKHR(display, EGL_SYNC_FENCE_KHR, nullptr));
            if (!fence) eglFailure("eglCreateSyncKHR");
        } else {
            setError("Missing glFenceSync / EGL fence support");
        }
        return fence;
    }

    void reset() {
        gl_.reset();
        egl_.reset();
    }

    // Preview polls only; an unavailable result must keep the image alive.
    bool ready() {
        if (!*this) return true;
        if (gl_) {
            const GLenum res = glClientWaitSync(gl_.get(), GL_SYNC_FLUSH_COMMANDS_BIT, 0);
            if (res == GL_TIMEOUT_EXPIRED) return false;
            if (res == GL_ALREADY_SIGNALED || res == GL_CONDITION_SATISFIED) {
                reset();
                return true;
            }
            glOk("preview glClientWaitSync");
        } else {
            const EGLint res = EglExt::get().clientWaitSyncKHR(
                egl_.display(), egl_.get(), EGL_SYNC_FLUSH_COMMANDS_BIT_KHR, 0);
            if (res == EGL_TIMEOUT_EXPIRED_KHR) return false;
            if (res == EGL_CONDITION_SATISFIED_KHR) {
                reset();
                return true;
            }
            eglFailure("preview eglClientWaitSyncKHR");
        }
        // A broken sync object is not completion. Drain the originating context.
        reset();
        glFinish();
        return true;
    }

    bool clientWait(uint64_t timeoutNs) {
        // Consume the fence once, preserving the driver error before destruction.
        if (gl_) {
            auto sync = std::move(gl_);
            const GLenum res = glClientWaitSync(sync.get(), GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
            if (res == GL_ALREADY_SIGNALED || res == GL_CONDITION_SATISFIED) return true;
            if (res == GL_TIMEOUT_EXPIRED) setError("Timed out waiting for a recording GL fence");
            else glOk("glClientWaitSync");
            return false;
        }
        if (egl_.get() != EGL_NO_SYNC_KHR) {
            auto sync = std::move(egl_);
            const EGLint res = EglExt::get().clientWaitSyncKHR(sync.display(), sync.get(),
                EGL_SYNC_FLUSH_COMMANDS_BIT_KHR, static_cast<EGLTimeKHR>(timeoutNs));
            if (res == EGL_CONDITION_SATISFIED_KHR) return true;
            if (res == EGL_TIMEOUT_EXPIRED_KHR) setError("Timed out waiting for a recording fence");
            else eglFailure("eglClientWaitSyncKHR");
            return false;
        }
        return true;
    }

private:
    struct Release {
        void operator()(GLsync sync) const noexcept { glDeleteSync(sync); }
    };
    std::unique_ptr<std::remove_pointer_t<GLsync>, Release> gl_;
    EglSync egl_;
};

}  // namespace evcam
