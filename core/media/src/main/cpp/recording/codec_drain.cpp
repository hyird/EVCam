#include "codec_drain.h"

#include "diagnostics/trace.h"
#include "segment_muxer.h"

#include <algorithm>
#include <cinttypes>
#include <cstring>
#include <utility>

namespace evcam::writer {
namespace {
using Stage = RecordingStage;
constexpr int64_t kPollUs = 20'000;
}  // namespace

CodecDrain::CodecDrain(const RecordingConfig& config, MuxActivity& activity)
    : activity_(activity), count_(config.dual ? 2 : 1), bitrate_(config.bitrate),
      format_{config.hevc, config.width, config.height, {}, {}} {}

bool CodecDrain::start(const RecordingConfig& config) {
    if (!config.dual && !GopOrder::periodicFrames(config.codecName)) {
        syncRequest_.reset(AMediaFormat_new());
        if (!syncRequest_) {
            setError("Cannot allocate sync request");
            return false;
        }
        AMediaFormat_setInt32(syncRequest_.get(), "request-sync", 0);
    }
    for (int i = 0; i < count_; ++i) {
        if (!lanes_[i].start(config)) return false;
    }
    return true;
}

bool CodecDrain::stop(RecordingFault& fault) {
    bool ok = true;
    for (int i = 0; i < count_; ++i) {
        if (lanes_[i].stop()) continue;
        fault.record(Stage::Drain, lastError());
        ok = false;
    }
    return ok;
}

void CodecDrain::release() {
    for (int i = 0; i < count_; ++i) lanes_[i].release();
}

void CodecDrain::report(WriterProgress& progress) const {
    progress.dequeued = dequeuedSamples();
    progress.bitrate = bitrate_.applied();
    progress.ioUs = ioUs_.load();
    progress.rotationUs = rotationUs_.load();
}

bool CodecDrain::updateFormat(int slot, Format next, SegmentMuxer& muxer) {
    int32_t width = 0, height = 0;
    if (!AMediaFormat_getInt32(next.get(), AMEDIAFORMAT_KEY_WIDTH, &width) ||
        !AMediaFormat_getInt32(next.get(), AMEDIAFORMAT_KEY_HEIGHT, &height) ||
        width != format_.width || height != format_.height) {
        setError("Encoder output %dx%d does not match %dx%d", width, height, format_.width, format_.height);
        return false;
    }
    // AVC uses separate SPS/PPS entries; HEVC packs VPS/SPS/PPS into csd-0.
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
            if (count_ == 2) {
                setError("Parallel encoders have incompatible %s", keys[i]);
                return false;
            }
            // Changed parameter sets cannot be mixed into the active track.
            muxer.requireSync();
        }
    }
    const char* description = AMediaFormat_toString(next.get());
    logInfo("Encoder output format: %dx%d csd0=%zu csd1=%zu format=%s",
            width, height, csd[0].size(), csd[1].size(), description ? description : "(null)");
    format_.output = std::move(next);
    format_.csd = csd;
    formatted_[slot] = true;
    return true;
}

// Both lanes share one live target, independent of the file rotation clock.
bool CodecDrain::applyBitrate() {
    using Result = BitrateControl::Result;
    const auto change = bitrate_.poll(count_, [this](int target) {
        if (!bitrateRequest_) bitrateRequest_.reset(AMediaFormat_new());
        if (!bitrateRequest_) return false;
        AMediaFormat_setInt32(bitrateRequest_.get(), "video-bitrate", target);
        return true;
    }, [this](int lane) {
        return lanes_[lane].setParameters(bitrateRequest_.get()) == AMEDIA_OK;
    }, Clock::now);
    switch (change.result) {
        case Result::Idle:
            return true;
        case Result::Applied:
            logInfo("Video bitrate adjusted to %d bps", change.target);
            return true;
        case Result::Retry:
            logWarn("Cannot change video bitrate to %d; retrying", change.target);
            return true;
        case Result::Exhausted:
            logWarn("Cannot change video bitrate to %d after retries; keeping %d",
                    change.target, bitrate_.applied());
            return true;
        case Result::Partial:
            setError("Parallel encoders could not agree on bitrate %d", change.target);
            break;
    }
    return false;
}

bool CodecDrain::poll(int slot, int64_t waitUs) {
    if (ended_[slot]) return true;
    auto& lane = lanes_[slot];
    if (!lane.poll(waitUs, dequeued_, peaks_)) return false;
    if (lane.full() && queueFullWarn_.admit(Clock::now())) {
        logWarn("Mux sample queue full: lane=%d depth=%zu bytes=%zuKB",
                slot, lane.queue().size(), lane.queue().bufferedBytes() >> 10);
    }
    return true;
}

bool CodecDrain::pollAll() {
    for (int i = 0; i < count_; ++i) {
        if (!poll(i, 0)) return false;
    }
    return true;
}

