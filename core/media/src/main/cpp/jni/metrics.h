#pragma once

#include "render/metrics.h"

#include <array>
#include <cstddef>
#include <cstdint>

namespace evcam::metrics {

// metrics.def also generates Kotlin's MetricLayout. No C++ struct layout or
// padding crosses JNI. The two counts are independent of the camera count.
#define VERSION(value) inline constexpr int version = value; enum Field : size_t {
#define FIELD(name, member) name,
#define CAMERA(name, member)
#include "metrics.def"
    headerSize
};
#undef CAMERA
#undef FIELD
#undef VERSION

enum SlotField : size_t {
#define VERSION(value)
#define FIELD(name, member)
#define CAMERA(name, member) name,
#include "metrics.def"
    stride
};
#undef CAMERA
#undef FIELD

inline constexpr size_t size = headerSize + stride * kCameraCount;

constexpr bool compatible(int requestedVersion, size_t length) {
    return requestedVersion == version && length == size;
}

template<class Word>
void pack(const Metrics& stats, std::array<Word, size>& fields) {
    static_assert(sizeof(Word) == sizeof(int64_t));
#define FIELD(name, member) fields[name] = static_cast<Word>(stats.member);
#define CAMERA(name, member) \
    for (size_t i = 0; i < kCameraCount; ++i) fields[headerSize + i * stride + name] = stats.member[i];
#include "metrics.def"
#undef CAMERA
#undef FIELD
#undef VERSION
}

}  // namespace evcam::metrics
