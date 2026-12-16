#pragma once

#include <cstddef>
#include <cstdint>
#include <sys/types.h>

namespace evcam::mp4 {

struct Layout {
    off_t payload = 0;
    off_t end = 0;
    off_t readable = 0;
    uint32_t samples = 0;
    uint32_t readableSamples = 0;
    bool startsWithSync = false;
    bool complete = false;
};

bool readAt(int fd, void* destination, size_t size, off_t offset);

// Only the non-fragmented, one-mdat MP4 layout produced by our muxer is eligible.
// An incomplete layout may locate bytes for journal recovery, never direct publish.
Layout inspect(int fd, off_t length, bool (*cancelled)() = nullptr);

// In-process full stbl geometry, monotonic microsecond PTS and boundary NALU check
// so completed .recording segments can publish directly without reading the entire
// multi-hundred-MB mdat payload over Binder via AMediaExtractor.
bool verifyDirectPublish(int fd, off_t length, const Layout& layout, bool (*cancelled)() = nullptr);

}  // namespace evcam::mp4
