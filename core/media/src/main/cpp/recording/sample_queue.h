#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace evcam::writer {

// Retains compressed codec outputs in reusable buffers so MediaCodec's small
// hardware output pool can be released immediately during I/O or lane switches.
class SampleQueue {
public:
    static constexpr std::size_t kCapacity = 64;
    static constexpr std::size_t kMaxBytes = 8U << 20;

    enum class Kind : uint8_t { Sample, Format, Eos };

    struct Entry {
        Kind kind = Kind::Sample;
        int64_t ptsUs = 0;
        uint32_t flags = 0;
        std::size_t formatIndex = 0;
        std::vector<uint8_t> payload;
    };

    // Check before dequeueing from MediaCodec so an acquired output buffer can
    // always be copied and released immediately without re-queueing.
    bool writable() const {
        return count_ + 2 <= kCapacity && (sampleCount_ == 0 || bytes_ < kMaxBytes);
    }

    bool canPushSample(std::size_t) const { return count_ + 1 < kCapacity; }

    bool canPushEvent() const { return count_ < kCapacity; }
    bool empty() const { return count_ == 0; }
    std::size_t size() const { return count_; }
    std::size_t bufferedBytes() const { return bytes_; }

    bool pushSample(const uint8_t* data, std::size_t size, int64_t ptsUs, uint32_t flags) {
        if (!canPushSample(size)) return false;
        auto& slot = slots_[tail_];
        slot.kind = Kind::Sample;
        slot.ptsUs = ptsUs;
        slot.flags = flags;
        slot.formatIndex = 0;
        slot.payload.resize(size);
        if (size) std::memcpy(slot.payload.data(), data, size);
        advanceTail();
        bytes_ += size;
        ++sampleCount_;
        return true;
    }

    bool pushFormat(std::size_t formatIndex) {
        if (!canPushEvent()) return false;
        auto& slot = slots_[tail_];
        slot.kind = Kind::Format;
        slot.ptsUs = 0;
        slot.flags = 0;
        slot.formatIndex = formatIndex;
        slot.payload.clear();
        advanceTail();
        return true;
    }

    bool pushEos(int64_t ptsUs, uint32_t flags) {
        if (!canPushEvent()) return false;
        auto& slot = slots_[tail_];
        slot.kind = Kind::Eos;
        slot.ptsUs = ptsUs;
        slot.flags = flags;
        slot.formatIndex = 0;
        slot.payload.clear();
        advanceTail();
        return true;
    }

    const Entry& front() const { return slots_[head_]; }

    void pop() {
        if (!count_) return;
        auto& slot = slots_[head_];
        if (slot.kind == Kind::Sample) {
            bytes_ -= slot.payload.size();
            --sampleCount_;
            // Prevent a single oversized IDR from pinning multi-megabyte buffers forever.
            if (slot.payload.capacity() > (512U << 10)) {
                slot.payload.clear();
                slot.payload.shrink_to_fit();
            }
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
    std::size_t head_ = 0, tail_ = 0, count_ = 0, sampleCount_ = 0, bytes_ = 0;
};

}  // namespace evcam::writer
