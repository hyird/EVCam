#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>

namespace evcam {

inline int64_t monotonicNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

inline int64_t ageMs(int64_t nowNs, int64_t eventNs) {
    return eventNs ? std::max<int64_t>(0, nowNs - eventNs) / 1'000'000 : -1;
}

// One serialized callback producer per stream. Render drains the counters without
// waiting for either the camera service or the reader's callback thread.
class CaptureCadence {
public:
    struct Sample {
        unsigned count;
        int64_t maxGapUs, ageMs;
    };

    void record(int64_t timestampNs, int64_t callbackNs) {
        if (previousNs_ >= 0 && timestampNs > previousNs_) {
            const int64_t gap = timestampNs - previousNs_;
            // Render can only reset this to zero. Do not spin on a frame callback.
            if (gap > maxGapNs_.load(std::memory_order_relaxed))
                maxGapNs_.store(gap, std::memory_order_relaxed);
        }
        previousNs_ = timestampNs;
        lastCallbackNs_.store(callbackNs, std::memory_order_relaxed);
        count_.fetch_add(1, std::memory_order_relaxed);
    }

    Sample take(int64_t nowNs) {
        return {count_.exchange(0, std::memory_order_relaxed),
                maxGapNs_.exchange(0, std::memory_order_relaxed) / 1000,
                ageMs(nowNs, lastCallbackNs_.load(std::memory_order_relaxed))};
    }

private:
    int64_t previousNs_ = -1;
    std::atomic<int64_t> lastCallbackNs_{0}, maxGapNs_{0};
    std::atomic<unsigned> count_{0};
};

struct CaptureTiming {
    CaptureCadence sensor, reader;
    std::atomic<unsigned> failures{0}, lost{0}, merged{0};
};

}  // namespace evcam
