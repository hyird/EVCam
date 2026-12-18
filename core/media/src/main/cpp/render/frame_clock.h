#pragma once

#include "media_time.h"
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
    static constexpr std::chrono::nanoseconds kMaxDriftNs{500'000'000};

    std::optional<MappedNs> latch(SensorNs sensorNs, MonotonicNs arrivalNs) {
        if (sensorNs == previousNs_) return std::nullopt;
        // The first observation (or a clock jump) establishes a new pair of
        // anchors. Never subtract a sensor timestamp from a callback timestamp.
        auto mapped = mappedAt(arrivalNs);
        if (previousNs_ >= SensorNs{} && sensorNs > previousNs_) {
            const auto interval = sensorNs - previousNs_;
            const auto drift = (mapped - previousMapped_) - interval;
            if (drift >= -kMaxDriftNs && drift <= kMaxDriftNs) {
                const auto correction = std::clamp(-drift, std::chrono::nanoseconds{}, interval / 4);
                mapped = previousMapped_ + (interval - correction);
            }
        }
        previousNs_ = sensorNs;
        previousMapped_ = mapped;
        return mapped;
    }

private:
    SensorNs previousNs_{-1};
    MappedNs previousMapped_{};
};

// The mapped clock chooses a leader and anchors it to the recording session.
// Its delivery-delay corrections must not shorten intervals within that stream.
class RecordingClock {
public:
    explicit RecordingClock(MonotonicNs startNs) : startNs_(mosaicAt(mappedAt(startNs))) {}

    void forget(int slot) {
        if (slot == leader_) leader_ = -1;
    }

    std::optional<RecordingPtsNs> advance(int slot, SensorNs sensorNs, MosaicNs mosaicNs) {
        if (mosaicNs < startNs_) return std::nullopt;
        const auto mosaicDelta = mosaicNs - mosaicNs_;
        // Even two sensor points are comparable only while the source is unchanged.
        const auto sensorDelta = slot == leader_ && sensorNs > sensorNs_
            ? sensorNs - sensorNs_ : std::chrono::nanoseconds{};
        if (sensorDelta > std::chrono::nanoseconds{} &&
            sensorDelta - mosaicDelta <= FrameClock::kMaxDriftNs &&
            mosaicDelta - sensorDelta <= FrameClock::kMaxDriftNs) {
            ptsNs_ = ptsNs_ + sensorDelta;
        } else {
            // A calibrated peer may still be behind the outgoing leader's PTS.
            // Keep the observed transition gap rather than squeezing it to 1 us.
            const RecordingPtsNs elapsed{mosaicNs - startNs_};
            ptsNs_ = elapsed > ptsNs_ ? elapsed : ptsNs_ + mosaicDelta;
        }
        leader_ = slot;
        sensorNs_ = sensorNs;
        mosaicNs_ = mosaicNs;
        return ptsNs_;
    }

private:
    int leader_ = -1;
    MosaicNs startNs_, mosaicNs_{};
    SensorNs sensorNs_{};
    RecordingPtsNs ptsNs_{-1};
};

// Keep the first wake deadline fixed, but pair acquireLatestImageAsync with
// the newest callback. A burst must not backdate capture PTS or input health.
struct ArrivalBatch {
    unsigned dirty = 0;
    std::array<MonotonicNs, kCameraCount> firstNs{}, latestNs{};

