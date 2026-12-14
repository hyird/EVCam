#pragma once

#include <algorithm>
#include <cstdint>

namespace evcam::writer {

// Project one full segment, even when the first wall-clock bucket is short.
// Ignore sub-second bursts: a lone opening I-frame is not a useful rate sample.
inline int64_t spaceTarget(int bitrate, int64_t durationMs, int64_t reservedBytes,
                           int64_t previousBytes, int64_t elapsedUs) {
    using Wide = unsigned __int128;
    const Wide duration = durationMs;
    Wide bytes = (duration * bitrate + 7999) / 8000;
    if (elapsedUs >= 1000000) {
        const Wide observed = (Wide(previousBytes) * 1000000 + elapsedUs - 1) / elapsedUs;
        bytes = std::max(bytes, (observed * duration + 999) / 1000);
    }
    // VBR bursts, a delayed sync frame, container metadata and recovery index.
    const Wide target = reservedBytes + bytes + (bytes + 7) / 8 + (1 << 20);
    return target > INT64_MAX ? INT64_MAX : static_cast<int64_t>(target);
}

}  // namespace evcam::writer
