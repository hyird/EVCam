#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <utility>
#include <vector>

namespace evcam::writer {

// Retains compressed codec outputs in reusable buffers so MediaCodec's small
// hardware output pool can be released immediately during I/O or lane switches.
template <class FormatOwner>
class SampleQueue {
public:
    static constexpr std::size_t kCapacity = 64;
    static constexpr std::size_t kMaxBytes = 8U << 20;

    enum class Kind : uint8_t { Sample, Format, Eos };

    struct Entry {
        Kind kind = Kind::Sample;
        int64_t ptsUs = 0;
        uint32_t flags = 0;
        FormatOwner format{};
        std::vector<uint8_t> payload;
    };

    // Check before dequeueing from MediaCodec so an acquired output buffer can
    // always be copied and released immediately without re-queueing.
    bool writable() const { return count_ + 2 <= kCapacity && bytes_ < kMaxBytes; }
    bool empty() const { return count_ == 0; }
    std::size_t size() const { return count_; }
    std::size_t bufferedBytes() const { return bytes_; }

    bool pushSample(const uint8_t* data, std::size_t size, int64_t ptsUs, uint32_t flags) {
        if (!writable()) return false;
        auto& slot = slots_[tail_];
        slot.kind = Kind::Sample;
        slot.ptsUs = ptsUs;
        slot.flags = flags;
        slot.payload.resize(size);
        if (size) std::memcpy(slot.payload.data(), data, size);
        advanceTail();
        bytes_ += size;
        return true;
    }

    // On failure the caller still owns the format. No event outlives its slot.
    bool pushFormat(FormatOwner&& format) {
        if (count_ == kCapacity) return false;
        auto& slot = slots_[tail_];
        slot.kind = Kind::Format;
        slot.ptsUs = 0;
        slot.flags = 0;
        slot.format = std::move(format);
        slot.payload.clear();
        advanceTail();
        return true;
    }

    bool pushEos(int64_t ptsUs, uint32_t flags) {
        if (count_ == kCapacity) return false;
        auto& slot = slots_[tail_];
        slot.kind = Kind::Eos;
        slot.ptsUs = ptsUs;
        slot.flags = flags;
        slot.payload.clear();
        advanceTail();
        return true;
    }

    Entry& front() { return slots_[head_]; }
    const Entry& front() const { return slots_[head_]; }

    // Drain only. The destination owns a recycled, empty payload. Account
    // for the original size before exchanging its allocation with that slot.
    void transferFront(Entry& destination) {
        auto& slot = front();
        if (slot.kind == Kind::Sample) bytes_ -= slot.payload.size();
        destination.kind = slot.kind;
        destination.ptsUs = slot.ptsUs;
        destination.flags = slot.flags;
        destination.format = std::move(slot.format);
        destination.payload.swap(slot.payload);
        head_ = (head_ + 1) % kCapacity;
        --count_;
    }

    void pop() {
        if (!count_) return;
        auto& slot = slots_[head_];
        if (slot.kind == Kind::Sample) {
            bytes_ -= slot.payload.size();
            // Prevent a single oversized IDR from pinning multi-megabyte buffers forever.
            if (slot.payload.capacity() > (512U << 10)) std::vector<uint8_t>().swap(slot.payload);
        } else if (slot.kind == Kind::Format) {
            slot.format = FormatOwner{};
        }
        head_ = (head_ + 1) % kCapacity;
        --count_;
    }

    void clear() {
        while (!empty()) pop();
    }

private:
    void advanceTail() {
        tail_ = (tail_ + 1) % kCapacity;
        ++count_;
    }

    std::array<Entry, kCapacity> slots_{};
    std::size_t head_ = 0, tail_ = 0, count_ = 0, bytes_ = 0;
};

}  // namespace evcam::writer
