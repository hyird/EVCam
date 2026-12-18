#pragma once

#include "diagnostics/timing.h"
#include "frame_handoff.h"
#include "gpu_timing.h"
#include "hardware_frame.h"
#include "renderer.h"
#include "scene.h"
#include "watermark.h"

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <optional>
#include <thread>

namespace evcam {

class EncoderEglContext;
class SegmentWriter;
class ThumbnailReadback;

class EncoderSurface final {
public:
    EncoderSurface(EGLDisplay display, EGLConfig config, int clientVersion, int width, int height);
    ~EncoderSurface();
    bool start(SegmentWriter& writer, WatermarkAtlas atlas, std::function<void()> resume);
    bool stop(const std::function<void()>& interrupt = {});
    bool failed() const { return failed_.load(); }
    int64_t presented() const { return presented_.load(); }
    int64_t skipped() const { return skipped_.load(); }
    int64_t ispRejected() const { return ispRejected_.load(); }
    int64_t gopRejected() const { return gopRejected_.load(); }
    int64_t backlogRejected() const { return backlogRejected_.load(); }
    int64_t gopWaitUs() const { return gopWaitUs_.load(); }

    // Producer only. Pure pointer handoff: zero GL calls, zero waits, zero allocations.
    bool offer(const Renderer& renderer, std::optional<RecordingPtsNs> ptsNs, const SegmentWriter& writer,
               int64_t& dropped);

private:
    using Frames = FrameHandoff<CapturedInputs>;
    void run(SegmentWriter& writer, WatermarkAtlas atlas, const std::function<void()>& resume);
    bool initialize(const WatermarkAtlas& atlas);
    void consume(SegmentWriter& writer, EncoderEglContext& egl, const std::function<void()>& resume);
    bool inputsReady(const CapturedInputs& capture);
    bool present(EncoderEglContext& egl, ThumbnailReadback& thumbnail, Frames::Frame& frame);
    bool prepareReadFence(CapturedInputs& capture, GpuFence& fallbackFence);
    bool waitReadFence(CapturedInputs& capture, GpuFence& fence);
    bool drainDeferredRead();
    void reportTiming(const TimingWindow::Report& report);

    const EGLDisplay display_;
    const EGLConfig config_;
    const int clientVersion_;
    const int width_, height_;
    SceneProgram scene_;
    Watermark watermark_;
    std::array<uint64_t, kCameraCount> boundFrameIds_{};
    CameraImages images_{};
    uint64_t appliedLensRevision_ = 0;
    bool eglWaitSyncSupported_ = false;
    bool nativeRelease_ = false;
    Frames frames_;
    DeferredRead<CapturedInputs, GpuFence> deferredRead_;
    CodecBacklog backlog_;
    int extraFrames_ = 0;
    std::atomic<int64_t> presented_{0}, skipped_{0}, ispRejected_{0};
    std::atomic<int64_t> gopRejected_{0}, backlogRejected_{0}, gopWaitUs_{0};
    RecordingPtsNs blockedSinceNs_{-1};
    TimingWindow presentTiming_;
    GpuTiming gpuTiming_;
    int64_t swapMaxUs_ = 0, fenceMaxUs_ = 0, cpuSyncWaits_ = 0;
    int64_t exportMaxUs_ = 0;
    unsigned asyncReads_ = 0, syncReads_ = 0, exportFailures_ = 0;
    int64_t lastReportedSkipped_ = 0, lastReportedGopRej_ = 0, lastReportedBacklogRej_ = 0;
    WarningGate slowWaitWarnings_, ispWarnings_, exportWarnings_;
    std::atomic<bool> failed_{false};
    std::mutex initMutex_;
    std::condition_variable initialized_;
    bool ready_ = false, finished_ = false;
    std::thread worker_;
};

}  // namespace evcam
