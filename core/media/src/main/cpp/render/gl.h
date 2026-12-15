#pragma once

#include "acquire_fence.h"
#include "log.h"
#include "renderer_geometry.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <chrono>
#include <cstdint>
#include <cstring>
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
};

enum class AcquireWait { Queued, Ready, Failed };

inline AcquireWait waitForIsp(EGLDisplay display, EGLSyncKHR sync, bool gpuWait, int slot,
                              std::chrono::steady_clock::time_point& nextWarning) {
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
    if ((!ready || end - start >= milliseconds(kAcquireTimeoutMs)) && end >= nextWarning) {
        logWarn("ISP fence CPU wait: slot=%d status=0x%x error=0x%x clientWait=%d us=%lld drop=%d",
                slot, status, error, ext.clientWaitSyncKHR != nullptr,
                static_cast<long long>(duration_cast<microseconds>(end - start).count()), !ready);
        nextWarning = end + seconds(5);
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

struct GpuFence {
    GLsync gl = nullptr;
    EGLSyncKHR egl = EGL_NO_SYNC_KHR;

    explicit operator bool() const { return gl != nullptr || egl != EGL_NO_SYNC_KHR; }

    static GpuFence create(EGLDisplay display, int clientVersion) {
        GpuFence fence;
        if (clientVersion >= 3) {
            fence.gl = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (!fence.gl) glOk("glFenceSync");
        } else if (const auto createSync = EglExt::get().createSyncKHR) {
            fence.egl = createSync(display, EGL_SYNC_FENCE_KHR, nullptr);
            if (fence.egl == EGL_NO_SYNC_KHR) eglFailure("eglCreateSyncKHR");
        } else {
            setError("Missing glFenceSync / eglCreateSyncKHR");
        }
        return fence;
    }

    void destroy(EGLDisplay display) {
        if (gl) glDeleteSync(std::exchange(gl, nullptr));
        if (egl != EGL_NO_SYNC_KHR) {
            if (const auto destroySync = EglExt::get().destroySyncKHR) {
                destroySync(display, std::exchange(egl, EGL_NO_SYNC_KHR));
            } else {
                egl = EGL_NO_SYNC_KHR;
            }
        }
    }

    bool clientWait(EGLDisplay display, uint64_t timeoutNs) {
        if (gl) {
            const GLenum res = glClientWaitSync(gl, GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
            destroy(display);
            if (res == GL_ALREADY_SIGNALED || res == GL_CONDITION_SATISFIED) return true;
            if (res == GL_TIMEOUT_EXPIRED) setError("Timed out waiting for a recording GL fence");
            else glOk("glClientWaitSync");
            return false;
        }
        if (egl != EGL_NO_SYNC_KHR) {
            const auto waitSync = EglExt::get().clientWaitSyncKHR;
            if (!waitSync) {
                destroy(display);
                setError("Missing eglClientWaitSyncKHR");
                return false;
            }
            const EGLint res = waitSync(display, egl, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR,
                                        static_cast<EGLTimeKHR>(timeoutNs));
            destroy(display);
            if (res == EGL_CONDITION_SATISFIED_KHR) return true;
            if (res == EGL_TIMEOUT_EXPIRED_KHR) setError("Timed out waiting for a recording fence");
            else eglFailure("eglClientWaitSyncKHR");
            return false;
        }
        return true;
    }
};

}  // namespace evcam
