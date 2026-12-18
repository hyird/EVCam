#pragma once

#include "renderer.h"

#include <algorithm>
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
    static constexpr int64_t kMaxDriftNs = 500'000'000;

    std::optional<int64_t> latch(int64_t sensorNs, int64_t arrivalNs) {
        if (sensorNs == previousNs_) return std::nullopt;
        const int64_t candidate = arrivalNs - sensorNs;
        if (previousNs_ < 0 || sensorNs < previousNs_ ||
            candidate - offsetNs_ > kMaxDriftNs || offsetNs_ - candidate > kMaxDriftNs) {
            offsetNs_ = candidate;
        } else if (candidate < offsetNs_) {
            const int64_t step = (sensorNs - previousNs_) / 4;
            offsetNs_ -= std::min(offsetNs_ - candidate, step);
        }
        previousNs_ = sensorNs;
        return sensorNs + offsetNs_;
    }

private:
    int64_t previousNs_ = -1, offsetNs_ = 0;
};

// The mapped clock chooses a leader and anchors it to the recording session.
// Its delivery-delay corrections must not shorten intervals within that stream.
class RecordingClock {
public:
    explicit RecordingClock(int64_t startNs) : startNs_(startNs) {}

    void forget(int slot) {
        if (slot == leader_) leader_ = -1;
    }

    std::optional<int64_t> advance(int slot, int64_t sensorNs, int64_t mappedNs) {
        if (mappedNs < startNs_) return std::nullopt;
        const int64_t sensorDelta = sensorNs - sensorNs_;
        const int64_t mappedDelta = mappedNs - mappedNs_;
        if (slot == leader_ && sensorDelta > 0 &&
            sensorDelta - mappedDelta <= FrameClock::kMaxDriftNs &&
            mappedDelta - sensorDelta <= FrameClock::kMaxDriftNs) {
            ptsNs_ += sensorDelta;
        } else {
            // A calibrated peer may still be behind the outgoing leader's PTS.
            // Keep the observed transition gap rather than squeezing it to 1 us.
            const int64_t elapsed = mappedNs - startNs_;
            ptsNs_ = elapsed > ptsNs_ ? elapsed : ptsNs_ + mappedDelta;
        }
        leader_ = slot;
        sensorNs_ = sensorNs;
        mappedNs_ = mappedNs;
        return ptsNs_;
    }

private:
    int leader_ = -1;
    int64_t startNs_, sensorNs_ = 0, mappedNs_ = 0, ptsNs_ = -1;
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

// Multi-channel automotive deserializers and G2D converters deliver same-exposure
// frames across Binder within ~0.2-7 ms. Use a tight micro-window for single-camera
// turn-signal previews, and wider windows (still capped at period / 4) for quad
// composite or headless background recording; asynchronous peers render with zero delay.
class ArrivalCoalescer {
public:
    static constexpr int64_t kWindowNs = 1'500'000;
    static constexpr int64_t kCompositeWindowNs = 6'000'000;
    static constexpr int64_t kBackgroundWindowNs = 8'000'000;
    static constexpr int64_t kMinPeriodNs = 5'000'000;
    static constexpr int64_t kMaxLeaderHoldNs = 16'000'000;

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
                                      int64_t nowNs, int64_t windowNs = kWindowNs,
                                      int mosaicLeader = -1) const {
        if (!dirtyMask || windowNs <= 0 || (dirtyMask & onlineMask) == onlineMask) return std::nullopt;
        int64_t earliestDirty = nowNs;
        for (int i = 0; i < kCameraCount; ++i) {
            if (dirtyMask & (1u << i)) earliestDirty = std::min(earliestDirty, pendingArrivalNs[i]);
        }

        int64_t anchor = earliestDirty;
        int64_t maxSafeLimit = INT64_MAX;
        if (mosaicLeader >= 0 && mosaicLeader < kCameraCount) {
            const unsigned leaderBit = 1u << mosaicLeader;
            const int64_t leaderPeriod = periodNs_[mosaicLeader];
            if ((onlineMask & leaderBit) && leaderPeriod > 0 && lastArrivalNs_[mosaicLeader] >= 0) {
                bool compatible = true;
                for (int i = 0; i < kCameraCount; ++i) {
                    if (!(dirtyMask & (1u << i))) continue;
                    if (periodNs_[i] <= 0 || periodNs_[i] * 5 < leaderPeriod * 4) {
                        compatible = false;
                        break;
                    }
                    // Never hold an un-acquired frame in AImageReader past half a sensor
                    // period: while a buffer sits un-acquired, AImageReader suppresses
                    // onImageAvailable for the next frame and acquireLatest silently drops it.
                    const int64_t maxHold = std::min(periodNs_[i] / 2, kMaxLeaderHoldNs);
                    maxSafeLimit = std::min(maxSafeLimit, pendingArrivalNs[i] + maxHold);
                }
                if (compatible) {
                    if (!(dirtyMask & leaderBit)) {
                        const int64_t expectedLeader = lastArrivalNs_[mosaicLeader] + leaderPeriod;
                        const int64_t grace = std::min(kWindowNs, leaderPeriod / 4);
                        const int64_t limit = expectedLeader + grace;
                        if (limit > nowNs && limit <= maxSafeLimit) return limit;
                    } else {
                        anchor = pendingArrivalNs[mosaicLeader];
                    }
                }
            }
        }

        int64_t matchedLimit = 0;
        for (int i = 0; i < kCameraCount; ++i) {
            const unsigned bit = 1u << i;
            if (!(onlineMask & bit) || (dirtyMask & bit) || periodNs_[i] <= 0 || lastArrivalNs_[i] < 0)
                continue;
            const int64_t cap = std::min(windowNs, periodNs_[i] / 4);
            if (cap <= 0) continue;
            int64_t limit = anchor + cap;
            if (anchor != earliestDirty) limit = std::min(limit, maxSafeLimit);
            if (nowNs >= limit) continue;
            const int64_t expected = lastArrivalNs_[i] + periodNs_[i];
            if (expected >= anchor - cap && expected <= limit) {
                matchedLimit = std::max(matchedLimit, limit);
            }
        }
        return matchedLimit > nowNs ? std::optional<int64_t>(matchedLimit) : std::nullopt;
    }

private:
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

    int leader() const { return leader_; }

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
