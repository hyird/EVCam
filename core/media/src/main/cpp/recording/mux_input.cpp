#include "mux_input.h"

#include "diagnostics/trace.h"

#include <algorithm>
#include <cinttypes>
#include <cstring>
#include <utility>

namespace evcam::writer {
namespace {
using Stage = RecordingStage;
using Clock = TimingWindow::Clock;
}  // namespace

void MuxInput::report(WriterProgress& progress) const {
    progress.ioUs = ioUs_.load();
    progress.rotationUs = rotationUs_.load();
}

bool MuxInput::updateFormat(int lane, Format next) {
    int32_t width = 0, height = 0;
    if (!AMediaFormat_getInt32(next.get(), AMEDIAFORMAT_KEY_WIDTH, &width) ||
        !AMediaFormat_getInt32(next.get(), AMEDIAFORMAT_KEY_HEIGHT, &height) ||
        width != format_.width || height != format_.height) {
        setError("Encoder output %dx%d does not match %dx%d", width, height, format_.width, format_.height);
        return false;
    }
    const char* keys[] = {AMEDIAFORMAT_KEY_CSD_0, AMEDIAFORMAT_KEY_CSD_1};
    std::array<std::span<const uint8_t>, 2> csd{};
    for (int i = 0; i < (format_.hevc ? 1 : 2); ++i) {
        void* data = nullptr;
        std::size_t size = 0;
        if (!AMediaFormat_getBuffer(next.get(), keys[i], &data, &size) || !data || !size) {
            setError("%s output format missing %s", format_.hevc ? kHevc : kAvc, keys[i]);
            return false;
        }
        csd[i] = {static_cast<const uint8_t*>(data), size};
        const auto previous = format_.csd[i];
        if (format_.output && (previous.size() != size || std::memcmp(data, previous.data(), size) != 0)) {
            if (dual_) {
                setError("Parallel encoders have incompatible %s", keys[i]);
                return false;
            }
            muxer_.requireSync();
        }
    }
    const char* description = AMediaFormat_toString(next.get());
    logInfo("Encoder output format: %dx%d csd0=%zu csd1=%zu format=%s",
            width, height, csd[0].size(), csd[1].size(), description ? description : "(null)");
    format_.output = std::move(next);
    format_.csd = csd;
    formatted_[lane] = true;
    return true;
}

bool MuxInput::consume(const MuxQueue<Format>::Event& event, CodecDrain& drain) {
    if (!formatted_[event.lane]) {
        setError("Video sample arrived before encoder output format");
        return false;
    }
    const auto& entry = event.entry;
    // Dual output IDRs were already verified against the submitted GOP ledger.
    const bool idr = (entry.flags & kSyncSample) && (dual_ || startsWithIdr(entry.payload, format_.hevc));
    const RecordingPtsUs pts{entry.ptsUs};
    const auto sample = muxer_.next(pts, idr);
    if (!dual_ && sample.requestSync) drain.requestSync();
    if (sample.action == SegmentTimeline::Action::Skip) return true;
    ScopedTrace trace("EVCamMux::writeSample");
    if (sample.action == SegmentTimeline::Action::Start) {
        const bool rotating = muxer_.active();
        const auto started = Clock::now();
        if (!muxer_.begin(sample.wallMs, pts, format_, event.bitrate, peaks_)) return false;
        if (rotating) rotationUs_.store(elapsedUsSince(started), std::memory_order_relaxed);
        peaks_ = {};
    }
    if (!muxer_.write(sample, pts, idr, entry.payload, event.digest)) return false;
    if (!dual_ && sample.syncOverdue) {
        activity_.enter(Stage::Keyframe);
        setError("Single encoder did not emit an IDR keyframe for segment rotation");
        return false;
    }
    return true;
}

bool MuxInput::run(MuxQueue<Format>& queue, CodecDrain& drain) {
    TimingWindow writes;
    int64_t maxQueueUs = 0;
    QueuePeaks window;
    for (;;) {
        if (!muxer_.checkFinalization()) return false;
        activity_.enter(Stage::Codec);
        MuxQueue<Format>::Load load{};
        bool finished = false;
        auto* event = queue.front(load, finished);
        if (finished) return true;
        if (!event) {
            if (!muxer_.flush()) return false;
            continue;
        }
        if (event->entry.kind == CodecLane::Queue::Kind::Format) {
            if (!updateFormat(event->lane, std::move(event->entry.format))) return false;
            if (queue.pop() && !muxer_.flush()) return false;
            continue;
        }
        maxQueueUs = std::max(maxQueueUs, (monotonicNs() - event->queuedNs) / 1000);
        const auto start = Clock::now();
        if (!consume(*event, drain)) return false;
        queue.pop();
        peaks_.depth = std::max(peaks_.depth, load.depth);
        peaks_.bytes = std::max(peaks_.bytes, load.bytes);
        window.depth = std::max(window.depth, load.depth);
        window.bytes = std::max(window.bytes, load.bytes);
        const auto end = Clock::now();
        ioUs_.fetch_add(elapsedUs(end - start), std::memory_order_relaxed);
        if (const auto report = writes.record(end, end - start)) {
            logInfo("Mux perf: count=%u queuePeak=%zu/%zuKB queueMaxUs=%" PRId64
                    " writeP95Us=%" PRId64 " writeMaxUs=%" PRId64,
                    report->count, window.depth, window.bytes >> 10, maxQueueUs, report->p95Us, report->maxUs);
            maxQueueUs = 0;
            window = {};
        }
    }
}

}  // namespace evcam::writer
