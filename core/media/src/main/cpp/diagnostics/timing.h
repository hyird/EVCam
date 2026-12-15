#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <optional>

namespace evcam {

inline int64_t monotonicNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

inline int64_t ageMs(int64_t nowNs, int64_t eventNs) {
    return eventNs ? std::max<int64_t>(0, nowNs - eventNs) / 1'000'000 : -1;
}

inline int64_t elapsedUs(std::chrono::steady_clock::duration elapsed) {
    return std::chrono::duration_cast<std::chrono::microseconds>(elapsed).count();
}

inline int64_t elapsedUsSince(std::chrono::steady_clock::time_point start) {
    return elapsedUs(std::chrono::steady_clock::now() - start);
}

// Each source owns its gate; a slow window must not silence a different output.
class WarningGate {
public:
    bool admit(std::chrono::steady_clock::time_point now) {
        if (now < next_) return false;
        next_ = now + std::chrono::seconds(5);
        return true;
    }
private:
    std::chrono::steady_clock::time_point next_{};
};

// Fixed storage per producer. Select exact nearest ranks only when reporting.
class TimingWindow {
public:
    using Clock = std::chrono::steady_clock;
    struct Report {
        unsigned count, skips;
        int64_t p95Us, p99Us, maxUs;
    };

    void skip() { ++skips_; }

    std::optional<Report> record(Clock::time_point end, Clock::duration elapsed) {
        if (!count_) due_ = end + std::chrono::seconds(10);
        const auto us = elapsedUs(elapsed);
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

}  // namespace evcam
