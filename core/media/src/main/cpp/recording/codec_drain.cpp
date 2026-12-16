#include "codec_drain.h"

#include "diagnostics/trace.h"
#include "segment_writer.h"

#include <algorithm>
#include <cinttypes>
#include <utility>

namespace evcam::writer {
namespace {
using Stage = RecordingStage;
constexpr int64_t kPollUs = 20'000;
}  // namespace

CodecDrain::CodecDrain(const RecordingConfig& config, MuxQueue<Format>& output)
    : output_(output), count_(config.dual ? 2 : 1), hevc_(config.hevc), bitrate_(config.bitrate) {}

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
}

void CodecDrain::applySync() {
    if (!syncRequest_ || !syncWanted_.exchange(false, std::memory_order_relaxed)) return;
    const auto status = lanes_[0].setParameters(syncRequest_.get());
    if (status != AMEDIA_OK) {
        logWarn("Video sync request rejected (%d); using periodic keyframes", status);
        syncRequest_.reset();
    }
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
    const auto start = Clock::now();
    if (!lane.poll(waitUs, dequeued_, peaks_)) return false;
    pollMaxUs_ = std::max(pollMaxUs_, elapsedUsSince(start));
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

bool CodecDrain::refill(int slot) {
    if (!lanes_[slot].queue().empty()) return count_ == 1 || pollAll();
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

bool CodecDrain::forward(int slot) {
    auto& queue = lanes_[slot].queue();
    const auto& entry = queue.front();
    const bool sample = entry.kind == CodecLane::Queue::Kind::Sample;
    if (sample && count_ == 2 &&
        !order_.matches(entry.ptsUs, (entry.flags & kSyncSample) != 0, entry.payload, hevc_)) {
        setError("Parallel encoder output missing IDR or out of order at %" PRId64 " us", entry.ptsUs);
        return false;
    }
    ScopedTrace trace("EVCamDrain::handoff");
    const auto start = Clock::now();
    if (!output_.send(queue, slot, bitrate_.applied())) {
        setError("Recording output closed");
        return false;
    }
    const auto end = Clock::now();
    // Backpressure from a slow disk is not a codec EOS timeout.
    if (awaitingEos_) deadline_ += std::min(end - start, Clock::time_point::max() - deadline_);
    if (sample && count_ == 2) order_.complete();
    if (auto report = handoffTiming_.record(end, end - start)) {
        logInfo("Drain perf: count=%u pollMaxUs=%" PRId64 " lanePeak=%zu/%zuKB"
                " handoffP95Us=%" PRId64 " handoffMaxUs=%" PRId64,
                report->count, pollMaxUs_, peaks_.depth, peaks_.bytes >> 10, report->p95Us, report->maxUs);
        pollMaxUs_ = 0;
        peaks_ = {};
    }
    return true;
}

bool CodecDrain::run() {
    using Kind = CodecLane::Queue::Kind;
    for (;;) {
        if (interrupted_) {
            setError("Encoder drain interrupted");
            return false;
        }
        const auto timeout = drainMs_.load();
        if (timeout < 0) {
            if (!applyBitrate()) return false;
            applySync();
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
        if (!refill(slot)) return false;
        auto& queue = lanes_[slot].queue();
        if (queue.empty()) continue;
        if (queue.front().kind != Kind::Eos) {
            if (!forward(slot)) return false;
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
