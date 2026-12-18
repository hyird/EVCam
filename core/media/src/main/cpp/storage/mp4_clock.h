#pragma once

#include "media_time.h"

#include <algorithm>
#include <chrono>

namespace evcam::writer {

// Android's MPEG4Writer advances DTS by at least 100 us and can adjust a
// duration by another <100 us when coalescing entries in the MP4 time table.
// Leave room for both. Always use the original timestamp once it catches up.
inline constexpr std::chrono::microseconds kMuxAdjustmentUs{100};

class Mp4Clock {
public:
    SegmentPtsUs next(SegmentPtsUs ptsUs) {
        lastUs_ = std::max(ptsUs, lastUs_ + kMinStepUs);
        return lastUs_;
    }

private:
    static constexpr auto kMinStepUs = 2 * kMuxAdjustmentUs;
    SegmentPtsUs lastUs_{-kMinStepUs};
};

}  // namespace evcam::writer
