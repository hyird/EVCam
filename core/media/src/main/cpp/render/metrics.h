#pragma once

#include "recording/recording_health.h"
#include "renderer.h"

#include <array>
#include <cstdint>

namespace evcam {

struct RenderCounters {
    std::array<int64_t, kCameraCount> latched{}, previews{};
    unsigned online = 0;
    int64_t composite = 0, fpsMilli = 0, requested = 0, dropped = 0, captureUs = 0;
    bool recording = false;
};

struct RenderSnapshot : RenderCounters, OutputMasks {
    bool terminal = false;

    bool update(const RenderCounters& counters, OutputMasks outputs) {
        const bool changed = online != counters.online || readyOutputs != outputs.readyOutputs ||
                             boundOutputs != outputs.boundOutputs;
        *this = {counters, outputs};
        return changed;
    }

    void terminate() {
        terminal = true;
        recording = false;
        online = boundOutputs = readyOutputs = 0;
        fpsMilli = 0;
    }
};

struct Metrics : RenderSnapshot {
    int64_t rendered = 0, gopRejected = 0, lateRejected = 0, backlogRejected = 0, ispRejected = 0, gopWaitUs = 0;
    int64_t writeLagMs = -1;
    RecordingStage fault = RecordingStage::None;
    WriterProgress writer;
};

}  // namespace evcam
