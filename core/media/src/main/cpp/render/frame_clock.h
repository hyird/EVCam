#pragma once

#include <chrono>
#include <cstdint>
#include <optional>

namespace evcam {

// SurfaceTexture timestamps are monotonic within a camera, not necessarily comparable
// across cameras. Anchor each stream once to the common clock used at frame arrival.
class FrameClock {
public:
    std::optional<int64_t> latch(int64_t sensorNs, int64_t arrivalNs) {
        if (sensorNs == previousNs_) return std::nullopt;
        if (previousNs_ < 0 || sensorNs < previousNs_) offsetNs_ = arrivalNs - sensorNs;
        previousNs_ = sensorNs;
        return sensorNs + offsetNs_;
    }

private:
    int64_t previousNs_ = -1, offsetNs_ = 0;
};

// Only a newly latched sensor timestamp extends the deadline. A callback by
// itself can be stale or refer to a failed updateTexImage.
class InputHealth {
public:
    using Clock = std::chrono::steady_clock;
    using Time = Clock::time_point;
    void received(Time arrival) { deadline_ = arrival + std::chrono::seconds(3); }
    bool online() const { return deadline_ != Time::max(); }
    Time deadline() const { return deadline_; }
    bool expire(Time now) {
        if (now < deadline_) return false;
        deadline_ = Time::max();
        return true;
    }

private:
    Time deadline_ = Time::max();
};

// A burst of four staggered callbacks is one mosaic, not four. The first camera
// to deliver another frame starts the next burst. Never wait for a slower slot.
class MosaicClock {
public:
    bool advance(unsigned changed, int64_t captureNs) {
        if (!changed) return false;
        // A different camera can lead when the previous one stalls. Use the last
        // observed period only to recognize a new burst, never to throttle input.
        const auto delta = captureNs - startNs_;
        if (seen_ && !(seen_ & changed) && (!periodNs_ || delta < periodNs_)) {
            seen_ |= changed;
            return false;
        }
        if ((leader_ & changed) && delta > 0) periodNs_ = delta;
        seen_ = leader_ = changed;
        startNs_ = captureNs;
        return true;
    }

private:
    unsigned seen_ = 0, leader_ = 0;
    int64_t startNs_ = 0, periodNs_ = 0;
};

}  // namespace evcam
