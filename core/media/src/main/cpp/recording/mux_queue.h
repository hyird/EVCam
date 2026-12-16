#pragma once

#include "diagnostics/timing.h"
#include "sample_queue.h"
#include "storage/recovery_index.h"

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>

namespace evcam::writer {

// One ordered stream, even with alternating encoders. The front remains charged
// until the write returns. The producer never waits while holding a codec buffer.
template<class FormatOwner>
class MuxQueue {
public:
    using Lane = SampleQueue<FormatOwner>;
    static constexpr size_t kSlots = 96;
    static constexpr size_t kBytes = 8U << 20;
    struct Event {
        typename Lane::Entry entry;
        RecoveryDigest digest{};
        int lane = 0, bitrate = 0;
        int64_t queuedNs = 0;
    };
    struct Load { size_t depth, bytes; };

    // After dequeue/release, overlap this access unit's hash with the previous
    // write. The format owner and payload cross together, never a borrowed span.
    bool send(Lane& source, int lane, int bitrate) {
        const auto& entry = source.front();
        const auto size = entry.payload.size();
        const auto digest = entry.kind == Lane::Kind::Sample
            ? recoveryDigest(entry.payload.data(), size) : RecoveryDigest{};
        std::unique_lock lock(mutex_);
        // A single large but valid IDR must be able to make progress alone.
        space_.wait(lock, [&] {
            return closed_ || !depth_ || (depth_ < kSlots && bytes_ + size <= kBytes);
        });
        if (closed_) return false;
        auto& event = slots_[(head_ + depth_) % kSlots];
        event.lane = lane;
        event.bitrate = bitrate;
        event.digest = digest;
        source.transferFront(event.entry);
        event.queuedNs = monotonicNs();
        ++depth_;
        bytes_ += size;
        if (depth_ >= kSlots * 3 / 4 || bytes_ >= kBytes * 3 / 4)
            pressured_.store(true, std::memory_order_relaxed);
        lock.unlock();
        ready_.notify_one();
        return true;
    }

    // Mux only. An idle wake lets the owner observe asynchronous publication
    // failures even if the camera stops delivering frames.
    Event* front(Load& load, bool& finished) {
        std::unique_lock lock(mutex_);
        ready_.wait_for(lock, std::chrono::milliseconds(100), [&] { return depth_ || closed_; });
        load = {depth_, bytes_};
        finished = !depth_ && closed_;
        return depth_ ? &slots_[head_] : nullptr;
    }

    bool pop() {
        auto& entry = slots_[head_].entry;
        const auto size = entry.payload.size();
        // Return ordinary payload allocations to the codec lane on the next
        // circuit. Do not let exceptional IDRs permanently inflate the ring.
        if (entry.payload.capacity() > (256U << 10)) std::vector<uint8_t>().swap(entry.payload);
        else entry.payload.clear();
        std::unique_lock lock(mutex_);
        head_ = (head_ + 1) % kSlots;
        --depth_;
        bytes_ -= size;
        const bool idle = depth_ == 0;
        if (depth_ <= kSlots / 4 && bytes_ <= kBytes / 4)
            pressured_.store(false, std::memory_order_relaxed);
        lock.unlock();
        space_.notify_one();
        return idle;
    }

    bool pressured() const { return pressured_.load(std::memory_order_relaxed); }

    // Normal EOS drains every accepted event. On consumer failure this also
    // unblocks a full producer; unconsumed owners die only after both joins.
    void close() {
        {
            std::scoped_lock lock(mutex_);
            closed_ = true;
        }
        ready_.notify_one();
        space_.notify_one();
    }

private:
    std::array<Event, kSlots> slots_{};
    std::mutex mutex_;
    std::condition_variable ready_, space_;
    size_t head_ = 0, depth_ = 0, bytes_ = 0;
    bool closed_ = false;
    std::atomic<bool> pressured_{false};
};

}  // namespace evcam::writer
