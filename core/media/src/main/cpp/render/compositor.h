#pragma once

#include "frame_clock.h"
#include "recording/segment_writer.h"
#include "render_loop.h"
#include "renderer.h"
#include "watermark.h"
#include "window_policy.h"

#include <array>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

namespace evcam {

struct RenderCounters {
    std::array<int64_t, kCameraCount> latched{}, previews{};
    unsigned online = 0;
    int64_t composite = 0, fpsMilli = 0, requested = 0, dropped = 0, captureUs = 0;
    bool recording = false;
};

struct Metrics : RenderCounters {
    int64_t rendered = 0, gopRejected = 0, lateRejected = 0, backlogRejected = 0, gopWaitUs = 0;
    int64_t writeLagMs = -1;
    RecordingStage fault = RecordingStage::None;
    WriterProgress writer;
};

// Taken in one render command. The compositor must outlive the producer, but
// not a delayed file close. Neither blocking join borrows the command slot.
struct RetiringRecording {
    ~RetiringRecording();
    std::unique_ptr<SegmentWriter> writer;
    std::unique_ptr<EncoderSurface> encoder;
    int64_t stoppedNs = 0;
    void joinEncoder();
    RecordingStage finish(int64_t timeoutMs);
};

// Pure native EGL compositor. Neither EVCamRender nor EVCamEncode attaches to the JVM.
class Compositor final {
public:
    using Command = std::function<bool(Renderer&)>;
    Compositor();
    ~Compositor();
    Compositor(const Compositor&) = delete;
    Compositor& operator=(const Compositor&) = delete;

    bool ready() const { return ready_; }
    bool invoke(const Command& command, bool redraw = false);
    void signal(const ImageReaderHandle& source);
    bool bindInput(int slot, std::shared_ptr<ImageReaderHandle> input);
    void destroyInput(int slot, const ImageReaderHandle* expected = nullptr);
    int64_t inputTimestamp(int slot);
    bool setComposite(ANativeWindow* window);
    bool startRecording(const RecordingConfig& config, WatermarkAtlas atlas, SegmentWriter::Finalized finalized);
    std::unique_ptr<RetiringRecording> detachRecording();
    void releaseEncoder(RetiringRecording& retired);
    std::string recordingError() const;
    void requestBitrate(int bitrate);
    void configureNext(SegmentOptions options);
    bool usingDirectory(const std::string& directory) const;
    Metrics snapshot();

private:
    using Clock = std::chrono::steady_clock;
    struct TickStats {
        unsigned fresh = 0, mosaics = 0, requests = 0, drops = 0;
        int64_t latchMaxUs = 0, offerMaxUs = 0, compositeMaxUs = 0, previewMaxUs = 0;
    };
    struct DrawOutcome {
        unsigned latchedMask = 0;
        unsigned expiredMask = 0;
        Clock::time_point nextInputDeadline = Clock::time_point::max();
    };
    void run();
    bool dispatch(Renderer& renderer);
    DrawOutcome draw(Renderer& renderer, const ArrivalBatch& inputs, bool redraw, Clock::time_point now);
    void countPreview(Clock::time_point now);

    // Only synchronous commands transfer ownership. The control thread may
    // read the writer's own synchronized state between commands.
    std::unique_ptr<SegmentWriter> writer_;
    std::unique_ptr<EncoderSurface> encoder_;
    std::shared_ptr<RecordingFault> fault_;

    // Render thread only.
    RenderCounters counters_;
    MosaicClock mosaic_;
    int64_t startNs_ = 0, fpsFrames_ = 0;
    Clock::time_point fpsStart_{};
    Clock::time_point nextSlowTickWarn_{};
    SwapTiming tickTiming_;
    TickStats tickStats_;

    std::mutex invokeMutex_;
    std::mutex mutex_;
    std::condition_variable wake_;
    RenderLoop* loop_ = nullptr;
    Renderer* renderer_ = nullptr;
    const Command* command_ = nullptr;
    bool initialized_ = false, ready_ = false, stopping_ = false, result_ = false;
    bool commandRedraw_ = false, encoderReady_ = false;
    ArrivalBatch pending_;
    ArrivalCoalescer coalescer_;
    Clock::time_point inputDeadline_ = Clock::time_point::max();
    Clock::time_point coalesceDeadline_ = Clock::time_point::min();
    std::string commandError_;
    RenderCounters published_;
    Clock::time_point lastPreview_{};
    std::thread thread_;
};

}  // namespace evcam