    bool queue(int slot, MonotonicNs arrivalNs) {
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
    static constexpr std::chrono::nanoseconds kWindowNs{1'500'000};
    static constexpr std::chrono::nanoseconds kCompositeWindowNs{6'000'000};
    static constexpr std::chrono::nanoseconds kBackgroundWindowNs{8'000'000};
    static constexpr std::chrono::nanoseconds kMinPeriodNs{5'000'000};
    static constexpr std::chrono::nanoseconds kMaxLeaderHoldNs{16'000'000};

    ArrivalCoalescer() { lastArrivalNs_.fill(MonotonicNs::min()); }

    void forget(int slot) {
        if (slot < 0 || slot >= kCameraCount) return;
        lastArrivalNs_[slot] = MonotonicNs::min();
        periodNs_[slot] = {};
    }

    void consumed(unsigned dirtyMask, const std::array<MonotonicNs, kCameraCount>& arrivalNs) {
        for (int i = 0; i < kCameraCount; ++i) {
            if (!(dirtyMask & (1u << i))) continue;
            const auto stamp = arrivalNs[i];
            if (lastArrivalNs_[i] != MonotonicNs::min() && stamp > lastArrivalNs_[i]) {
                const auto delta = stamp - lastArrivalNs_[i];
                if (delta >= kMinPeriodNs && delta <= kMaxPeriodNs) {
                    periodNs_[i] = periodNs_[i] > std::chrono::nanoseconds{} ? (periodNs_[i] * 3 + delta) / 4 : delta;
                } else {
                    periodNs_[i] = {};
                }
            }
            lastArrivalNs_[i] = stamp;
        }
    }

    std::optional<MonotonicNs> deadlineNs(unsigned dirtyMask, unsigned onlineMask,
                                          const std::array<MonotonicNs, kCameraCount>& pendingArrivalNs,
                                          MonotonicNs nowNs, std::chrono::nanoseconds windowNs = kWindowNs,
                                          int mosaicLeader = -1) const {
        using std::chrono::nanoseconds;
        if (!dirtyMask || windowNs <= nanoseconds{} || (dirtyMask & onlineMask) == onlineMask) return std::nullopt;
        auto earliestDirty = nowNs;
        for (int i = 0; i < kCameraCount; ++i) {
            if (dirtyMask & (1u << i)) earliestDirty = std::min(earliestDirty, pendingArrivalNs[i]);
        }

        auto anchor = earliestDirty;
        auto maxSafeLimit = MonotonicNs::max();
        if (mosaicLeader >= 0 && mosaicLeader < kCameraCount) {
            const unsigned leaderBit = 1u << mosaicLeader;
            const auto leaderPeriod = periodNs_[mosaicLeader];
            if ((onlineMask & leaderBit) && leaderPeriod > nanoseconds{}) {
                bool compatible = true;
                for (int i = 0; i < kCameraCount; ++i) {
                    if (!(dirtyMask & (1u << i))) continue;
                    if (periodNs_[i] <= nanoseconds{} || periodNs_[i] * 5 < leaderPeriod * 4) {
                        compatible = false;
                        break;
                    }
                    // Never hold an un-acquired frame in AImageReader past half a sensor
                    // period: while a buffer sits un-acquired, AImageReader suppresses
                    // onImageAvailable for the next frame and acquireLatest silently drops it.
                    const auto maxHold = std::min(periodNs_[i] / 2, kMaxLeaderHoldNs);
                    maxSafeLimit = std::min(maxSafeLimit, pendingArrivalNs[i] + maxHold);
                }
                if (compatible) {
                    if (!(dirtyMask & leaderBit)) {
                        const auto expectedLeader = lastArrivalNs_[mosaicLeader] + leaderPeriod;
                        const auto grace = std::min(kWindowNs, leaderPeriod / 4);
                        const auto limit = expectedLeader + grace;
                        if (limit > nowNs && limit <= maxSafeLimit) return limit;
                    } else {
                        anchor = pendingArrivalNs[mosaicLeader];
                    }
                }
            }
        }

        auto matchedLimit = nowNs;
        for (int i = 0; i < kCameraCount; ++i) {
            const unsigned bit = 1u << i;
            if (!(onlineMask & bit) || (dirtyMask & bit) || periodNs_[i] <= nanoseconds{}) continue;
            const auto cap = std::min(windowNs, periodNs_[i] / 4);
            auto limit = anchor + cap;
            if (anchor != earliestDirty) limit = std::min(limit, maxSafeLimit);
            if (nowNs >= limit) continue;
            const auto expected = lastArrivalNs_[i] + periodNs_[i];
            if (expected >= anchor - cap && expected <= limit) {
                matchedLimit = std::max(matchedLimit, limit);
            }
        }
        return matchedLimit > nowNs ? std::optional{matchedLimit} : std::nullopt;
    }

private:
    static constexpr std::chrono::nanoseconds kMaxPeriodNs{100'000'000};
    std::array<MonotonicNs, kCameraCount> lastArrivalNs_;
    std::array<std::chrono::nanoseconds, kCameraCount> periodNs_{};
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
    using Captures = std::array<std::optional<MappedNs>, kCameraCount>;

    int leader() const { return leader_; }

    void forget(int slot) {
        last_[slot].reset();
        if (leader_ == slot) {
            leader_ = -1;
            periodNs_ = {};
        }
    }

    std::optional<MosaicNs> advance(const Captures& captures) {
        int next = -1;
        std::chrono::nanoseconds interval{};
        for (int i = 0; i < kCameraCount; ++i) {
            if (!captures[i]) continue;
            const auto stamp = *captures[i];
            const auto previous = last_[i];
            last_[i] = stamp;
            if (stamp <= startNs_) continue;
            if (leader_ >= 0 && i != leader_ && !canLead(previous, stamp)) continue;
            if (next < 0 || i == leader_ || (next != leader_ && stamp > *captures[next])) {
                next = i;
                interval = previous ? stamp - *previous : std::chrono::nanoseconds{};
            }
        }
        if (next < 0) return std::nullopt;
        periodNs_ = std::max(interval, std::chrono::nanoseconds{});
        leader_ = next;
        startNs_ = *captures[next];
        return mosaicAt(startNs_);
    }

private:
    bool canLead(std::optional<MappedNs> previous, MappedNs stamp) const {
        // At startup any slot in the first batch may be the only one to continue.
        if (periodNs_ == std::chrono::nanoseconds{}) return previous.has_value();
        // Two fresh captures inside one observed period indicate a faster input.
        if (stamp - startNs_ < periodNs_) return previous && *previous >= startNs_;

        // The first callback crossing the boundary can just be an offset peer
        // arriving ahead of the leader. Switch if it has already crossed twice,
        // or has not contributed since the last mosaic.
        return !previous || *previous <= startNs_ || *previous - startNs_ >= periodNs_;
    }

    Captures last_{};
    int leader_ = -1;
    MappedNs startNs_{-1};
    std::chrono::nanoseconds periodNs_{};
};

}  // namespace evcam
