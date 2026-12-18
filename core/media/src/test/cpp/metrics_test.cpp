#include "jni/metrics.h"

#include <cassert>

using namespace evcam;

static void controlEdgesAreCoalescedAndDoNotTrackFrameRate() {
    RenderSnapshot snapshot;
    RenderCounters frames;
    OutputMasks windows;
    frames.online = 1;
    assert(snapshot.update(frames, windows));
    for (int i = 0; i < 10000; ++i) {
        ++frames.latched[0];
        assert(!snapshot.update(frames, windows));
    }
    assert(snapshot.latched[0] == 10000);
    windows.bind(OutputMasks::compositeBit);
    assert(snapshot.update(frames, windows));
    windows.presented(OutputMasks::compositeBit);
    assert(snapshot.update(frames, windows));
    windows.lost(OutputMasks::compositeBit, true);
    assert(snapshot.update(frames, windows));
    frames.online = 0;
    assert(snapshot.update(frames, windows));

    auto events = std::make_shared<ControlEvents>();
    const int fd = events->subscribe();
    assert(fd >= 0);
    RecordingFault fault(events);
    MuxActivity mux(fault.events());
    events.reset();
    uint64_t count = 0;
    mux.segmentStarted();
    mux.segmentStarted();
    assert(read(fd, &count, sizeof(count)) == sizeof(count) && count == 2);
    assert(read(fd, &count, sizeof(count)) == -1 && errno == EAGAIN);
    fault.record(RecordingStage::Write, "disk");
    fault.record(RecordingStage::Codec, "late");
    assert(read(fd, &count, sizeof(count)) == sizeof(count) && count == 1);
    assert(fault.stage() == RecordingStage::Write && fault.message() == "disk");
    close(fd);
    // A retired writer cannot signal a newly opened pipeline.
    ControlEvents replacement;
    const int next = replacement.subscribe();
    mux.segmentStarted();
    assert(read(next, &count, sizeof(count)) == -1 && errno == EAGAIN);
    close(next);
}

int main() {
    controlEdgesAreCoalescedAndDoNotTrackFrameRate();
    using namespace metrics;
    assert(compatible(version, size));
    assert(!compatible(1, size));  // Old clients cannot see a terminal render loop.
    assert(!compatible(version + 1, size));
    assert(!compatible(version, size - 1));
    assert(!compatible(version, size + 1));

    Metrics stats;
    stats.recording = true;
    stats.online = 0b1001;
    stats.fpsMilli = 30000;
    stats.ispRejected = 19;
    stats.writer.destinationId = (int64_t{1} << 36) + 1;
    stats.writer.attemptId = stats.writer.destinationId + 1;
    assert(stats.bind(OutputMasks::compositeBit));
    assert(stats.bind(OutputMasks::previewBit(0, false)));
    assert(stats.bind(OutputMasks::previewBit(3, true)));
    stats.presented(OutputMasks::compositeBit);
    stats.presented(OutputMasks::previewBit(3, true));
    stats.fault = RecordingStage::Write;
    stats.writer.stage = RecordingStage::Drain;
    stats.writer.bytes = int64_t{7} << 32;
    stats.latched.front() = 41;
    stats.previews.back() = 27;
    std::array<int64_t, size> fields;
    pack(stats, fields);
    assert(fields[ACTIVE] == 1 && fields[BYTES] == stats.writer.bytes);
    assert(!fields[TERMINAL] && fields[ONLINE_MASK] == 0b1001);
    assert(fields[BOUND_OUTPUTS] == 0x103 && fields[READY_OUTPUTS] == 0x101);
    assert(fields[DESTINATION_ID] == stats.writer.destinationId && fields[ATTEMPT_ID] == stats.writer.attemptId);
    assert(fields[ISP_REJECTED] == 19);
    assert(fields[FAULT] == static_cast<int64_t>(RecordingStage::Write));
    assert(fields[MUX_STAGE] == static_cast<int64_t>(RecordingStage::Drain));
    constexpr size_t first = headerSize, last = size - stride;
    assert(fields[first + LATCHED] == 41 && fields[first + PREVIEWS] == 0);
    assert(fields[last + PREVIEWS] == 27 && fields[last + LATCHED] == 0);

    stats.terminate();
    pack(stats, fields);
    assert(fields[TERMINAL] && !fields[ACTIVE] && !fields[ONLINE_MASK]);
    assert(!fields[BOUND_OUTPUTS] && !fields[READY_OUTPUTS] && !fields[COMPOSITE_FPS_MILLI]);
    assert(fields[first + LATCHED] == 41 && fields[BYTES] == stats.writer.bytes);
    assert(fields[FAULT] == static_cast<int64_t>(RecordingStage::Write));

    pack(Metrics{}, fields);
    assert(!fields[ACTIVE] && !fields[FAULT] && !fields[last + PREVIEWS]);
    // Destination zero is the initial directory, not evidence that its first sample was written.
    assert(fields[DESTINATION_ID] == -1 && fields[ATTEMPT_ID] == 0);
    assert(!fields[TERMINAL] && !fields[ISP_REJECTED]);
    assert(fields[WRITE_LAG_MS] == -1 && fields[REMAINING_MS] == -1);
}
