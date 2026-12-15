#pragma once

#include <algorithm>
#include <cstdint>

namespace evcam::writer {

// Android's MPEG4Writer advances DTS by at least 100 us and can adjust a
// duration by another <100 us when coalescing entries in the MP4 time table.
// Leave room for both. Always use the original timestamp once it catches up.
inline constexpr int64_t kMuxAdjustmentUs = 100;

class Mp4Clock {
public:
    int64_t next(int64_t ptsUs) {
        lastUs_ = std::max(ptsUs, lastUs_ + kMinStepUs);
        return lastUs_;
    }

private:
    static constexpr int64_t kMinStepUs = 2 * kMuxAdjustmentUs;
    int64_t lastUs_ = -kMinStepUs;
};

}  // namespace evcam::writer
