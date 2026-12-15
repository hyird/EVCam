#pragma once

#include "renderer.h"

#include <array>
#include <chrono>
#include <cstdint>
#include <optional>

namespace evcam {

// Image timestamps are monotonic within a camera, not necessarily comparable
// across cameras. Track the minimum observed transport delay with slew limiting so
// first-frame Looper jitter cannot permanently skew cross-camera timestamps.
class FrameClock {
public:
    std::optional<int64_t> latch(int64_t sensorNs, int64_t arrivalNs) {
        if (sensorNs == previousNs_) return std::nullopt;
        const int64_t candidate = arrivalNs - sensorNs;
        if (previousNs_ < 0 || sensorNs < previousNs_ || candidate - offsetNs_ > kMaxDriftNs) {
            offsetNs_ = candidate;
        } else if (candidate < offsetNs_) {
            const int64_t step = (sensorNs - previousNs_) / 4;
            offsetNs_ -= std::min(offsetNs_ - candidate, step);
        }
        previousNs_ = sensorNs;
        return sensorNs + offsetNs_;
    }

private:
    static constexpr int64_t kMaxDriftNs = 500'000'000;
    int64_t previousNs_ = -1, offsetNs_ = 0;
};

// Keep the first wake deadline fixed, but pair acquireLatestImageAsync with
// the newest callback. A burst must not backdate capture PTS or input health.
struct ArrivalBatch {
    unsigned dirty = 0;
    std::array<int64_t, kCameraCount> firstNs{}, latestNs{};

    bool queue(int slot, int64_t arrivalNs) {
        const unsigned bit = 1u << slot;
        latestNs[slot] = arrivalNs;
        if (dirty & bit) return false;
        firstNs[slot] = arrivalNs;
        dirty |= bit;
        return true;
    }
};

// Multi-channel automotive deserializers deliver same-exposure frames across
// Binder within ~0.2-1.5 ms. Coalesce only active phase-locked peers due inside
// that micro-window; static or asynchronous inputs render with zero delay.
class ArrivalCoalescer {
public:
    static constexpr int64_t kWindowNs = 1'500'000;

    void forget(int slot) {
        if (slot < 0 || slot >= kCameraCount) return;
        lastArrivalNs_[slot] = -1;
        periodNs_[slot] = 0;
    }

    void consumed(unsigned dirtyMask, const std::array<int64_t, kCameraCount>& arrivalNs) {
        for (int i = 0; i < kCameraCount; ++i) {
            if (!(dirtyMask & (1u << i))) continue;
            const int64_t stamp = arrivalNs[i];
            if (lastArrivalNs_[i] >= 0 && stamp > lastArrivalNs_[i]) {
                const int64_t delta = stamp - lastArrivalNs_[i];
                if (delta >= kMinPeriodNs && delta <= kMaxPeriodNs) {
                    periodNs_[i] = periodNs_[i] > 0 ? (periodNs_[i] * 3 + delta) / 4 : delta;
                } else {
                    periodNs_[i] = 0;
                }
            }
            lastArrivalNs_[i] = stamp;
        }
    }

    std::optional<int64_t> deadlineNs(unsigned dirtyMask, unsigned onlineMask,
                                      const std::array<int64_t, kCameraCount>& pendingArrivalNs,
                                      int64_t nowNs) const {
        if (!dirtyMask || (dirtyMask & onlineMask) == onlineMask) return std::nullopt;
        int64_t earliestDirty = nowNs;
        for (int i = 0; i < kCameraCount; ++i) {
            if (dirtyMask & (1u << i)) earliestDirty = std::min(earliestDirty, pendingArrivalNs[i]);
        }
        const int64_t limit = earliestDirty + kWindowNs;
        if (nowNs >= limit) return std::nullopt;
        for (int i = 0; i < kCameraCount; ++i) {
            const unsigned bit = 1u << i;
            if (!(onlineMask & bit) || (dirtyMask & bit) || periodNs_[i] <= 0 || lastArrivalNs_[i] < 0)
                continue;
            const int64_t expected = lastArrivalNs_[i] + periodNs_[i];
            if (expected >= earliestDirty - kWindowNs && expected <= limit) return limit;
        }
        return std::nullopt;
    }

private:
    static constexpr int64_t kMinPeriodNs = 5'000'000;
    static constexpr int64_t kMaxPeriodNs = 100'000'000;
    std::array<int64_t, kCameraCount> lastArrivalNs_{-1, -1, -1, -1};
    std::array<int64_t, kCameraCount> periodNs_{};
};

// Only a newly latched sensor timestamp extends the deadline. A callback by
// itself can be stale or refer to a failed acquisition.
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
