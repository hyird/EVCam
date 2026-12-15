#pragma once

#include "camera/camera_input.h"
#include "frame_handoff.h"
#include "gpu_timing.h"
#include "scene.h"
#include "watermark.h"
#include "window_policy.h"

#include <EGL/eglext.h>
#include <media/NdkImage.h>

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <optional>
#include <thread>
#include <vector>

namespace evcam {

class SegmentWriter;

// Cached per-AHardwareBuffer EGLImageKHR shared across reusable BufferQueue slots.
// Outlives in-flight encoder frames even if the camera session detaches its cache.
struct EglImageSlot {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLImageKHR image = EGL_NO_IMAGE_KHR;

    EglImageSlot(EGLDisplay d, EGLImageKHR img) noexcept : display(d), image(img) {}
    EglImageSlot(const EglImageSlot&) = delete;
    EglImageSlot& operator=(const EglImageSlot&) = delete;
    ~EglImageSlot() {
        const auto& ext = EglExt::get();
        if (image != EGL_NO_IMAGE_KHR && display != EGL_NO_DISPLAY && ext.destroyImageKHR) {
            ext.destroyImageKHR(display, image);
        }
    }
};

// Cross-context zero-copy AHardwareBuffer + EGLImageKHR wrapper.
// `owner` is declared first so AImageReader outlives AImage_delete() and `eglSlot`.
struct HardwareFrame {
    std::shared_ptr<ImageReaderHandle> owner;
    std::shared_ptr<EglImageSlot> eglSlot;
    AImage* image = nullptr;
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLImageKHR eglImage = EGL_NO_IMAGE_KHR;
    EGLSyncKHR acquireSync = EGL_NO_SYNC_KHR;
    uint64_t id = 0;

    HardwareFrame() = default;
    HardwareFrame(const HardwareFrame&) = delete;
    HardwareFrame& operator=(const HardwareFrame&) = delete;
    ~HardwareFrame() {
        const auto& ext = EglExt::get();
        if (acquireSync != EGL_NO_SYNC_KHR && display != EGL_NO_DISPLAY && ext.destroySyncKHR) {
            ext.destroySyncKHR(display, acquireSync);
        }
        if (image) AImage_delete(image);
    }
};

// Four independent zero-copy hardware frames, never an intermediate RGBA FBO copy.
struct CapturedInputs {
    std::array<std::shared_ptr<HardwareFrame>, kCameraCount> frames{};
    std::shared_ptr<const LensTable> lenses;
    uint64_t lensRevision = 0;
    uint8_t enableMask = 0;
    // Guards release of `frames` back to Camera HAL until the encoder GPU finishes sampling.
    GpuFence readFence{};

    void clear(EGLDisplay display) {
        readFence.destroy(display);
        for (auto& frame : frames) frame.reset();
        lenses.reset();
        enableMask = 0;
    }
};

class EncoderSurface final {
public:
    EncoderSurface(EGLDisplay display, EGLConfig config, int clientVersion, int width, int height);
    ~EncoderSurface();
    bool start(SegmentWriter& writer, WatermarkAtlas atlas, std::function<void()> resume);
    bool stop(const std::function<void()>& interrupt = {});
    bool failed() const { return failed_.load(); }
    int64_t presented() const { return presented_.load(); }
    int64_t skipped() const { return skipped_.load(); }
    int64_t gopRejected() const { return gopRejected_.load(); }
    int64_t backlogRejected() const { return backlogRejected_.load(); }
    int64_t gopWaitUs() const { return gopWaitUs_.load(); }

    // Producer only. Pure pointer handoff: zero GL calls, zero waits, zero allocations.
    bool offer(const Renderer& renderer, std::optional<int64_t> ptsNs, const SegmentWriter& writer, int64_t& dropped);

private:
    using Frames = FrameHandoff<CapturedInputs>;
    void run(SegmentWriter& writer, WatermarkAtlas atlas, const std::function<void()>& resume);
    bool initialize(const WatermarkAtlas& atlas);
    bool ensureThumbnailTarget();
    void startThumbnailReadback(SegmentWriter& writer, const CameraImages& images);
    void harvestThumbnail(SegmentWriter& writer, bool wait);
    bool inputsReady(const CapturedInputs& capture);
    bool present(SegmentWriter& writer, EGLSurface surface, Frames::Frame& frame);
    bool finishFrame(Frames::Frame& frame);

    const EGLDisplay display_;
    const EGLConfig config_;
    const int clientVersion_;
    const int width_, height_;
    SceneProgram scene_;
    Watermark watermark_;
    std::array<GLuint, kCameraCount> oesTextures_{};
    std::array<uint64_t, kCameraCount> boundFrameIds_{};
    CameraImages images_{};
    uint64_t appliedLensRevision_ = 0;
    GLuint thumbFbo_ = 0, thumbTex_ = 0, thumbPbo_ = 0;
    GLsync thumbSync_ = nullptr;
    std::vector<uint8_t> thumbScratch_;
    bool eglWaitSyncSupported_ = false;
    Frames frames_;
    CodecBacklog backlog_;
    int extraFrames_ = 0;
    std::atomic<int64_t> presented_{0}, skipped_{0};
    std::atomic<int64_t> gopRejected_{0}, backlogRejected_{0}, gopWaitUs_{0};
    int64_t blockedSinceNs_ = -1;
    SwapTiming presentTiming_;
    GpuTiming gpuTiming_;
    int64_t swapMaxUs_ = 0, fenceMaxUs_ = 0, cpuSyncWaits_ = 0;
    int64_t lastReportedSkipped_ = 0, lastReportedGopRej_ = 0, lastReportedBacklogRej_ = 0;
    SwapTiming::Clock::time_point nextSlowWarn_{};
    SwapTiming::Clock::time_point nextFenceWarn_{};
    std::atomic<bool> failed_{false};
    std::mutex initMutex_;
    std::condition_variable initialized_;
    bool ready_ = false, finished_ = false;
    std::thread worker_;
};

}  // namespace evcam
