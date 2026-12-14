#include "recording/segment_timeline.h"
#include "render/frame_clock.h"
#include "render/frame_handoff.h"

#include <cassert>
#include <latch>
#include <thread>

namespace {
using evcam::FrameClock;
using evcam::FrameHandoff;
using evcam::MosaicClock;

void onlyFreshFramesKeepTheirOwnSlotOnline() {
    using namespace std::chrono_literals;
    evcam::InputHealth left, right;
    const evcam::InputHealth::Time start{};
    assert(!left.online() && !left.expire(start));
    left.received(start);
    right.received(start + 1s);
    assert(!left.expire(start + 2999ms));
    assert(left.expire(start + 3s) && !right.expire(start + 3s));
    assert(!left.online() && right.online() && !left.expire(start + 4s));
    left.received(start + 4s);
    assert(left.online() && right.expire(start + 4s));
}

void followsFastestCameraInsteadOfCountingEveryCallback() {
    MosaicClock clock;
    int previews = 0;
    for (int tick = 0; tick < 120; ++tick) {
        // Two 60 fps streams, one 30 fps stream and one 120 fps stream, arriving separately.
        const auto timeNs = tick * 8'333'333LL;
        previews += clock.advance(8, timeNs);
        if (tick % 2 == 0) {
            previews += clock.advance(1, timeNs + 500'000);
            previews += clock.advance(2, timeNs + 1'000'000);
        }
        if (tick % 4 == 0) previews += clock.advance(4, timeNs + 1'500'000);
        assert(!clock.advance(0, 0));
    }
    assert(previews == 120);
    // The original leader disappears. Combined signals still advance the mosaic.
    assert(clock.advance(7, 1'000'000'000));
    assert(clock.advance(7, 1'016'666'667));
    // A faster camera must not be capped by the previous period.
    assert(clock.advance(4, 1'020'000'000));
}

void preservesCaptureTimeThroughJitterAndGaps() {
    FrameClock camera;
    FrameHandoff<int> frames;
    evcam::writer::SegmentTimeline timeline(10'000, 60'000, 60);
    constexpr int64_t arrival = 8'000'000'000;
    constexpr int64_t sensor = 42'000'000'000;
    for (const int64_t delta : {0, 16'667'000, 25'000'000, 101'003'000, 700'000'000}) {
        const auto stamp = camera.latch(sensor + delta, arrival + delta + delta / 10);
        assert(stamp && *stamp == arrival + delta);
        assert(!camera.latch(sensor + delta, arrival + delta + 100'000'000));
        const auto selection = frames.select(*stamp - arrival);
        assert(!selection.dropped && selection.write && selection.write->ptsNs == delta);
        frames.submit();
        const auto frame = frames.wait([] { assert(false); });
        assert(frame && frame->ptsNs == delta);
        assert(timeline.next(frame->ptsNs / 1000, delta == 0).presentationUs == delta / 1000);
        assert(!frames.select(std::nullopt).write); // Never generate a new frame on a control event.
    }
    // A new sensor time base must not introduce a backwards timestamp in the MP4.
    assert(camera.latch(1, arrival + 800'000'000) == arrival + 800'000'000);
    const auto late = frames.select(699'999'999);
    assert(late.write && late.write->ptsNs > 700'000'000);
    const auto corrected = timeline.next(late.write->ptsNs / 1000, false);
    assert(corrected.presentationUs > 700'100);
    assert(timeline.next(733'333, false).presentationUs == 733'333);
}

void blockedEncoderNeverOwnsThePreviewLoop() {
    FrameHandoff<int> frames;
    MosaicClock clock;
    std::latch consuming(1), release(1), available(1);
    std::thread encoder([&] {
        const auto first = frames.wait([] { assert(false); });
        assert(first && first->ptsNs == 0 && first->image == 1);
        consuming.count_down();
        release.wait(); // Simulate a swap that cannot return until all preview frames have run.
        assert(first->ptsNs == 0 && first->image == 1); // Still owned until the read fence.
        const auto latest = frames.wait([&] { available.count_down(); });
        assert(latest && latest->ptsNs == 1'000'000'000 && latest->image == 61);
        assert(!frames.wait([] { assert(false); }));
    });
    int previews = 0, dropped = 0;
    for (int i = 0; i <= 60; ++i) {
        const auto captureNs = i * 1'000'000'000LL / 60;
        if (!clock.advance(15, captureNs)) continue;
        ++previews;
        const auto selected = frames.select(captureNs);
        dropped += selected.dropped;
        if (i < 2) {
            assert(selected.write && selected.write->ptsNs == captureNs && !selected.retired);
            selected.write->image = previews;
            frames.submit();
            if (i == 0) consuming.wait();
        } else {
            assert(!selected.write); // No GPU copy once both banks are occupied.
            if (i == 2) assert(selected.retired && selected.retired->image == 2);
            else assert(!selected.retired);
        }
    }
    assert(previews == 61 && dropped == 59);
    release.count_down();
    available.wait();
    const auto resumed = frames.select(std::nullopt);
    assert(!resumed.dropped && resumed.write && resumed.write->ptsNs == 1'000'000'000);
    resumed.write->image = previews;
    frames.submit();
    frames.close(); // Closing must still deliver the already submitted final image.
    encoder.join();
}

void muxBacklogDropsOnlyRecordingWorkAndReleasesOnProgress() {
    evcam::CodecBacklog backlog;
    MosaicClock clock;
    int previews = 0, presented = 0;
    for (int i = 0; i < 60; ++i) {
        const auto ns = i * 1'000'000'000LL / 60;
        if (clock.advance(15, ns)) ++previews;
        // A software codec accepts swaps immediately, but only writes one sample in six.
        if (backlog.admit(ns, presented, i / 6)) ++presented;
    }
    assert(previews == 60 && presented == 12);
    for (int i = 60; i < 120; ++i) {
        const auto ns = i * 1'000'000'000LL / 60;
        assert(backlog.admit(ns, presented, presented));
        ++presented;
    }
    // Stop receiving output again. The counters never roll backwards within a session.
    const int written = presented - 1;
    assert(backlog.admit(2'000'000'000, presented, written));
    ++presented;
    assert(backlog.admit(2'016'666'667, presented, written));
    ++presented;
    assert(!backlog.admit(2'033'333'333, presented, written));
    // Missing output must not permanently starve a codec with internal lookahead.
    assert(backlog.admit(2'300'000'000, presented, written));
}

void closeWithoutAConsumerPickup() {
    FrameHandoff<int> queued;
    queued.select(123).write->image = 42;
    queued.submit();
    queued.close();
    auto* last = queued.wait([] { assert(false); });
    assert(last && last->image == 42 && last->ptsNs == 123);
    assert(!queued.wait([] { assert(false); }));

    FrameHandoff<int> withdrawn;
    withdrawn.select(0).write->image = 100;
    withdrawn.submit();
    assert(withdrawn.select(1'000).retired->image == 100);
    withdrawn.close();
    // The producer has detached: no stale image, no callback into a dead preview loop.
    assert(!withdrawn.wait([] { assert(false); }));
}
}  // namespace

int main() {
    onlyFreshFramesKeepTheirOwnSlotOnline();
    followsFastestCameraInsteadOfCountingEveryCallback();
    preservesCaptureTimeThroughJitterAndGaps();
    blockedEncoderNeverOwnsThePreviewLoop();
    muxBacklogDropsOnlyRecordingWorkAndReleasesOnProgress();
    closeWithoutAConsumerPickup();
}
