#pragma once

#include "storage/mp4_clock.h"

#include <algorithm>
#include <chrono>
#include <cstdint>

namespace evcam::writer {

// The encoder's clock starts at recording start, not at the first output buffer.
class SegmentTimeline {
    using Millis = std::chrono::milliseconds;
    using Micros = std::chrono::microseconds;

public:
    enum class Action { Skip, Start, Append };
    struct Sample {
        Action action;
        WallMs wallMs;
        SegmentPtsUs presentationUs;
        bool requestSync;
        bool syncOverdue;
    };

    SegmentTimeline(WallMs startWallMs, Millis durationMs, int fps, int periodicFrames = 0)
        : startWallMs_(startWallMs), durationMs_(durationMs), frameMs_((999LL + fps) / fps),
          periodicFrames_(periodicFrames), defaultFrameUs_(1'000'000LL / std::max(1, fps)) {}

    bool periodicOnly() const { return periodicFrames_ > 0; }

    // Called only after next() has selected the opening sync sample.
    void setDurationAtStart(Millis durationMs) {
        durationMs_ = durationMs;
        alignBoundary(wallAt(firstUs_));
    }

    Millis remainingMs(WallMs wallMs) const { return std::max(Millis{}, boundaryMs_ - wallMs); }

    WallMs forecastStartWallMs(WallMs wallMs) const {
        const auto baseMs = std::max(wallMs, boundaryMs_);
        if (!periodicOnly() || lastElapsedUs_ < RecordingPtsUs{}) return baseMs;
        const auto sumUs = intervalCount_ > 0 ? intervalSumUs_ : defaultFrameUs_;
        const int count = intervalCount_ > 0 ? intervalCount_ : 1;
        if (sumUs <= Micros{}) return baseMs;
        int64_t frames = framesUntilIdr_;
        for (;;) {
            const auto nextIdrUs = lastElapsedUs_ + (frames * sumUs + Micros{count / 2}) / count;
            const auto candidateMs = wallAt(nextIdrUs);
            if (candidateMs >= boundaryMs_) return std::max(baseMs, candidateMs);
            frames += periodicFrames_;
        }
    }

    void requireSync() {
        firstUs_ = lastElapsedUs_ = overdueSinceUs_ = RecordingPtsUs{-1};
        intervalSumUs_ = {};
        intervalCount_ = intervalIndex_ = 0;
        boundaryMs_ = requestMs_ = {};
        overdueSamples_ = 0;
    }

    Sample next(RecordingPtsUs elapsedUs, bool sync) {
        if (lastElapsedUs_ >= RecordingPtsUs{}) {
            const auto deltaUs = elapsedUs - lastElapsedUs_;
            if (deltaUs >= Millis{5} && deltaUs <= Millis{250}) {
                if (intervalCount_ == kIntervalWindow) intervalSumUs_ -= intervals_[intervalIndex_];
                else ++intervalCount_;
                intervals_[intervalIndex_] = deltaUs;
                intervalSumUs_ += deltaUs;
                intervalIndex_ = (intervalIndex_ + 1) % kIntervalWindow;
            }
        }
        lastElapsedUs_ = elapsedUs;
        const auto wallMs = wallAt(elapsedUs);
        // 边界前的 IDR 也会重启硬件周期；相机断流和帧率提示都不能代替实际出帧数。
        if (sync) framesUntilIdr_ = periodicFrames_;
        else if (framesUntilIdr_ > 0) --framesUntilIdr_;
        if (sync && wallMs >= boundaryMs_) {
            // Skip missed buckets after a stall, without drifting by the keyframe delay.
            alignBoundary(wallMs);
            firstUs_ = elapsedUs;
            overdueSinceUs_ = RecordingPtsUs{-1};
            overdueSamples_ = 0;
            clock_ = {};
            return {Action::Start, wallMs, clock_.next(SegmentPtsUs{}), false, false};
        }

        // Request one frame early. A codec may ignore the request or respond too early.
        const bool request = !periodicOnly() && wallMs >= requestMs_;
        if (request) requestMs_ = wallMs + Millis{500};
        if (firstUs_ < RecordingPtsUs{}) return {Action::Skip, wallMs, {}, request, false};

        bool overdue = false;
        if (wallMs >= boundaryMs_) {
            if (overdueSinceUs_ < RecordingPtsUs{}) overdueSinceUs_ = elapsedUs;
            ++overdueSamples_;
            overdue = framesUntilIdr_ == 0 && overdueSamples_ >= kOverdueMinSamples &&
                      elapsedUs - overdueSinceUs_ >= kOverdueUs;
        }
        const SegmentPtsUs local{elapsedUs - firstUs_};
        return {Action::Append, wallMs, clock_.next(local), request, overdue};
    }

private:
    // Use the fixed session anchor, never a fresh wall-clock reading. A system
    // time adjustment during capture cannot shift a rotation or a filename.
    WallMs wallAt(RecordingPtsUs pts) const {
        return startWallMs_ + std::chrono::duration_cast<Millis>(pts - RecordingPtsUs{});
    }

    void alignBoundary(WallMs wallMs) {
        const auto bucket = wallMs - (wallMs - WallMs{}) % durationMs_;
        constexpr WallMs limit{INT64_MAX};
        boundaryMs_ = bucket > limit - durationMs_ ? limit : bucket + durationMs_;
        requestMs_ = boundaryMs_ - frameMs_;
    }

    const WallMs startWallMs_;
    Millis durationMs_;
    const Millis frameMs_;
    const int periodicFrames_;
    int framesUntilIdr_ = 0;
    Mp4Clock clock_;
    static constexpr int kOverdueMinSamples = 15;
    static constexpr Micros kOverdueUs{2'500'000};
    static constexpr int kIntervalWindow = 16;
    const Micros defaultFrameUs_;
    Micros intervals_[kIntervalWindow]{};
    Micros intervalSumUs_{};
    int intervalCount_ = 0, intervalIndex_ = 0;
    RecordingPtsUs firstUs_{-1}, lastElapsedUs_{-1};
    WallMs boundaryMs_{}, requestMs_{};
    RecordingPtsUs overdueSinceUs_{-1};
    int overdueSamples_ = 0;
};

}  // namespace evcam::writer
