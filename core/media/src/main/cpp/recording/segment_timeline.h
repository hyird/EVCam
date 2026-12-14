#pragma once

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
    };

    SegmentTimeline(int64_t startWallMs, int64_t durationMs, int fps)
        : startWallMs_(startWallMs), durationMs_(durationMs), frameMs_((999LL + fps) / fps) {}

    // Called only after next() has selected the opening sync sample.
    void setDurationAtStart(int64_t durationMs) {
        durationMs_ = durationMs;
        alignBoundary(startWallMs_ + firstUs_ / 1000);
    }

    void requireSync() {
        firstUs_ = -1;
        boundaryMs_ = requestMs_ = 0;
    }

    Sample next(int64_t elapsedUs, bool sync) {
        const int64_t wallMs = startWallMs_ + elapsedUs / 1000;
        if (sync && wallMs >= boundaryMs_) {
            // Skip missed buckets after a stall, without drifting by the keyframe delay.
            alignBoundary(wallMs);
            firstUs_ = elapsedUs;
            lastUs_ = 0;
            return {Action::Start, wallMs, 0, false};
        }

        // Request one frame early. A codec may ignore the request or respond too early.
        const bool request = wallMs >= requestMs_;
        if (request) requestMs_ = wallMs + 500;
        if (firstUs_ < 0) return {Action::Skip, wallMs, 0, request};

        lastUs_ = std::max(lastUs_ + 1, elapsedUs - firstUs_);
        return {Action::Append, wallMs, lastUs_, request};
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
    int64_t firstUs_ = -1, lastUs_ = 0, boundaryMs_ = 0, requestMs_ = 0;
};

}  // namespace evcam::writer
