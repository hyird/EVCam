#pragma once

#include "bitrate_control.h"
#include "codec_lane.h"
#include "diagnostics/timing.h"
#include "gop_order.h"
#include "recording_health.h"

#include <array>
#include <atomic>
#include <chrono>

namespace evcam::writer {

class SegmentMuxer;

// Encode reserves captures in GopOrder. Only EVCamMux polls codecs, consumes
// their interleaved format/sample/EOS events and advances the output ledger.
class CodecDrain {
public:
    CodecDrain(const RecordingConfig& config, MuxActivity& activity);
    bool start(const RecordingConfig& config);
    bool run(SegmentMuxer& muxer);
    bool stop(RecordingFault& fault);
    void release();

    ANativeWindow* window(int slot) const { return lanes_[slot].window(); }
    int submitInput(int64_t ptsUs) { return count_ == 2 ? order_.submit(ptsUs) : 0; }
    bool canSubmit() const { return count_ == 1 || order_.canSubmit(); }
    int64_t dequeuedSamples() const { return dequeued_.load(); }
    void requestBitrate(int target) { bitrate_.request(target); }
    void requestEos(int64_t timeoutMs) { drainMs_.store(timeoutMs); }
    void interrupt() { interrupted_.store(true); }
    const QueuePeaks& peaks() const { return peaks_; }
    void report(WriterProgress& progress) const;

private:
    using Clock = std::chrono::steady_clock;
    bool applyBitrate();
    bool poll(int slot, int64_t waitUs);
    bool pollAll();
    bool refill(int slot, SegmentMuxer& muxer);
    bool signalEos(int64_t timeoutMs);
    bool updateFormat(int slot, Format next, SegmentMuxer& muxer);
    bool consume(int slot, const CodecLane::Queue::Entry& entry, SegmentMuxer& muxer);

    MuxActivity& activity_;
    const int count_;
    std::array<CodecLane, 2> lanes_;
    GopOrder order_;
    BitrateControl bitrate_;
    std::atomic<bool> interrupted_{false};
    std::atomic<int64_t> drainMs_{-1}, dequeued_{0}, ioUs_{0}, rotationUs_{0};

    Format syncRequest_, bitrateRequest_;
    TrackFormat format_;
    std::array<bool, 2> formatted_{}, ended_{};
    int awaitingEos_ = 0;
    Clock::time_point deadline_{};
    QueuePeaks peaks_;
    WarningGate queueFullWarn_;
};

}  // namespace evcam::writer
