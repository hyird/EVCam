#pragma once

#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <span>
#include <string_view>

namespace evcam::writer {

// Android surface encoders normally emit Annex B. A sync flag alone can also
// describe an open GOP. Check the first coded slice, skipping AUD/SEI/headers.
inline bool startsWithIdr(std::span<const uint8_t> bytes, bool hevc) {
    for (std::size_t i = 2; i + 2 < bytes.size(); ++i) {
        if (bytes[i] != 1 || bytes[i - 1] || bytes[i - 2]) continue;
        const auto header = bytes[i + 1];
        if (header & 0x80) return false;
        if (hevc) {
            if (i + 3 >= bytes.size() || (bytes[i + 2] & 7) == 0) return false;
            const int type = (header >> 1) & 63;
            if (type <= 31) return type == 19 || type == 20;
        } else {
            const int type = header & 31;
            if (type >= 1 && type <= 5) return type == 5 && (header & 0x60);
        }
    }
    return false;
}

// EVCamEncode assigns consecutive captures to alternating hardware instances.
// EVCamDrain forwards the expected instance only. The other codec may work ahead,
// but its compressed samples stay in its own bounded output queue.
class GopOrder {
public:
    static constexpr int kFrames = 30;

    // Hantro 运行时请求同步帧可能只返回 TRAIL_R，单路切段也必须等待硬件周期 IDR。
    static int periodicFrames(std::string_view codecName) {
        return codecName.starts_with("OMX.hantro.") ? kFrames : 0;
    }

    // MediaCodec converts seconds to frames using the configured rate hint.
    // Hantro HEVC counts the intervening frames, excluding the IDR itself.
    // Hantro AVC uses the full period. Check the actual output on every reuse.
    static float intervalSeconds(std::string_view codecName, int rateHint) {
        const int frames = codecName == "OMX.hantro.video.encoder.hevc" ? kFrames - 1 : kFrames;
        const float seconds = static_cast<float>(frames) / rateHint;
        // MediaCodec truncates the frame count. Round an undershooting quotient
        // up by one float step so e.g. (29 / 27) * 27 cannot become 28.
        if (static_cast<double>(seconds) * rateHint < frames)
            return std::nextafter(seconds, std::numeric_limits<float>::infinity());
        return seconds;
    }

    // A read-only hint for Render before capturing. Only Encode reserves an
    // entry, so a concurrent final submission must still recheck the boundary.
    bool canSubmit() const { return available(submitted_.load(std::memory_order_acquire)); }

    int submit(int64_t ptsUs) {
        const auto next = submitted_.load(std::memory_order_relaxed);
        if (!available(next)) return -1;
        timestamps_[next % timestamps_.size()] = ptsUs;
        submitted_.store(next + 1, std::memory_order_release);
        return lane(next);
    }

    // Consumer only. A missing or reordered output cannot be safely assigned
    // to a different GOP, even when the driver reports a matching key flag.
    int outputLane() const { return lane(completed_.load(std::memory_order_relaxed)); }
    bool usedSecondLane() const { return submitted_.load(std::memory_order_acquire) > kFrames; }
    bool empty() const { return completed_.load(std::memory_order_relaxed) == submitted_.load(std::memory_order_acquire); }

    bool matches(int64_t ptsUs, bool sync, std::span<const uint8_t> data, bool hevc) const {
        const auto next = completed_.load(std::memory_order_relaxed);
        if (next == submitted_.load(std::memory_order_acquire) ||
            timestamps_[next % timestamps_.size()] != ptsUs) return false;
        // A sync sample can also open a new MP4 segment inside a group.
        return sync ? startsWithIdr(data, hevc) : next % kFrames != 0;
    }

    void complete() { completed_.fetch_add(1, std::memory_order_release); }

private:
    bool available(uint64_t next) const {
        return next % kFrames != 0 || next <= completed_.load(std::memory_order_acquire) + kFrames;
    }

    static int lane(uint64_t index) { return (index / kFrames) % 2; }
    std::array<int64_t, 2 * kFrames> timestamps_{};
    std::atomic<uint64_t> submitted_{0}, completed_{0};
};

}  // namespace evcam::writer
