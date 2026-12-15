#pragma once

#include "diagnostics/timing.h"

#include <algorithm>
#include <atomic>
#include <cstdint>

namespace evcam {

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

// Per reader, not per camera slot: an old encoder read can outlive a rebind.
// Render alone acquires and samples. Either consumer can return the last reference.
class BufferTiming {
public:
    struct Sample {
        unsigned held, peak, returned, reads;
        int64_t readMaxUs, holdMaxUs, encoderTailMaxUs;
    };

    void acquire() {
        const auto held = held_.fetch_add(1, std::memory_order_relaxed) + 1;
        peak_ = std::max(peak_, held);
    }

    void readComplete(int64_t acquiredNs, int64_t doneNs) {
        reads_.fetch_add(1, std::memory_order_relaxed);
        updateMax(readMaxNs_, doneNs - acquiredNs);
    }

    void release(int64_t acquiredNs, int64_t returnedNs, int64_t replacedNs, int64_t lastReadNs) {
        held_.fetch_sub(1, std::memory_order_relaxed);
        returned_.fetch_add(1, std::memory_order_relaxed);
        updateMax(holdMaxNs_, returnedNs - acquiredNs);
        // Exclude the ordinary wait for the next camera frame and the cost
        // of AImage_delete itself. Only a read after replacement extends ownership.
        if (replacedNs && lastReadNs > replacedNs)
            updateMax(encoderTailMaxNs_, lastReadNs - replacedNs);
    }

    Sample take() {
        const auto held = held_.load(std::memory_order_relaxed);
        const auto peak = peak_;
        peak_ = held;
        return {held, peak, returned_.exchange(0), reads_.exchange(0),
                readMaxNs_.exchange(0) / 1000, holdMaxNs_.exchange(0) / 1000,
                encoderTailMaxNs_.exchange(0) / 1000};
    }

private:
    static void updateMax(std::atomic<int64_t>& peak, int64_t value) {
        auto old = peak.load(std::memory_order_relaxed);
        while (old < value && !peak.compare_exchange_weak(old, value, std::memory_order_relaxed)) {}
    }

    unsigned peak_ = 0;
    std::atomic<unsigned> held_{0}, returned_{0}, reads_{0};
    std::atomic<int64_t> readMaxNs_{0}, holdMaxNs_{0}, encoderTailMaxNs_{0};
};

struct CaptureTiming {
    CaptureCadence sensor, reader;
    BufferTiming buffers;
    std::atomic<unsigned> failures{0}, lost{0}, merged{0};
};

}  // namespace evcam
