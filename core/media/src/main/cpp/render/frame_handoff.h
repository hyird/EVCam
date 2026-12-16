#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <optional>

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

// Bounds fallback CPU fence retention to at most one in-flight draw so TBDR
// rasterization overlaps eglSwapBuffers without serializing every frame.
template<class Capture, class Fence>
class DeferredRead {
public:
    bool active() const noexcept { return pending_.has_value(); }

    template<class Wait>
    bool drain(Wait&& wait) {
        if (!pending_) return true;
        if (!wait(pending_->capture, pending_->fence)) return false;
        pending_.reset();
        return true;
    }

    void stage(Capture&& capture, Fence&& fence) {
        pending_.emplace(Entry{std::move(capture), std::move(fence)});
    }

    void reset() noexcept { pending_.reset(); }

private:
    struct Entry {
        Capture capture;
        Fence fence;
    };
    std::optional<Entry> pending_;
};

// Only the active draw borrows camera images. While Encode is busy (including
// swap), Render keeps just the newest capture time, not a queued set of AImages.
template<class Image>
class FrameHandoff {
public:
    struct Frame {
        int64_t ptsNs = 0;
        Image image{};
    };
    struct Selection {
        Frame* write = nullptr;
        bool dropped = false;
    };

    // Producer only. If completion races the wake request, either Encode
    // observes kDeferred or our CAS observes the free slot. No lost wakeups.
    Selection select(std::optional<int64_t> inputNs) {
        const bool replaced = inputNs && pending_;
        if (inputNs) pending_ = inputNs;
        if (!pending_) return {};
        auto state = state_.load(std::memory_order_acquire);
        if (state == kBusy && state_.compare_exchange_strong(state, kBusy | kDeferred))
            return {nullptr, replaced};
        if (state != 0) return {nullptr, replaced};
        frame_.ptsNs = std::max(lastNs_ + 1000, *pending_);
        pending_.reset();
        return {&frame_, replaced};
    }

    void submit() {
        lastNs_ = frame_.ptsNs;
        state_.store(kBusy, std::memory_order_release);
        state_.notify_one();
    }

    // On failure leave the frame inaccessible until the encoder's GPU drain.
    template<class Resume, class Present, class Idle>
    bool consume(const Resume& resume, Present present, Idle idle) {
        for (;;) {
            if (!(state_.load(std::memory_order_acquire) & (kBusy | kClosed))) {
                if (!idle()) return false;
                state_.wait(0, std::memory_order_acquire);
            }
            if (!(state_.load(std::memory_order_acquire) & kBusy)) return idle();
            if (!present(frame_)) return false;
            const int state = state_.fetch_and(kClosed, std::memory_order_acq_rel);
            if (state & kClosed) return idle();
            if (state & kDeferred) resume();
        }
    }

    template<class Resume, class Present>
    bool consume(const Resume& resume, Present present) {
        return consume(resume, std::move(present), [] { return true; });
    }

    // Only after producer detach. Finish a submitted draw, never a deferred timestamp.
    void close() {
        state_.fetch_or(kClosed, std::memory_order_release);
        state_.notify_one();
    }

private:
    static constexpr int kBusy = 1, kDeferred = 2, kClosed = 4;
    static_assert(std::atomic<int>::is_always_lock_free);
    std::atomic<int> state_{0};
    Frame frame_;
    int64_t lastNs_ = -1000;
    std::optional<int64_t> pending_;
};

}  // namespace evcam
