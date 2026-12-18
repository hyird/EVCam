#pragma once

#include <chrono>
#include <compare>
#include <cstdint>

namespace evcam {

// Only points in the same domain can be compared or subtracted. Intervals
// have units but no epoch; raw counts belong at Android and storage boundaries.
template<class Domain, class Duration>
class MediaTime {
public:
    constexpr MediaTime() = default;
    explicit constexpr MediaTime(int64_t ticks) : value_(ticks) {}
    explicit constexpr MediaTime(Duration value) : value_(value) {}

    constexpr int64_t count() const { return value_.count(); }
    constexpr auto operator<=>(const MediaTime&) const = default;
    constexpr Duration operator-(MediaTime other) const { return value_ - other.value_; }
    constexpr MediaTime operator+(Duration interval) const { return MediaTime{value_ + interval}; }
    constexpr MediaTime operator-(Duration interval) const { return MediaTime{value_ - interval}; }

private:
    Duration value_{};
};

using MonotonicNs = std::chrono::time_point<std::chrono::steady_clock, std::chrono::nanoseconds>;
using SensorNs = MediaTime<struct SensorDomain, std::chrono::nanoseconds>;
using MappedNs = MediaTime<struct MappedDomain, std::chrono::nanoseconds>;
using MosaicNs = MediaTime<struct MosaicDomain, std::chrono::nanoseconds>;
using RecordingPtsNs = MediaTime<struct RecordingDomain, std::chrono::nanoseconds>;
using RecordingPtsUs = MediaTime<RecordingDomain, std::chrono::microseconds>;
using SegmentPtsUs = MediaTime<struct SegmentDomain, std::chrono::microseconds>;
using WallMs = MediaTime<struct WallDomain, std::chrono::milliseconds>;

// Capture estimates and the selected mosaic share the callback clock's epoch.
constexpr MappedNs mappedAt(MonotonicNs time) { return MappedNs{time.time_since_epoch()}; }
constexpr MosaicNs mosaicAt(MappedNs time) { return MosaicNs{time.count()}; }

constexpr RecordingPtsUs recordingUs(RecordingPtsNs pts) {
    return RecordingPtsUs{std::chrono::duration_cast<std::chrono::microseconds>(pts - RecordingPtsNs{})};
}

}  // namespace evcam
