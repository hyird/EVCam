#pragma once

#include "diagnostics/log.h"

#include <media/NdkMediaFormat.h>

#include <array>
#include <cstdint>
#include <memory>
#include <span>

namespace evcam::writer {

inline constexpr char kAvc[] = "video/avc";
inline constexpr char kHevc[] = "video/hevc";
// MediaCodec.BUFFER_FLAG_KEY_FRAME, named in the NDK only from API 34.
inline constexpr uint32_t kSyncSample = 1;

template <auto Release>
struct Releaser {
    template <class T>
    void operator()(T* value) const { Release(value); }
};

using Format = std::unique_ptr<AMediaFormat, Releaser<AMediaFormat_delete>>;

// The parameter sets borrow the current output format; replacing the owner
// replaces both spans, never copying codec buffers into a second container.
struct TrackFormat {
    bool hevc;
    int width, height;
    Format output;
    std::array<std::span<const uint8_t>, 2> csd;
};

inline bool checkMedia(media_status_t status, const char* operation) {
    if (status == AMEDIA_OK) return true;
    setError("%s failed: %d", operation, status);
    return false;
}

}  // namespace evcam::writer
