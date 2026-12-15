#pragma once

#include <algorithm>
#include <cstdint>

namespace evcam::writer {

// Android's MPEG4Writer advances DTS by at least 100 us and can adjust a
// duration by another <100 us when coalescing entries in the MP4 time table.
// Leave room for both. Always use the original timestamp once it catches up.
inline constexpr int64_t kMuxAdjustmentUs = 100;

class Mp4Clock {
public:
    int64_t next(int64_t ptsUs) {
        lastUs_ = std::max(ptsUs, lastUs_ + kMinStepUs);
        return lastUs_;
    }

private:
    static constexpr int64_t kMinStepUs = 2 * kMuxAdjustmentUs;
    int64_t lastUs_ = -kMinStepUs;
};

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
          periodicFrames_(periodicFrames) {}

    bool periodicOnly() const { return periodicFrames_ > 0; }

    // Called only after next() has selected the opening sync sample.
    void setDurationAtStart(int64_t durationMs) {
        durationMs_ = durationMs;
        alignBoundary(startWallMs_ + firstUs_ / 1000);
    }

    int64_t remainingMs(int64_t wallMs) const { return std::max<int64_t>(0, boundaryMs_ - wallMs); }

    void requireSync() {
        firstUs_ = -1;
        boundaryMs_ = requestMs_ = 0;
        overdueSinceUs_ = -1;
        overdueSamples_ = 0;
    }

    Sample next(int64_t elapsedUs, bool sync) {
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
    int64_t firstUs_ = -1, boundaryMs_ = 0, requestMs_ = 0;
    int64_t overdueSinceUs_ = -1;
    int overdueSamples_ = 0;
};

}  // namespace evcam::writer
