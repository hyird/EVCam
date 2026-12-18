#ifdef NDEBUG
#undef NDEBUG
#endif

#include "recording/bitrate_control.h"
#include "recording/gop_order.h"
#include "recording/recording_health.h"
#include "recording/segment_timeline.h"
#include "render/frame_handoff.h"

#include <cassert>
#include <chrono>
#include <thread>

namespace {
using namespace std::chrono_literals;
using evcam::RecordingPtsNs;
using evcam::RecordingPtsUs;
using evcam::SegmentPtsUs;
using evcam::WallMs;
using evcam::writer::BitrateControl;
using Change = BitrateControl::Result;
using evcam::writer::GopOrder;
using evcam::writer::SegmentTimeline;
constexpr int group = GopOrder::kFrames;
constexpr uint8_t avcIdr[] = {0, 0, 0, 1, 0x09, 0x10, 0, 0, 1, 0x65, 0x88};
constexpr uint8_t avcP[] = {0, 0, 1, 0x41, 0x80};
constexpr uint8_t hevcIdr[] = {0, 0, 1, 0x40, 1, 0x80, 0, 0, 0, 1, 0x26, 1, 0x80};

void bitrateRetriesAllocationAndCodecRejectionWithoutEarlyAcknowledgement() {
    BitrateControl bitrate(20'000'000);
    std::chrono::steady_clock::time_point time{};
    int preparations = 0, calls = 0;
    const auto poll = [&] {
        return bitrate.poll(2, [&](int target) {
            assert(target == 16'000'000);
            return ++preparations > 1;
        }, [&](int lane) {
            assert(bitrate.applied() == 20'000'000);
            assert(lane == (calls == 2 ? 1 : 0));
            return ++calls > 1;
        }, [&] { return time; }).result;
    };
    bitrate.request(16'000'000);
    assert(poll() == Change::Retry && calls == 0);
    time += 249ms;
    assert(poll() == Change::Idle && preparations == 1);
    time += 1ms;
    assert(poll() == Change::Retry && calls == 1);
    time += 499ms;
    assert(poll() == Change::Idle && preparations == 2);
    time += 1ms;
    assert(poll() == Change::Applied && calls == 3 && bitrate.applied() == 16'000'000);
    time += 10s;
    assert(poll() == Change::Idle && preparations == 3);
}

void newerBitrateSupersedesBackoffAndInFlightRequests() {
    BitrateControl bitrate(20'000'000);
    const auto now = [] { return std::chrono::steady_clock::time_point{}; };
    int requested = 0;
    const auto prepare = [&](int target) { requested = target; return true; };
    bitrate.request(16'000'000);
    assert(bitrate.poll(1, prepare, [](int) { return false; }, now).result == Change::Retry);
    bitrate.request(18'000'000);
    const auto accepted = bitrate.poll(1, prepare, [&](int) {
        bitrate.request(19'000'000);
        return true;
    }, now);
    assert(accepted.result == Change::Applied && requested == 18'000'000 && bitrate.applied() == requested);
    assert(bitrate.poll(1, prepare, [](int) { return true; }, now).result == Change::Applied);
    assert(requested == 19'000'000 && bitrate.applied() == requested);
}

void bitrateFailureIsBoundedAndPartialAcceptanceIsFatal() {
    for (bool superseded : {false, true}) {
        BitrateControl bitrate(20'000'000);
        std::chrono::steady_clock::time_point time{};
        int attempts = 0;
        const auto poll = [&] {
            return bitrate.poll(1, [](int) { return true; }, [&](int) {
                if (++attempts == 4 && superseded) bitrate.request(18'000'000);
                return attempts > 4;
            }, [&] { return time; }).result;
        };
        bitrate.request(16'000'000);
        for (int i = 0; i < 3; ++i) {
            assert(poll() == Change::Retry);
            time += 2s;
        }
        assert(poll() == (superseded ? Change::Idle : Change::Exhausted));
        assert(bitrate.applied() == 20'000'000);
        if (superseded) {
            assert(poll() == Change::Applied && bitrate.applied() == 18'000'000);
        } else {
            time += 10s;
            assert(poll() == Change::Idle && attempts == 4);
        }
    }

    BitrateControl dual(20'000'000);
    dual.request(16'000'000);
    const auto partial = dual.poll(2, [](int) { return true; }, [](int lane) { return lane == 0; },
                                   [] { return std::chrono::steady_clock::time_point{}; });
    assert(partial.result == Change::Partial && dual.applied() == 20'000'000);
}

void periodicRotationWaitsForAnActualGopAfterTheLastIdr() {
    using Action = SegmentTimeline::Action;
    const auto period = GopOrder::periodicFrames("OMX.hantro.video.encoder.hevc");
    // 提示 30 fps，实际 10 fps。边界前最后一帧是 IDR，超时 2.5 秒时仅收到 26 帧。
    SegmentTimeline timeline(WallMs{}, 60s, 30, period);
    assert(timeline.next(RecordingPtsUs{}, true).action == Action::Start);
    constexpr RecordingPtsUs lastIdr{59'900ms};
    assert(timeline.next(lastIdr, true).action == Action::Append);
    for (int i = 1; i < group; ++i) {
        const auto sample = timeline.next(lastIdr + i * 100ms, false);
        assert(sample.action == Action::Append && !sample.requestSync && !sample.syncOverdue);
    }
    auto missing = timeline;
    assert(timeline.next(RecordingPtsUs{62'900ms}, true).action == Action::Start);
    assert(missing.next(RecordingPtsUs{62'900ms}, false).syncOverdue);

    // 周期跨越边界时，边界前已出的四帧也算在内，不能一律再等 30 帧。
    SegmentTimeline starved(WallMs{}, 60s, 10, GopOrder::periodicFrames("OMX.hantro.video.encoder.avc"));
    constexpr RecordingPtsUs earlyIdr{59'500ms};
    assert(starved.next(earlyIdr, true).action == Action::Start);
    for (int i = 1; i < group; ++i)
        assert(!starved.next(earlyIdr + i * 100ms, false).syncOverdue);
    assert(starved.next(RecordingPtsUs{62'500ms}, false).syncOverdue);

    SegmentTimeline ordinary(WallMs{}, 60s, 10, GopOrder::periodicFrames("other.hevc"));
    assert(ordinary.next(lastIdr, true).action == Action::Start);
    for (int i = 1; i <= 25; ++i)
        assert(!ordinary.next(lastIdr + i * 100ms, false).syncOverdue);
    assert(ordinary.next(RecordingPtsUs{62'500ms}, false).syncOverdue);
}

void waitingForIdrSurvivesEmptyPollsButNotStorageOrDrain() {
    using Stage = evcam::RecordingStage;
    evcam::MuxActivity activity;
    SegmentTimeline timeline(WallMs{}, 60s, 10);
    assert(activity.reported() == Stage::Codec);
    for (int i = 0; i <= 50; ++i) {
        const auto sample = timeline.next(RecordingPtsUs{i * 100ms}, evcam::writer::startsWithIdr(avcP, false));
        activity.waitForIdr(sample.action == SegmentTimeline::Action::Skip);
        activity.enter(Stage::Codec);
        assert(activity.reported() == Stage::Keyframe && activity.operation() == Stage::Codec);
    }
    for (Stage operation : {Stage::Index, Stage::Sync, Stage::Write, Stage::Drain}) {
        activity.enter(operation);
        assert(activity.reported() == operation && activity.operation() == operation);
        activity.enter(Stage::Codec);
        assert(activity.reported() == Stage::Keyframe);
    }
    const auto first = timeline.next(RecordingPtsUs{5100ms}, evcam::writer::startsWithIdr(avcIdr, false));
    assert(first.action == SegmentTimeline::Action::Start);
    activity.waitForIdr(first.action == SegmentTimeline::Action::Skip);
    activity.enter(Stage::Write);
    activity.enter(Stage::Codec);
    assert(activity.reported() == Stage::Codec);
}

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
    SegmentTimeline timeline(WallMs{}, group * 20ms, 50);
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
        const auto sample = timeline.next(RecordingPtsUs{20ms * i}, sync);
        assert((sample.action == SegmentTimeline::Action::Start) == sync);
        assert(sample.presentationUs == SegmentPtsUs{20ms * (i % group)});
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
        assert(backlog.admit(RecordingPtsNs{15ms * i}, i, 0, group));
    assert(!backlog.admit(RecordingPtsNs{15ms * (group + 3)}, group + 3, 0, group));
    assert(backlog.admit(RecordingPtsNs{15ms * (group + 4)}, group + 3, 1, group));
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
    SegmentTimeline timeline(WallMs{}, 600s, 30);
    for (int i = 0; i < count; ++i) {
        while (order.empty()) std::this_thread::yield();
        assert(order.outputLane() == (i / group) % 2);
        const bool sync = i % group == 0;
        assert(!order.matches(pts(i + 1), sync, hevcIdr, true));
        assert(order.matches(pts(i), sync, hevcIdr, true));
        assert(timeline.next(RecordingPtsUs{pts(i)}, sync).presentationUs == SegmentPtsUs{pts(i)});
        order.complete();
    }
    encoder.join();
    assert(order.empty());
}
}  // namespace

int main() {
    bitrateRetriesAllocationAndCodecRejectionWithoutEarlyAcknowledgement();
    newerBitrateSupersedesBackoffAndInFlightRequests();
    bitrateFailureIsBoundedAndPartialAcceptanceIsFatal();
    periodicRotationWaitsForAnActualGopAfterTheLastIdr();
    waitingForIdrSurvivesEmptyPollsButNotStorageOrDrain();
    periodicIdrsAlignWithEveryLaneReuse();
    onlyIndependentSyncSamplesCanOpenAGroup();
    congestedLanesCannotOverwriteUnfinishedGroups();
    renderHintDoesNotReserveAnInputOrOverrideALateBoundary();
    backlogAllowsBothCodecsToWorkBeforeAnyOutput();
    concurrentReuseKeepsIrregularCaptureTimes();
}
