#pragma once

#include "renderer.h"

#include <array>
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

// Prefer the same sensor's clock when the Looper batches several cameras.
// A different camera can lead on its next frame or when the leader stalls.
class MosaicClock {
public:
    using Captures = std::array<std::optional<int64_t>, kCameraCount>;

    void forget(int slot) {
        last_[slot].reset();
        if (leader_ == slot) {
            leader_ = -1;
            periodNs_ = 0;
        }
    }

    std::optional<int64_t> advance(const Captures& captures) {
        int next = -1;
        int64_t interval = 0;
        for (int i = 0; i < kCameraCount; ++i) {
            if (!captures[i]) continue;
            const auto stamp = *captures[i];
            const auto previous = last_[i];
            last_[i] = stamp;
            if (stamp <= startNs_) continue;
            if (leader_ >= 0 && i != leader_ && !canLead(previous, stamp)) continue;
            if (next < 0 || i == leader_ || (next != leader_ && stamp > *captures[next])) {
                next = i;
                interval = previous ? stamp - *previous : 0;
            }
        }
        if (next < 0) return std::nullopt;
        periodNs_ = interval > 0 ? interval : 0;
        leader_ = next;
        startNs_ = *captures[next];
        return startNs_;
    }

private:
    bool canLead(std::optional<int64_t> previous, int64_t stamp) const {
        // At startup any slot in the first batch may be the only one to continue.
        if (!periodNs_) return previous.has_value();
        // Two fresh captures inside one observed period indicate a faster input.
        if (stamp - startNs_ < periodNs_) return previous && *previous >= startNs_;

        // The first callback crossing the boundary can just be an offset peer
        // arriving ahead of the leader. Switch if it has already crossed twice,
        // or has not contributed since the last mosaic.
        return !previous || *previous <= startNs_ || *previous - startNs_ >= periodNs_;
    }

    Captures last_{};
    int leader_ = -1;
    int64_t startNs_ = -1, periodNs_ = 0;
};

}  // namespace evcam
