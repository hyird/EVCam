#include "recording/gop_order.h"
#include "recording/segment_timeline.h"
#include "render/frame_handoff.h"

#include <cassert>
#include <thread>

namespace {
using evcam::writer::GopOrder;
using evcam::writer::SegmentTimeline;
constexpr int group = GopOrder::kFrames;
constexpr uint8_t avcIdr[] = {0, 0, 0, 1, 0x09, 0x10, 0, 0, 1, 0x65, 0x88};
constexpr uint8_t avcP[] = {0, 0, 1, 0x41, 0x80};
constexpr uint8_t hevcIdr[] = {0, 0, 1, 0x40, 1, 0x80, 0, 0, 0, 1, 0x26, 1, 0x80};

void periodicIdrsAlignWithEveryLaneReuse() {
    // Measured rates include 27 (HEVC) and 29 (AVC), where truncation
    // can shorten the hardware period by one frame.
    for (int rate = 1; rate <= 240; ++rate) {
        const auto hevc = GopOrder::intervalSeconds("OMX.hantro.video.encoder.hevc", rate);
        const auto avc = GopOrder::intervalSeconds("OMX.hantro.video.encoder.avc", rate);
        assert(static_cast<int>(hevc * rate) + 1 == group);
        assert(static_cast<int>(avc * rate) == group);
        assert(static_cast<int>(static_cast<double>(hevc) * rate) + 1 == group);
        assert(static_cast<int>(static_cast<double>(avc) * rate) == group);
        assert(GopOrder::intervalSeconds("other.hevc", rate) == avc);
    }
    // A successful sync request on Hantro can produce TRAIL_R with the key
    // flag set. Reject it even after two valid groups, before writing the MP4.
    constexpr uint8_t hevcNonIdr[] = {0, 0, 0, 1, 0x02, 0x01, 0xd8};
    GopOrder order;
    for (int i = 0; i < 4 * group + 1; ++i) {
        const auto pts = 33'333LL * i;
        assert(order.submit(pts) == (i / group) % 2);
        if (i % group == 0) {
            assert(!order.matches(pts, true, hevcNonIdr, true));
            assert(order.matches(pts, true, hevcIdr, true));
        } else {
            assert(order.matches(pts, false, hevcNonIdr, true));
        }
        order.complete();
    }
}

void onlyIndependentSyncSamplesCanOpenAGroup() {
    constexpr uint8_t hevcIdrNoLeading[] = {0, 0, 1, 0x28, 1, 0x80};
    constexpr uint8_t hevcCra[] = {0, 0, 1, 0x2a, 1, 0x80};
    constexpr uint8_t truncated[] = {0, 0, 1, 0x26, 1};
    constexpr uint8_t predictedFirst[] = {0, 0, 1, 0x41, 0x80, 0, 0, 1, 0x65, 0x88};
    GopOrder order;
    assert(!order.matches(0, true, avcIdr, false));
    assert(order.submit(0) == 0);
    assert(!order.matches(0, false, avcIdr, false));
    assert(!order.matches(0, true, avcP, false));
    assert(!order.matches(0, true, predictedFirst, false));
    assert(!order.matches(0, true, hevcCra, true));
    assert(!order.matches(0, true, truncated, true));
    assert(order.matches(0, true, avcIdr, false));
    assert(order.matches(0, true, hevcIdr, true));
    assert(order.matches(0, true, hevcIdrNoLeading, true));
    order.complete();
    assert(order.submit(5'000) == 0);
    assert(!order.matches(5'000, true, avcP, false));
    assert(order.matches(5'000, false, avcP, false));
    order.complete();
    assert(order.empty() && !order.usedSecondLane());
}

void congestedLanesCannotOverwriteUnfinishedGroups() {
    GopOrder order;
    for (int i = 0; i < group; ++i) assert(order.submit(20'000 * i) == 0);
    assert(!order.usedSecondLane());
    for (int i = group; i < 2 * group; ++i) assert(order.submit(20'000 * i) == 1);
    assert(order.usedSecondLane());
    assert(!order.matches(20'000 * group, true, avcIdr, false));
    constexpr int64_t blocked = 2 * group * 20'000;
    constexpr int64_t resumed = blocked + 400'000;
    SegmentTimeline timeline(0, group * 20, 50);
    for (int i = 0; i < 2 * group; ++i) {
        if (i < group) {
            assert(!order.canSubmit());
            assert(order.submit(blocked) < 0);
        }
        if (i == group) {
            assert(order.canSubmit());
            assert(order.submit(resumed) == 0);
        }
        assert(order.outputLane() == i / group);
        const bool sync = i % group == 0;
        if (sync) assert(!order.matches(20'000 * i, false, avcP, false));
        assert(order.matches(20'000 * i, sync, avcIdr, false));
        const auto sample = timeline.next(20'000 * i, sync);
        assert((sample.action == SegmentTimeline::Action::Start) == sync);
        assert(sample.presentationUs == 20'000 * (i % group));
        order.complete();
    }
    assert(!order.empty() && order.outputLane() == 0);
    assert(!order.matches(blocked, true, avcIdr, false));
    assert(!order.matches(resumed, false, avcP, false));
    assert(order.matches(resumed, true, avcIdr, false));
    order.complete();
    assert(order.empty());
}

void renderHintDoesNotReserveAnInputOrOverrideALateBoundary() {
    GopOrder order;
    for (int i = 0; i < 2 * group - 1; ++i) {
        assert(order.canSubmit());
        assert(order.submit(i) == i / group);
    }
    // Render sees capacity just before Encode consumes the last position.
    assert(order.canSubmit());
    assert(order.submit(2 * group - 1) == 1);
    assert(order.submit(2 * group) == -1);
    assert(!order.canSubmit());
    assert(order.matches(0, true, avcIdr, false));
}

void backlogAllowsBothCodecsToWorkBeforeAnyOutput() {
    evcam::CodecBacklog backlog;
    for (int i = 0; i < group + 3; ++i)
        assert(backlog.admit(15'000'000 * i, i, 0, group));
    assert(!backlog.admit(15'000'000LL * (group + 3), group + 3, 0, group));
    assert(backlog.admit(15'000'000LL * (group + 4), group + 3, 1, group));
}

void concurrentReuseKeepsIrregularCaptureTimes() {
    GopOrder order;
    constexpr int count = 4'003;
    const auto pts = [](int i) { return 23'000LL * i + 71'000LL * (i / 11); };
    std::thread encoder([&] {
        for (int i = 0; i < count; ++i) {
            int lane;
            while ((lane = order.submit(pts(i))) < 0) std::this_thread::yield();
            assert(lane == (i / group) % 2);
        }
    });
    SegmentTimeline timeline(0, 600'000, 30);
    for (int i = 0; i < count; ++i) {
        while (order.empty()) std::this_thread::yield();
        assert(order.outputLane() == (i / group) % 2);
        const bool sync = i % group == 0;
        assert(!order.matches(pts(i + 1), sync, hevcIdr, true));
        assert(order.matches(pts(i), sync, hevcIdr, true));
        assert(timeline.next(pts(i), sync).presentationUs == pts(i));
        order.complete();
    }
    encoder.join();
    assert(order.empty());
}
}  // namespace

int main() {
    periodicIdrsAlignWithEveryLaneReuse();
    onlyIndependentSyncSamplesCanOpenAGroup();
    congestedLanesCannotOverwriteUnfinishedGroups();
    renderHintDoesNotReserveAnInputOrOverrideALateBoundary();
    backlogAllowsBothCodecsToWorkBeforeAnyOutput();
    concurrentReuseKeepsIrregularCaptureTimes();
}