bool CodecDrain::refill(int slot, SegmentMuxer& muxer) {
    if (!lanes_[slot].queue().empty()) return pollAll();
    if (!muxer.flush()) return false;
    activity_.enter(awaitingEos_ ? Stage::Drain : Stage::Codec);
    // A busy peer must not block EGL while waiting on this lane's output.
    if (count_ == 2 && !poll(1 - slot, 0)) return false;
    auto waitUs = kPollUs;
    if (awaitingEos_) {
        waitUs = std::min(waitUs, elapsedUs(deadline_ - Clock::now()));
        if (waitUs <= 0) {
            setError("Timed out draining video encoder EOS");
            return false;
        }
    }
    return poll(slot, waitUs) && (count_ == 1 || poll(1 - slot, 0));
}

bool CodecDrain::signalEos(int64_t timeoutMs) {
    activity_.enter(Stage::Drain);
    const auto now = Clock::now();
    const auto maxMs = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::time_point::max() - now);
    deadline_ = now + std::min(std::chrono::milliseconds(timeoutMs), maxMs);
    awaitingEos_ = count_;
    // The producer has joined. An unused lane has neither CSD nor EOS to wait for.
    if (count_ == 2 && !order_.usedSecondLane()) {
        --awaitingEos_;
        ended_[1] = true;
    }
    for (int i = 0; i < awaitingEos_; ++i) {
        if (!lanes_[i].signalEos()) return false;
    }
    return true;
}

bool CodecDrain::consume(int slot, const CodecLane::Queue::Entry& entry, SegmentMuxer& muxer) {
    if (!formatted_[slot]) {
        setError("Video sample arrived before encoder output format");
        return false;
    }
    // Some drivers tag an open GOP as a key frame. GopOrder already checks
    // the first coded slice on dual encoders; do not scan that IDR twice.
    bool idr = (entry.flags & kSyncSample) != 0;
    if (count_ == 2) {
        if (!order_.matches(entry.ptsUs, idr, entry.payload, format_.hevc)) {
            setError("Parallel encoder output missing IDR or out of order at %" PRId64 " us", entry.ptsUs);
            return false;
        }
        order_.complete();
    } else if (idr) {
        idr = startsWithIdr(entry.payload, format_.hevc);
    }
    const auto sample = muxer.next(entry.ptsUs, idr);
    ScopedTrace trace("EVCamMux::writeSample");
    if (syncRequest_ && sample.requestSync && drainMs_.load() < 0) {
        const auto status = lanes_[slot].setParameters(syncRequest_.get());
        if (status != AMEDIA_OK) {
            logWarn("Video sync request rejected (%d); using periodic keyframes", status);
            syncRequest_.reset();
        }
    }
    if (sample.action == SegmentTimeline::Action::Skip) return true;
    const auto started = Clock::now();
    if (sample.action == SegmentTimeline::Action::Start) {
        // Reclaim ready output buffers before preparing the next file. The
        // current sample stays pinned at the ring head until write completes.
        const bool rotating = muxer.active();
        if (rotating && !pollAll()) return false;
        if (!muxer.begin(sample.wallMs, entry.ptsUs, format_, bitrate_.applied(), peaks_)) return false;
        peaks_ = {};
        if (rotating) rotationUs_.store(elapsedUsSince(started), std::memory_order_relaxed);
    }
    if (!muxer.write(sample, entry.ptsUs, idr, entry.payload)) return false;
    ioUs_.fetch_add(elapsedUsSince(started), std::memory_order_relaxed);
    if (count_ == 1 && sample.syncOverdue) {
        // Publish the intact prefix before requesting a dual-encoder restart.
        if (!muxer.finish(peaks_)) return false;
        activity_.enter(Stage::Keyframe);
        setError("Single encoder did not emit an IDR keyframe for segment rotation");
        return false;
    }
    activity_.enter(drainMs_.load() < 0 ? Stage::Codec : Stage::Drain);
    return true;
}

bool CodecDrain::run(SegmentMuxer& muxer) {
    using Kind = CodecLane::Queue::Kind;
    for (;;) {
        if (!muxer.checkFinalization()) return false;
        if (interrupted_) {
            setError("Encoder drain interrupted");
            return false;
        }
        const auto timeout = drainMs_.load();
        if (timeout < 0) {
            if (!applyBitrate()) return false;
        } else if (!awaitingEos_ && !signalEos(timeout)) {
            return false;
        }

        // Only the expected GOP may advance the track. Once all submitted
        // frames are accounted for, consume both trailing EOS markers.
        int slot = order_.outputLane();
        if (awaitingEos_ && order_.empty()) slot = ended_[0] ? 1 : 0;
        if (ended_[slot]) {
            setError("Parallel encoder ended before its submitted frames");
            return false;
        }
        if (!refill(slot, muxer)) return false;
        auto& queue = lanes_[slot].queue();
        if (queue.empty()) continue;
        auto& entry = queue.front();
        if (entry.kind == Kind::Format) {
            auto next = std::move(entry.format);
            queue.pop();
            if (!updateFormat(slot, std::move(next), muxer)) return false;
        } else if (entry.kind == Kind::Sample) {
            const bool ok = consume(slot, entry, muxer);
            queue.pop();
            if (!ok) return false;
        } else {
            queue.pop();
            if (!awaitingEos_) {
                setError("Unexpected video encoder EOS");
                return false;
            }
            ended_[slot] = true;
            if (--awaitingEos_ == 0) {
                if (order_.empty()) return true;
                setError("Missing video samples at parallel encoder EOS");
                return false;
            }
        }
    }
}

}  // namespace evcam::writer
