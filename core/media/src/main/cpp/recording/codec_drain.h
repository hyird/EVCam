#pragma once

#include "bitrate_control.h"
#include "codec_lane.h"
#include "diagnostics/timing.h"
#include "gop_order.h"
#include "mux_queue.h"
#include "recording_health.h"

#include <array>
#include <atomic>
#include <chrono>

namespace evcam::writer {

// Only EVCamDrain touches running codecs and orders their two output streams.
class CodecDrain {
public:
    CodecDrain(const RecordingConfig& config, MuxQueue<Format>& output);
    bool start(const RecordingConfig& config);
    bool run();
    bool stop(RecordingFault& fault);
    void release();

    ANativeWindow* window(int slot) const { return lanes_[slot].window(); }
    int submitInput(int64_t ptsUs) { return count_ == 2 ? order_.submit(ptsUs) : 0; }
    bool canSubmit() const { return count_ == 1 || order_.canSubmit(); }
    int64_t dequeuedSamples() const { return dequeued_.load(); }
    void requestBitrate(int target) { bitrate_.request(target); }
    void requestEos(int64_t timeoutMs) { drainMs_.store(timeoutMs); }
    void interrupt() { interrupted_.store(true); output_.close(); }
    void requestSync() { syncWanted_.store(true, std::memory_order_relaxed); }
    RecordingStage stage() const { return awaitingEos_ ? RecordingStage::Drain : RecordingStage::Codec; }
    void report(WriterProgress& progress) const;

private:
    using Clock = std::chrono::steady_clock;
    bool applyBitrate();
    bool poll(int slot, int64_t waitUs);
    bool pollAll();
    bool refill(int slot);
    bool signalEos(int64_t timeoutMs);
    bool forward(int slot);
    void applySync();

    MuxQueue<Format>& output_;
    const int count_;
    const bool hevc_;
    std::array<CodecLane, 2> lanes_;
    GopOrder order_;
    BitrateControl bitrate_;
    std::atomic<bool> interrupted_{false}, syncWanted_{false};
    std::atomic<int64_t> drainMs_{-1}, dequeued_{0};

    Format syncRequest_, bitrateRequest_;
    std::array<bool, 2> ended_{};
    int awaitingEos_ = 0;
    Clock::time_point deadline_{};
    QueuePeaks peaks_;
    WarningGate queueFullWarn_;
    TimingWindow handoffTiming_;
    int64_t pollMaxUs_ = 0;
};

}  // namespace evcam::writer
