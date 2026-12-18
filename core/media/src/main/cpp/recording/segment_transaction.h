#pragma once

#include "recording_health.h"

#include <cstdint>
#include <string>
#include <vector>

namespace evcam {

struct PlaybackIdentity;

struct SegmentIdentity {
    int64_t sessionId, segmentId, destinationId;
    bool operator==(const SegmentIdentity&) const = default;
};

enum class SegmentPhase {
#define PHASE(name, kotlin, code) name = code,
#include "jni/segment_phase.def"
#undef PHASE
};

// Exactly one terminal report per opening sync. A failure keeps the phase
// where it happened, independently of the first fault of the whole writer.
struct SegmentTransaction {
    SegmentIdentity id;
    SegmentPhase phase = SegmentPhase::Preparing;
    RecordingStage fault = RecordingStage::None;
};

// Borrowed only during delivery, after the final directory barrier.
struct PublishedSegment {
    const std::string& path;
    const std::vector<uint8_t>& thumbnail;
    const PlaybackIdentity* identity;
};

}  // namespace evcam
