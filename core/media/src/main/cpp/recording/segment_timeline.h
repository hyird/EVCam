#pragma once

#include "storage/mp4_clock.h"

#include <algorithm>
#include <cstdint>

namespace evcam::writer {

// The encoder's clock starts at recording start, not at the first output buffer.
class SegmentTimeline {
public:
    enum class Action { Skip, Start, Append };
    struct Sample {
        Action action;
        int64_t wallMs;
        int64_t presentationUs;
        bool requestSync;
        bool syncOverdue;
    };

    SegmentTimeline(int64_t startWallMs, int64_t durationMs, int fps, int periodicFrames = 0)
        : startWallMs_(startWallMs), durationMs_(durationMs), frameMs_((999LL + fps) / fps),
          periodicFrames_(periodicFrames), defaultFrameUs_(1'000'000LL / std::max(1, fps)) {}

    bool periodicOnly() const { return periodicFrames_ > 0; }

    // Called only after next() has selected the opening sync sample.
    void setDurationAtStart(int64_t durationMs) {
        durationMs_ = durationMs;
        alignBoundary(startWallMs_ + firstUs_ / 1000);
    }

    int64_t remainingMs(int64_t wallMs) const { return std::max<int64_t>(0, boundaryMs_ - wallMs); }

    int64_t forecastStartWallMs(int64_t wallMs) const {
        const int64_t baseMs = std::max(wallMs, boundaryMs_);
        if (!periodicOnly() || lastElapsedUs_ < 0) return baseMs;
        const int64_t sumUs = intervalCount_ > 0 ? intervalSumUs_ : defaultFrameUs_;
        const int64_t count = intervalCount_ > 0 ? intervalCount_ : 1;
        if (sumUs <= 0) return baseMs;
        int64_t frames = framesUntilIdr_;
        for (;;) {
            const int64_t nextIdrUs = lastElapsedUs_ + (frames * sumUs + count / 2) / count;
            const int64_t candidateMs = startWallMs_ + nextIdrUs / 1000;
            if (candidateMs >= boundaryMs_) return std::max(baseMs, candidateMs);
            frames += periodicFrames_;
        }
    }

    void requireSync() {
        firstUs_ = -1;
        lastElapsedUs_ = -1;
        intervalSumUs_ = 0;
        intervalCount_ = intervalIndex_ = 0;
        boundaryMs_ = requestMs_ = 0;
        overdueSinceUs_ = -1;
        overdueSamples_ = 0;
    }

    Sample next(int64_t elapsedUs, bool sync) {
        if (lastElapsedUs_ >= 0) {
            const int64_t deltaUs = elapsedUs - lastElapsedUs_;
            if (deltaUs >= 5'000 && deltaUs <= 250'000) {
                if (intervalCount_ == kIntervalWindow) intervalSumUs_ -= intervals_[intervalIndex_];
                else ++intervalCount_;
                intervals_[intervalIndex_] = deltaUs;
                intervalSumUs_ += deltaUs;
                intervalIndex_ = (intervalIndex_ + 1) % kIntervalWindow;
            }
        }
        lastElapsedUs_ = elapsedUs;
        const int64_t wallMs = startWallMs_ + elapsedUs / 1000;
        // 边界前的 IDR 也会重启硬件周期；相机断流和帧率提示都不能代替实际出帧数。
        if (sync) framesUntilIdr_ = periodicFrames_;
        else if (framesUntilIdr_ > 0) --framesUntilIdr_;
        if (sync && wallMs >= boundaryMs_) {
            // Skip missed buckets after a stall, without drifting by the keyframe delay.
            alignBoundary(wallMs);
            firstUs_ = elapsedUs;
            overdueSinceUs_ = -1;
            overdueSamples_ = 0;
            clock_ = {};
            return {Action::Start, wallMs, clock_.next(0), false, false};
        }

        // Request one frame early. A codec may ignore the request or respond too early.
        const bool request = !periodicOnly() && wallMs >= requestMs_;
        if (request) requestMs_ = wallMs + 500;
        if (firstUs_ < 0) return {Action::Skip, wallMs, 0, request, false};

        bool overdue = false;
        if (wallMs >= boundaryMs_) {
            if (overdueSinceUs_ < 0) overdueSinceUs_ = elapsedUs;
            ++overdueSamples_;
            overdue = framesUntilIdr_ == 0 && overdueSamples_ >= kOverdueMinSamples &&
                      elapsedUs - overdueSinceUs_ >= kOverdueUs;
        }
        return {Action::Append, wallMs, clock_.next(elapsedUs - firstUs_), request, overdue};
    }

private:
    void alignBoundary(int64_t wallMs) {
        const int64_t bucket = wallMs - wallMs % durationMs_;
        boundaryMs_ = bucket > INT64_MAX - durationMs_ ? INT64_MAX : bucket + durationMs_;
        requestMs_ = boundaryMs_ - frameMs_;
    }

    const int64_t startWallMs_;
    int64_t durationMs_;
    const int64_t frameMs_;
    const int periodicFrames_;
    int framesUntilIdr_ = 0;
    Mp4Clock clock_;
    static constexpr int kOverdueMinSamples = 15;
    static constexpr int64_t kOverdueUs = 2'500'000;
    static constexpr int kIntervalWindow = 16;
    const int64_t defaultFrameUs_;
    int64_t intervals_[kIntervalWindow]{};
    int64_t intervalSumUs_ = 0;
    int intervalCount_ = 0, intervalIndex_ = 0;
    int64_t firstUs_ = -1, lastElapsedUs_ = -1;
    int64_t boundaryMs_ = 0, requestMs_ = 0;
    int64_t overdueSinceUs_ = -1;
    int overdueSamples_ = 0;
};

}  // namespace evcam::writer
