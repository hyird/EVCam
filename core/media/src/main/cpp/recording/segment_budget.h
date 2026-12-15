#pragma once

#include <algorithm>
#include <cstdint>

namespace evcam::writer {

// Ignore sub-second bursts: a lone opening I-frame is not a useful rate sample.
inline int64_t observedRate(int64_t bytes, int64_t elapsedUs) {
    if (elapsedUs < 1000000) return 0;
    using Wide = unsigned __int128;
    return static_cast<int64_t>((Wide(bytes) * 1000000 + elapsedUs - 1) / elapsedUs);
}

// Include the current tail only when reserving ahead on the same volume.
inline int64_t spaceTarget(int bitrate, int64_t durationMs, int64_t reservedBytes,
                           int64_t observedBytesPerSecond, int64_t remainingMs = 0) {
    using Wide = unsigned __int128;
    const Wide duration = Wide(durationMs) + remainingMs;
    const Wide bytes = std::max((duration * bitrate + 7999) / 8000,
                                (Wide(observedBytesPerSecond) * duration + 999) / 1000);
    // VBR bursts, a delayed sync frame, container metadata and recovery index.
    const Wide target = reservedBytes + bytes + (bytes + 7) / 8 + (1 << 20);
    return target > INT64_MAX ? INT64_MAX : static_cast<int64_t>(target);
}

}  // namespace evcam::writer
