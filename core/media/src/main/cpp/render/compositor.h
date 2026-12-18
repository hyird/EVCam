#pragma once

#include "frame_clock.h"
#include "metrics.h"
#include "recording/segment_writer.h"
#include "render_loop.h"
#include "renderer.h"
#include "watermark.h"
#include "diagnostics/timing.h"

#include <chrono>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

namespace evcam {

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
    using Command = RenderChannel::Command;
    Compositor();
    ~Compositor();
    Compositor(const Compositor&) = delete;
    Compositor& operator=(const Compositor&) = delete;

    bool ready() const;
    int subscribe() const { return events_->subscribe(); }
    bool invoke(const Command& command, bool redraw = false);
    bool configure(const Scene& scene);
    void signal(const ImageReaderHandle& source);
    bool bindInput(int slot, std::shared_ptr<ImageReaderHandle> input);
    void destroyInput(int slot, const ImageReaderHandle* expected = nullptr);
    int64_t inputTimestamp(int slot);
    bool setComposite(ANativeWindow* window);
    RecordingStage startRecording(const RecordingConfig& config, WatermarkAtlas atlas, SegmentWriter::Finalized finalized);
    std::unique_ptr<RetiringRecording> detachRecording();
    void releaseEncoder(RetiringRecording& retired);
    std::string recordingError() const;
    void requestBitrate(int bitrate);
    void configureNext(SegmentOptions options);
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
    const std::shared_ptr<ControlEvents> events_ = std::make_shared<ControlEvents>();
    std::shared_ptr<RecordingFault> fault_;
    std::shared_ptr<const LensPlan> lenses_;
    bool supportsLut_ = false;

    // Render thread only.
    RenderCounters counters_;
    MosaicClock mosaic_;
    RecordingClock recordingClock_{MonotonicNs{}};
    int64_t fpsFrames_ = 0;
    Clock::time_point fpsStart_{};
    WarningGate slowTickWarning_;
    TimingWindow tickTiming_;
    TickStats tickStats_;

    mutable std::mutex mutex_;
    RenderChannel channel_;
    RenderLoop* loop_ = nullptr;
    Renderer* renderer_ = nullptr;
    bool encoderReady_ = false;
    int publishedLeader_ = -1;
    ArrivalBatch pending_;
    ArrivalCoalescer coalescer_;
    Clock::time_point inputDeadline_ = Clock::time_point::max();
    Clock::time_point coalesceDeadline_ = Clock::time_point::min();
    std::string terminalError_;
    RenderSnapshot published_;
    Clock::time_point lastPreview_{};
    std::thread thread_;
};

}  // namespace evcam
