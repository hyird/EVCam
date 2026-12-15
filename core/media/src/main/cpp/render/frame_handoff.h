#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <optional>
#include <utility>

namespace evcam {

// A successful Surface swap can still leave a long queue inside MediaCodec.
// Once it backs up, spend GPU work on a new recording frame only as output
// progresses. Allow probes for codecs that buffer or discard inputs internally.
class CodecBacklog {
public:
    bool admit(int64_t ptsNs, int64_t presented, int64_t dequeued, int extraFrames = 0) {
        if (presented - dequeued >= 3 + extraFrames && dequeued == lastDequeued_ && ptsNs - lastNs_ < 250'000'000)
            return false;
        lastDequeued_ = dequeued;
        lastNs_ = ptsNs;
        return true;
    }

private:
    int64_t lastDequeued_ = 0, lastNs_ = 0;
};

// Three banks rotate in order: two can be read by the GPU while the producer
// fills the third. Only one unread frame can ever be queued or withdrawn.
template<class Image>
class FrameHandoff {
public:
    struct Frame {
        int64_t ptsNs = 0;
        Image image{};
    };
    struct Selection {
        Frame* write = nullptr;
        Frame* retired = nullptr;
        bool dropped = false;
    };

    // No producer waits, not even on a mutex. On congestion withdraw the stale
    // queued frame and keep the latest arrival, without doing more GPU copies.
    Selection select(std::optional<int64_t> inputNs) {
        const bool replaced = inputNs && pending_;
        if (inputNs) pending_ = inputNs;
        if (!pending_) return {};
        auto state = state_.load(std::memory_order_acquire);
        if (state == kDeferred) return {nullptr, nullptr, replaced};
        if (state != 0 && state_.compare_exchange_strong(state, kDeferred)) {
            next_ = state - 1;
            return {nullptr, &banks_[next_], true};
        }
        auto& bank = banks_[next_];
        bank.ptsNs = std::max(lastNs_ + 1000, *pending_);
        pending_.reset();
        return {&bank, nullptr, replaced};
    }

    void submit() {
        lastNs_ = banks_[next_].ptsNs;
        state_.store(next_ + 1, std::memory_order_release);
        next_ = (next_ + 1) % kBankCount;
        state_.notify_one();
    }

    // The consumer can finish N after drawing N+1 but before its blocking swap.
    // Consume the pending read exactly once, even if the wait fails.
    template<class Finish>
    bool finishPrevious(Finish finish) {
        auto* frame = std::exchange(previous_, nullptr);
        return !frame || finish(*frame);
    }

    // Taking N+2 lets the producer wrap around to N. Stop before that on a failed read.
    template<class Resume, class Present, class Finish>
    bool consume(const Resume& resume, Present present, Finish finish) {
        while (auto* frame = wait(resume)) {
            const bool submitted = present(*frame);
            if (!finishPrevious(finish)) {
                if (submitted) finish(*frame);
                return false;
            }
            if (!submitted) return false;
            previous_ = frame;
        }
        return finishPrevious(finish);
    }

    // The producer has detached. A submitted last frame is still delivered.
    void close() {
        state_.fetch_or(kClosed, std::memory_order_release);
        state_.notify_one();
    }

    // Setup before publication, cleanup after join only.
    auto& banks() { return banks_; }

private:
    static constexpr int kBankCount = 3, kDeferred = kBankCount + 1, kClosed = 8;

    template<class Resume>
    Frame* wait(const Resume& resume) {
        for (;;) {
            state_.wait(0, std::memory_order_relaxed);
            const int state = state_.fetch_and(kClosed, std::memory_order_acq_rel);
            const int slot = state & ~kClosed;
            if (slot >= 1 && slot <= kBankCount) return &banks_[slot - 1];
            if (state & kClosed) return nullptr;
            if (slot == kDeferred) resume();
        }
    }

    static_assert(std::atomic<int>::is_always_lock_free);
    std::atomic<int> state_{0};
    std::array<Frame, kBankCount> banks_{};
    Frame* previous_ = nullptr;  // Consumer only.
    int next_ = 0;
    int64_t lastNs_ = -1000;
    std::optional<int64_t> pending_;
};

}  // namespace evcam
