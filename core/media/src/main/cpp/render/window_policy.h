#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <optional>

namespace evcam {

// Owned by one output on the render thread. Select exact nearest ranks in
// place only at reporting time; a busy output cannot crowd out another one.
class SwapTiming {
public:
    using Clock = std::chrono::steady_clock;
    struct Report {
        unsigned count, skips;
        int64_t p95Us, p99Us, maxUs;
    };

    void skip() { ++skips_; }

    std::optional<Report> record(Clock::time_point end, Clock::duration elapsed) {
        if (!count_) due_ = end + std::chrono::seconds(10);
        const int64_t us = std::chrono::duration_cast<std::chrono::microseconds>(elapsed).count();
        samples_[count_++] = us;
        maxUs_ = std::max(maxUs_, us);
        if (count_ < samples_.size() && end < due_) return std::nullopt;

        const auto first = samples_.begin(), last = first + count_;
        const auto p95 = first + (count_ * 95 - 1) / 100;
        const auto p99 = first + (count_ * 99 - 1) / 100;
        std::nth_element(first, p95, last);
        if (p99 != p95) std::nth_element(p95 + 1, p99, last);
        Report report{count_, skips_, *p95, *p99, maxUs_};
        count_ = skips_ = 0;
        maxUs_ = 0;
        return report;
    }

private:
    std::array<int64_t, 1024> samples_{};
    Clock::time_point due_{};
    unsigned count_ = 0, skips_ = 0;
    int64_t maxUs_ = 0;
};

// Only optional previews use this gate. No timer: the first new arrival
// beyond the cooldown probes the consumer, and one fast swap restores it.
class PreviewBackoff {
public:
    using Clock = std::chrono::steady_clock;

    bool admit(Clock::time_point now, bool redraw, bool online) {
        if (!online) {
            *this = {};
            return true;
        }
        return redraw || now >= probe_;
    }

    void presented(Clock::time_point end, Clock::duration elapsed) {
        using namespace std::chrono_literals;
        if (elapsed < 16ms) {
            if (slow_) *this = {};
            return;
        }
        if (slow_ < 3) ++slow_;
        if (slow_ < 3) return;
        delay_ = std::min(500ms, std::max(64ms, delay_ * 2));
        probe_ = end + delay_;
    }

private:
    int slow_ = 0;
    std::chrono::milliseconds delay_{};
    Clock::time_point probe_{};
};

// A new EGLSurface is not proof of recovery: it may fail on first use.
// Retry only on render requests, never from a loop or a scheduled wakeup.
class SurfaceRetry {
public:
    using Clock = std::chrono::steady_clock;

    bool failed(Clock::time_point now) {
        using namespace std::chrono_literals;
        constexpr std::array delays{0ms, 100ms, 500ms};
        if (failures_ == delays.size()) return false;
        next_ = now + delays[failures_++];
        return true;
    }

    bool ready(Clock::time_point now) const { return now >= next_; }
    void presented() { failures_ = 0; }

private:
    unsigned failures_ = 0;
    Clock::time_point next_{};
};

}  // namespace evcam
