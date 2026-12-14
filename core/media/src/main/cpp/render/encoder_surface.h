#pragma once

#include "frame_handoff.h"
#include "scene.h"
#include "watermark.h"

#include <EGL/eglext.h>

#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>

struct ANativeWindow;

namespace evcam {

// Four independent, uncorrected captures, never a flattened preview. Only the
// preview context uses the FBOs. The encoder reads the shared textures.
struct CapturedInputs {
    CameraImages images{};
    std::array<GLuint, kCameraCount> framebuffers{};
    std::array<uint64_t, kCameraCount> versions{};
    EGLSyncKHR fence = EGL_NO_SYNC_KHR;
    int width = 0, height = 0;
};

class EncoderSurface final {
public:
    EncoderSurface(EGLDisplay display, EGLConfig config, EGLContext shared, int width, int height);
    ~EncoderSurface();
    bool start(ANativeWindow* window, WatermarkSource source, std::function<void()> resume);
    bool stop(const std::function<void()>& interrupt = {});
    bool failed() const { return failed_.load(); }
    int64_t presented() const { return presented_.load(); }

    // Producer only. No GPU/codec waits, no recording draw, no allocation on the CPU.
    bool offer(Renderer& renderer, std::optional<int64_t> ptsNs, int64_t dequeued, int64_t& dropped);
    void releaseInputs(); // Preview context, after stop() has joined.

private:
    using Frames = FrameHandoff<CapturedInputs>;
    void run(ANativeWindow* window, WatermarkSource source, const std::function<void()>& resume);
    bool initialize(JNIEnv* env, jclass watermark);
    bool present(JNIEnv* env, EGLSurface surface, Frames::Frame& frame);

    const EGLDisplay display_;
    const EGLConfig config_;
    const EGLContext shared_;
    const int width_, height_;
    SceneProgram scene_;
    Watermark watermark_;
    Frames frames_;
    CodecBacklog backlog_;
    std::atomic<int64_t> presented_{0};
    std::atomic<bool> failed_{false};
    std::mutex initMutex_;
    std::condition_variable initialized_;
    bool ready_ = false, finished_ = false;
    std::thread worker_;
};

}  // namespace evcam
