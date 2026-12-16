#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstddef>
#include <future>
#include <thread>

namespace evcam {

// Small, infrequent batches only. The caller participates; leave capacity for
// camera/render work. Never launch helpers from a frame or codec callback.
constexpr size_t batchWidth(size_t tasks, unsigned cores) {
    return std::min<size_t>(tasks, std::clamp(cores / 2, 1u, 4u));
}

template<class Work>
void parallelBatch(size_t tasks, const Work& work) {
    const auto width = tasks < 2 ? tasks : batchWidth(tasks, std::thread::hardware_concurrency());
    if (width < 2) {
        for (size_t i = 0; i < tasks; ++i) work(i);
        return;
    }
    std::atomic<size_t> next{0};
    const auto run = [&] {
        for (;;) {
            const auto i = next.fetch_add(1, std::memory_order_relaxed);
            if (i >= tasks) return;
            work(i);
        }
    };
    // Async futures join even on unwind. If the runtime defers a worker the
    // caller drains its work; helpers own disjoint results, never JNI or EGL.
    std::array<std::future<void>, 3> helpers;
    for (size_t i = 0; i + 1 < width; ++i) helpers[i] = std::async(run);
    run();
    for (size_t i = 0; i + 1 < width; ++i) helpers[i].get();
}

}  // namespace evcam
