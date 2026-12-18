#include "camera/capture_timing.h"
#include "recording/segment_timeline.h"
#include "render/acquire_fence.h"
#include "render/frame_clock.h"
#include "render/frame_handoff.h"
#include "render/release_fence.h"

#include <array>
#include <cassert>
#include <latch>
#include <memory>
#include <semaphore>
#include <thread>

namespace {
using evcam::FrameClock;
using evcam::FrameHandoff;
using evcam::MosaicClock;
using std::nullopt;

void sensorCadenceIsIndependentOfCallbackBurstsAndWindowBoundaries() {
    evcam::CaptureTiming timing;
    assert(timing.sensor.take(1'000'000).ageMs == -1);
    // Sensor timestamps are not in the callback timebase. Two frames arrive in
    // a burst after a reader stall, despite the regular sensor period.
    timing.sensor.record(0, 500'000'000);
    timing.sensor.record(33'000'000, 533'000'000);
    timing.reader.record(600'000'000, 600'000'000);
    timing.reader.record(601'000'000, 601'000'000);
    const auto sensor = timing.sensor.take(610'000'000);
    const auto reader = timing.reader.take(610'000'000);
    assert(sensor.count == 2 && sensor.maxGapUs == 33'000 && sensor.ageMs == 77);
    assert(reader.count == 2 && reader.maxGapUs == 1'000 && reader.ageMs == 9);

    // Reporting must not reset the last-seen time or hide a gap across windows.
    const auto stalled = timing.reader.take(3'601'000'000);
    assert(!stalled.count && !stalled.maxGapUs && stalled.ageMs == 3000);
    timing.reader.record(3'701'000'000, 3'701'000'000);
    const auto resumed = timing.reader.take(3'700'999'999);
    assert(resumed.count == 1 && resumed.maxGapUs == 3'100'000 && resumed.ageMs == 0);
    // Restarting sensor clocks do not turn into giant positive gaps.
    timing.sensor.record(1'000'000, 3'702'000'000);
    timing.sensor.record(35'000'000, 3'736'000'000);
    assert(timing.sensor.take(3'737'000'000).maxGapUs == 34'000);
}

void bufferLifetimeSeparatesSensorGapsFromEncoderRetention() {
    evcam::CaptureTiming timing;
    auto& buffers = timing.buffers;
    buffers.acquire();
    timing.sensor.record(0, 1'000'000);
    buffers.readComplete(1'000'000, 9'000'000);
    // The camera stalls while its latest image is still used by the preview.
    auto first = buffers.take();
    assert(first.held == 1 && first.peak == 1 && first.returned == 0);
    assert(first.reads == 1 && first.readMaxUs == 8'000);
    timing.sensor.record(900'000'000, 901'000'000);
    buffers.acquire();
    buffers.release(1'000'000, 902'000'000, 901'000'000, 9'000'000);
    auto gap = buffers.take();
    assert(timing.sensor.take(902'000'000).maxGapUs == 900'000);
    assert(gap.held == 1 && gap.peak == 2 && gap.returned == 1);
    assert(gap.holdMaxUs == 901'000 && !gap.encoderTailMaxUs && !gap.reads);
    // The next draw is still sampling the old input after Render replaces it.
    buffers.acquire();
    buffers.readComplete(901'000'000, 950'000'000);
    buffers.release(901'000'000, 953'000'000, 934'000'000, 950'000'000);
    buffers.release(934'000'000, 954'000'000, 0, 0);
    auto slow = buffers.take();
    assert(!slow.held && slow.peak == 2 && slow.returned == 2);
    assert(slow.readMaxUs == 49'000 && slow.holdMaxUs == 52'000 && slow.encoderTailMaxUs == 16'000);
    auto idle = buffers.take();
    assert(!idle.peak && !idle.readMaxUs && !idle.holdMaxUs && !idle.encoderTailMaxUs);
}

void latestFrameDoesNotInheritTheOldestCallbackTime() {
    using namespace std::chrono_literals;
    evcam::ArrivalCoalescer peers;
    peers.consumed(0b11, {34'000'000, 34'000'000});
    peers.consumed(0b11, {67'000'000, 67'000'000});
    evcam::ArrivalBatch batch;
    assert(batch.queue(0, 100'000'000));
    assert(!batch.queue(0, 101'000'000));
    assert(peers.deadlineNs(batch.dirty, 0b11, batch.firstNs, 101'000'000) == 101'500'000);
    // The render thread is delayed for two periods. There is still only one
    // wake for this slot, but acquireLatest returns the newest exposure.
    assert(!batch.queue(0, 166'000'000));
    assert(batch.queue(1, 167'000'000));
    assert(batch.dirty == 0b11 && batch.latestNs[1] == 167'000'000);
    FrameClock clock;
    assert(clock.latch(500'000'000, batch.latestNs[0]) == 166'000'000);
    evcam::InputHealth health;
    health.received(evcam::InputHealth::Time(std::chrono::nanoseconds(batch.latestNs[0])));
    assert(!health.expire(evcam::InputHealth::Time(3100ms)));
    assert(health.expire(evcam::InputHealth::Time(3166ms)));
    batch.dirty = 0;
    assert(batch.queue(0, 199'000'000));
    assert(batch.firstNs[0] == 199'000'000 && batch.latestNs[0] == 199'000'000);
}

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
        previews += clock.advance({nullopt, nullopt, nullopt, timeNs}).has_value();
        if (tick % 2 == 0) {
            previews += clock.advance({timeNs + 500'000}).has_value();
            previews += clock.advance({nullopt, timeNs + 1'000'000}).has_value();
        }
        if (tick % 4 == 0) previews += clock.advance({nullopt, nullopt, timeNs + 1'500'000}).has_value();
        assert(!clock.advance({}));
    }
    assert(previews == 120);
    // The original leader disappears. Combined signals still advance the mosaic.
    assert(clock.advance({1'000'000'000, 1'000'000'000, 1'000'000'000}));
    assert(clock.advance({1'016'666'667, 1'016'666'667, 1'016'666'667}));
    // A faster camera must not be capped by the previous period.
    assert(clock.advance({nullopt, nullopt, 1'020'000'000}));
}

void delayedCallbacksDoNotStartAnotherMosaic() {
    MosaicClock clock;
    assert(clock.advance({0}) == 0);
    assert(!clock.advance({nullopt, 5'000'000}));
    assert(clock.advance({33'333'000}) == 33'333'000);
    // A late pair from another camera can arrive after a newer mosaic.
    // Neither the late image nor its next in-burst update starts a frame.
    assert(!clock.advance({nullopt, nullopt, 12'000'000}));
    assert(!clock.advance({nullopt, nullopt, 45'333'000}));
    assert(!clock.advance({nullopt, 38'333'000}));
    assert(clock.advance({66'666'000}) == 66'666'000);
    assert(!clock.advance({nullopt, 66'666'000}));
    assert(clock.advance({nullopt, 99'999'000}) == 99'999'000);
    assert(clock.advance({nullopt, 199'998'000}) == 199'998'000);
}

void coalescedCallbacksKeepTheLeadingSensorTime() {
    MosaicClock clock;
    assert(clock.advance({nullopt, 10'000'000}) == 10'000'000);
    assert(!clock.advance({22'000'000}));
    assert(clock.advance({55'000'000, 43'000'000}) == 43'000'000);
    assert(clock.advance({nullopt, 76'000'000}) == 76'000'000);
    // A real gap on the leading input must survive into the movie.
    assert(clock.advance({188'000'000, 176'000'000}) == 176'000'000);
}

void anyPrimedCameraCanContinueAlone() {
    for (int slot = 0; slot < evcam::kCameraCount; ++slot) {
        MosaicClock clock;
        assert(clock.advance({0, 2'000'000, 4'000'000, 6'000'000}));
        MosaicClock::Captures captures{};
        for (const int64_t stamp : {17'000'000, 97'000'000, 128'000'000, 253'000'000}) {
            captures[slot] = stamp;
            assert(clock.advance(captures) == stamp);
        }
    }
}

void staggeredCamerasKeepOneMosaicPerCapturePeriod() {
    MosaicClock clock;
    constexpr int64_t step = 33'333'333;
    constexpr int64_t phase = 12'900'000;
    assert(clock.advance({0}) == 0);
    assert(!clock.advance({nullopt, phase}));
    assert(clock.advance({step}) == step);
    assert(!clock.advance({nullopt, step + phase}));
    // The offset camera's next frame arrives before the leading callback.
    // A later frame from the leader is still part of that same capture cycle.
    for (int i = 2; i < 60; ++i) {
        assert(!clock.advance({nullopt, i * step + phase}));
        assert(clock.advance({i * step}) == i * step);
    }
    // No detach notification: a healthy peer must take over on its own.
    assert(!clock.advance({nullopt, 60 * step + phase}));
    assert(clock.advance({nullopt, 61 * step + phase}) == 61 * step + phase);
    clock.forget(1);
    assert(clock.advance({62 * step}) == 62 * step);
}

void rotationKeepsTheDequeuedSyncFrameOutOfTheCodecQueue() {
    evcam::CodecBacklog codec;
    evcam::writer::SegmentTimeline timeline(59'998, 60'000, 30);
    using Action = evcam::writer::SegmentTimeline::Action;
    assert(timeline.next(0, true).action == Action::Start);
    int presented = 1, dequeued = 1;
    const auto present = [&](int64_t ms) {
        if (!codec.admit(ms * 1'000'000, presented, dequeued)) return false;
        ++presented;
        return true;
    };

    // The last write completed at t=0. Two swaps precede the sync sample
    // coming out at t=50 ms. The old file is still closing at t=105 ms.
    assert(present(5));
    assert(present(32));
    assert(timeline.next(5'000, true).action == Action::Start);
    ++dequeued;
    assert(present(69));
    assert(present(105));
    // No further output: the regular backlog limit still applies.
    assert(!present(138));
    ++dequeued;
    assert(present(171));
}

void recordingPreservesSensorIntervalsWhileMosaicDelayConverges() {
    FrameClock camera;
    MosaicClock mosaic;
    constexpr int64_t start = 8'000'000'000;
    constexpr int64_t sensor = 42'000'000'000;
    evcam::RecordingClock recording(start);
    evcam::writer::SegmentTimeline timeline(10'000, 60'000, 60);
    const auto capture = [&](int64_t delta, int64_t delay) {
        const auto mapped = mosaic.advance({camera.latch(sensor + delta, start + delta + delay)});
        assert(mapped);
        return recording.advance(mosaic.leader(), sensor + delta, *mapped);
    };
    assert(!capture(-50'000'000, 30'000'000));
    const auto verify = [&](int64_t delta, int64_t delay) {
        const auto pts = capture(delta, delay);
        assert(pts && *pts == 24'000'000 + delta);
        const auto sample = timeline.next(*pts / 1000, delta == 0);
        assert(sample.presentationUs == delta / 1000);
    };
    verify(0, 24'000'000);
    verify(17'000'000, 23'950'000);
    verify(97'000'000, 2'000'000);
    verify(128'000'000, 0);
    verify(253'000'000, 8'000'000);
    verify(1'253'000'000, 0);
}

void recordingReanchorsOnSourceAndTimeBaseChanges() {
    evcam::RecordingClock recording(100'000'000);
    assert(recording.advance(0, 500'000'000, 124'000'000) == 24'000'000);
    assert(recording.advance(0, 600'000'000, 200'000'000) == 124'000'000);
    // The new source is ahead in mosaic time but behind in recording time.
    assert(recording.advance(1, 7'000'000'000, 210'000'000) == 134'000'000);
    recording.forget(0);
    assert(recording.advance(1, 7'033'000'000, 241'000'000) == 167'000'000);
    recording.forget(1);
    assert(recording.advance(1, 7'050'000'000, 310'000'000) == 210'000'000);
    assert(recording.advance(1, 1, 350'000'000) == 250'000'000);

    FrameClock restarted;
    assert(restarted.latch(1, 350'000'000) == 350'000'000);
    const auto jumped = restarted.latch(60'000'000'000, 390'000'000);
    assert(jumped && recording.advance(1, 60'000'000'000, *jumped) == 290'000'000);
    assert(recording.advance(1, 60'010'000'000, 1'000'000'000) == 900'000'000);
}

void preservesCaptureTimeThroughJitterAndGaps() {
    FrameClock camera;
    FrameHandoff<int> frames;
    evcam::writer::SegmentTimeline timeline(10'000, 60'000, 60);
    constexpr int64_t arrival = 8'000'000'000;
    constexpr int64_t sensor = 42'000'000'000;
    constexpr std::array<int64_t, 5> deltas{0, 16'667'000, 25'000'000, 101'003'000, 700'000'000};
    std::binary_semaphore ready(0);
    std::thread encoder([&] {
        size_t index = 0;
        const auto submit = [&](const auto& frame) {
            assert(index < deltas.size() && frame.ptsNs == deltas[index]);
            ++index;
            const auto sample = timeline.next(frame.ptsNs / 1000, frame.ptsNs == 0);
            assert(sample.presentationUs == frame.ptsNs / 1000);
            return true;
        };
        assert(frames.consume([&] { ready.release(); }, submit));
        assert(index == deltas.size());
    });
    const auto select = [&](int64_t ns) {
        auto selection = frames.select(ns);
        if (!selection.write) {
            ready.acquire();
            selection = frames.select(nullopt);
        }
        return selection;
    };
    for (const int64_t delta : deltas) {
        const auto stamp = camera.latch(sensor + delta, arrival + delta + delta / 10);
        assert(stamp && *stamp == arrival + delta);
        assert(!camera.latch(sensor + delta, arrival + delta + 100'000'000));
        const auto selection = select(*stamp - arrival);
        assert(!selection.dropped && selection.write && selection.write->ptsNs == delta);
        frames.submit();
        assert(!frames.select(std::nullopt).write); // Never generate a new frame on a control event.
    }
    // A new sensor time base must not introduce a backwards timestamp in the MP4.
    assert(camera.latch(1, arrival + 800'000'000) == arrival + 800'000'000);
    const auto late = select(699'999'999);
    assert(late.write && late.write->ptsNs > 700'000'000);
    frames.close();
    encoder.join();
    const auto corrected = timeline.next(late.write->ptsNs / 1000, false);
    assert(corrected.presentationUs > 700'100);
    assert(timeline.next(733'333, false).presentationUs == 733'333);
}

void blockedEncoderNeverOwnsThePreviewLoop() {
    FrameHandoff<std::shared_ptr<int>> frames;
    MosaicClock clock;
    std::latch reading(1), fence(1), swapping(1), swapDone(1), available(1);
    std::weak_ptr<int> first;
    std::thread encoder([&] {
        int submitted = 0;
        const auto submit = [&](auto& frame) {
            if (!submitted++) {
                reading.count_down();
                fence.wait();
                assert(*frame.image == 1 && frame.ptsNs == 0);
                frame.image.reset();
                swapping.count_down();
                swapDone.wait();
            } else {
                assert(*frame.image == 61 && frame.ptsNs == 1'000'000'000);
            }
            return true;
        };
        assert(frames.consume([&] { available.count_down(); }, submit));
        assert(submitted == 2);
    });
    int previews = 0, dropped = 0;
    for (int i = 0; i <= 60; ++i) {
        const auto captureNs = i * 1'000'000'000LL / 60;
        if (!clock.advance({captureNs, captureNs, captureNs, captureNs})) continue;
        ++previews;
        const auto selected = frames.select(captureNs);
        dropped += selected.dropped;
        if (!i) {
            selected.write->image = std::make_shared<int>(1);
            first = selected.write->image;
            frames.submit();
            reading.wait();
        } else {
            // Neither GPU work nor a blocked swap may queue a second image.
            assert(!selected.write);
            if (i == 2) {
                assert(!first.expired());
                fence.count_down();
                swapping.wait();
                assert(first.expired());
            }
        }
    }
    assert(previews == 61 && dropped == 59);
    swapDone.count_down();
    available.wait();
    const auto resumed = frames.select(nullopt);
    assert(!resumed.dropped && resumed.write && resumed.write->ptsNs == 1'000'000'000);
    resumed.write->image = std::make_shared<int>(previews);
    frames.submit();
    frames.close();
    encoder.join();
}

void codecBacklogDropsOnlyRecordingWorkAndReleasesOnProgress() {
    evcam::CodecBacklog backlog;
    MosaicClock clock;
    int previews = 0, presented = 0;
    for (int i = 0; i < 60; ++i) {
        const auto ns = i * 1'000'000'000LL / 60;
        if (clock.advance({ns, ns, ns, ns})) ++previews;
        // A software codec accepts swaps immediately, but only produces one sample in six.
        if (backlog.admit(ns, presented, i / 6)) ++presented;
    }
    assert(previews == 60 && presented == 12);
    for (int i = 60; i < 120; ++i) {
        const auto ns = i * 1'000'000'000LL / 60;
        assert(backlog.admit(ns, presented, presented));
        ++presented;
    }
    // Stop receiving output again. The counters never roll backwards within a session.
    const int dequeued = presented - 1;
    assert(backlog.admit(2'000'000'000, presented, dequeued));
    ++presented;
    assert(backlog.admit(2'016'666'667, presented, dequeued));
    ++presented;
    assert(!backlog.admit(2'033'333'333, presented, dequeued));
    // Missing output must not permanently starve a codec with internal lookahead.
    assert(backlog.admit(2'300'000'000, presented, dequeued));
}

void acquireFenceRequiresReadinessWithoutErrors() {
    int pipeFds[2];
    assert(pipe(pipeFds) == 0);
    const auto [reader, writer] = pipeFds;
    assert(evcam::pollAcquireFence(reader, 0) == ETIMEDOUT);
    assert(write(writer, "x", 1) == 1);
    assert(evcam::pollAcquireFence(reader, 0) == 0);
    close(writer);
    // A readable fd with a simultaneous hangup is not a completed acquire fence.
    assert(evcam::pollAcquireFence(reader, 0) == EIO);
    close(reader);
    assert(evcam::pollAcquireFence(reader, 0) == EBADF);
}

void repeatedReadSupersedesOnlyItsOwnContext() {
    int previous[2], current[2];
    assert(pipe(previous) == 0 && pipe(current) == 0);
    int returned = -1;
    {
        evcam::ReleaseFence read;
        read.reset(previous[0]);
        const std::array targets{&read};
        assert(evcam::publishReadFences(targets, [&] { return current[0]; }));
        assert(evcam::pollAcquireFence(previous[0], 0) == EBADF);
        returned = read.take();
    }
    assert(evcam::pollAcquireFence(returned, 0) == ETIMEDOUT);
    assert(write(current[1], "x", 1) == 1 && evcam::pollAcquireFence(returned, 0) == 0);
    close(returned);
    close(previous[1]);
    close(current[1]);
}

void partialFenceExportCannotReleaseAMosaic() {
    int source[2], previous[2];
    assert(pipe(source) == 0 && pipe(previous) == 0);
    evcam::ReleaseFence left, right;
    left.reset(previous[0]);
    std::array<evcam::ReleaseFence*, 4> targets{&left, nullptr, &right, nullptr};
    int partial = -1;
    assert(!evcam::publishReadFences(targets, [&] {
        if (partial >= 0) return -1;
        return partial = dup(source[0]);
    }));
    assert(partial >= 0 && evcam::pollAcquireFence(partial, 0) == EBADF);
    assert(left.get() == previous[0] && evcam::pollAcquireFence(previous[0], 0) == ETIMEDOUT);
    assert(right.get() < 0);
    assert(evcam::publishReadFences(targets, [&] { return dup(source[0]); }));
    const int one = left.take(), two = right.take();
    assert(one >= 0 && two >= 0 && one != two);
    close(one);
    assert(evcam::pollAcquireFence(two, 0) == ETIMEDOUT);
    assert(write(source[1], "x", 1) == 1 && evcam::pollAcquireFence(two, 0) == 0);
    close(two);
    close(previous[1]);
    close(source[0]);
    close(source[1]);
}

void failedPreSwapWaitKeepsImageUntilGpuDrain() {
    std::weak_ptr<int> first;
    {
        FrameHandoff<std::shared_ptr<int>> frames;
        auto* initial = frames.select(0).write;
        initial->image = std::make_shared<int>(1);
        first = initial->image;
        frames.submit();
        assert(!frames.select(1'000).write);
        assert(!frames.consume([] { assert(false); }, [](auto&) { return false; }));
        assert(!frames.select(2'000).write && !first.expired());
        frames.close();
    }
    assert(first.expired());
}

void closeWithoutAConsumerPickup() {
    for (bool submitted : {false, true}) {
        FrameHandoff<int> frames;
        if (submitted) {
            frames.select(123).write->image = 42;
            frames.submit();
            assert(!frames.select(1'000).write);
        }
        frames.close();
        // Finish the borrowed frame once, never resume a detached producer.
        int delivered = 0;
        assert(frames.consume([] { assert(false); }, [&](const auto& frame) {
            ++delivered;
            return frame.ptsNs == 123 && frame.image == 42;
        }));
        assert(delivered == (submitted ? 1 : 0));
    }
}

void frameClockConvergesOutFirstFrameDispatchJitterSmoothly() {
    FrameClock delayed, clean;
    constexpr int64_t step = 33'333'333;
    // Camera 0's first callback suffered a 24 ms Looper stall; camera 1 arrived cleanly.
    const auto first = delayed.latch(100'000'000, 124'000'000);
    assert(first && *first == 124'000'000);
    assert(clean.latch(100'000'000, 100'000'000) == 100'000'000);
    int64_t prev = *first;
    for (int i = 1; i <= 5; ++i) {
        const int64_t t = 100'000'000 + i * step;
        const auto d = delayed.latch(t, t);
        const auto c = clean.latch(t, t);
        assert(d && c && *d > prev);
        prev = *d;
        if (i >= 3) assert(*d == *c);
    }
}

void arrivalCoalescerBatchesOnlyPhaseLockedPeersWithinMicroWindow() {
    evcam::ArrivalCoalescer coalescer;
    constexpr int64_t period = 33'333'333;
    // Prime four synchronized cameras arriving within 0.8 ms of each other.
    coalescer.consumed(0b1111, {100'000'000, 100'300'000, 100'600'000, 100'800'000});
    coalescer.consumed(0b1111, {100'000'000 + period, 100'300'000 + period,
                                100'600'000 + period, 100'800'000 + period});

    const int64_t nextCycle = 100'000'000 + 2 * period;
    std::array<int64_t, evcam::kCameraCount> arrivals{nextCycle, 0, 0, 0};
    // Camera 0 arrives first while peers 1..3 are due within < 1 ms: arm micro-window.
    const auto wait = coalescer.deadlineNs(0b0001, 0b1111, arrivals, nextCycle + 100'000);
    assert(wait && *wait == nextCycle + evcam::ArrivalCoalescer::kWindowNs);
    // All four arrive 0.9 ms later: render immediately without waiting out the 1.5 ms cap.
    arrivals = {nextCycle, nextCycle + 300'000, nextCycle + 600'000, nextCycle + 900'000};
    assert(!coalescer.deadlineNs(0b1111, 0b1111, arrivals, nextCycle + 900'000));
    // Once the 1.5 ms cap elapses, never block for a dropped peer frame.
    assert(!coalescer.deadlineNs(0b0111, 0b1111, arrivals, nextCycle + evcam::ArrivalCoalescer::kWindowNs));

    // A static peer (primed once, no observed period) or an asynchronous peer (12 ms offset) causes zero delay.
    evcam::ArrivalCoalescer mixed;
    mixed.consumed(0b1111, {10'000'000, 10'000'000, 10'000'000, 10'000'000});
    mixed.consumed(0b0011, {10'000'000 + period, 22'000'000 + period, 0, 0});
    const int64_t t2 = 10'000'000 + 2 * period;
    assert(!mixed.deadlineNs(0b0001, 0b1111, {t2, 0, 0, 0}, t2));
    assert(!mixed.deadlineNs(0b0001, 0b1111, {t2, 0, 0, 0}, t2, evcam::ArrivalCoalescer::kBackgroundWindowNs));
}

void arrivalCoalescerBatchesG2dStaggeredPeersAndCapsAtQuarterPeriod() {
    evcam::ArrivalCoalescer coalescer;
    constexpr int64_t period = 33'333'333;
    // Four 30 fps cameras serialized through G2D: 0 ms, 1.8 ms, 3.6 ms, 5.4 ms.
    const std::array<int64_t, evcam::kCameraCount> c0{100'000'000, 101'800'000, 103'600'000, 105'400'000};
    const std::array<int64_t, evcam::kCameraCount> c1{c0[0] + period, c0[1] + period, c0[2] + period, c0[3] + period};
    coalescer.consumed(0b1111, c0);
    coalescer.consumed(0b1111, c1);

    const int64_t base = c0[0] + 2 * period;
    std::array<int64_t, evcam::kCameraCount> pending{base, 0, 0, 0};
    // Tight 1.5 ms turn-signal window wakes immediately when the next peer is 1.8 ms out.
    assert(!coalescer.deadlineNs(0b0001, 0b1111, pending, base + 50'000, evcam::ArrivalCoalescer::kWindowNs));
    // Quad composite (6 ms) and headless recording (8 ms) coalesce all four into a single wake.
    for (const int64_t win : {evcam::ArrivalCoalescer::kCompositeWindowNs, evcam::ArrivalCoalescer::kBackgroundWindowNs}) {
        auto d1 = coalescer.deadlineNs(0b0001, 0b1111, pending, base + 50'000, win);
        assert(d1 && *d1 == base + win);
        pending[1] = base + 1'800'000;
        assert(coalescer.deadlineNs(0b0011, 0b1111, pending, pending[1], win) == base + win);
        pending[2] = base + 3'600'000;
        assert(coalescer.deadlineNs(0b0111, 0b1111, pending, pending[2], win) == base + win);
        pending[3] = base + 5'400'000;
        // Once the last online camera arrives, wake immediately without waiting out the cap.
        assert(!coalescer.deadlineNs(0b1111, 0b1111, pending, pending[3], win));
        pending = {base, 0, 0, 0};
    }

    // High-rate 120 fps streams (8.33 ms period) cap the window to period / 4 (~2.08 ms).
    evcam::ArrivalCoalescer fast;
    constexpr int64_t fastPeriod = 8'333'333;
    fast.consumed(0b0011, {10'000'000, 11'500'000, 0, 0});
    fast.consumed(0b0011, {10'000'000 + fastPeriod, 11'500'000 + fastPeriod, 0, 0});
    const int64_t f2 = 10'000'000 + 2 * fastPeriod;
    const auto capped = fast.deadlineNs(0b0001, 0b0011, {f2, 0, 0, 0}, f2, evcam::ArrivalCoalescer::kBackgroundWindowNs);
    assert(capped && *capped == f2 + fastPeriod / 4);
}

void arrivalCoalescerAlignsWideStaggeredPeersToMosaicLeader() {
    evcam::ArrivalCoalescer coalescer;
    constexpr int64_t period = 33'333'333;
    constexpr int64_t win = evcam::ArrivalCoalescer::kCompositeWindowNs;
    // Real automotive stagger: 0 ms (leader=0), +2 ms (Cam 1), +8 ms (Cam 2, first half), +20 ms (Cam 3, second half).
    const std::array<int64_t, evcam::kCameraCount> c0{100'000'000, 102'000'000, 108'000'000, 120'000'000};
    const std::array<int64_t, evcam::kCameraCount> c1{c0[0] + period, c0[1] + period, c0[2] + period, c0[3] + period};
    coalescer.consumed(0b1111, c0);
    coalescer.consumed(0b1111, c1);

    const int64_t nextLeader = c0[0] + 2 * period;
    coalescer.consumed(0b0011, {nextLeader, c0[1] + 2 * period, 0, 0});
    const int64_t cycle3Leader = c0[0] + 3 * period;

    // First-half peer (+8 ms, > 16 ms before cycle3Leader) must drain AImageReader promptly
    // rather than holding an un-acquired buffer across the entire 33.3 ms period.
    const int64_t cam2FirstHalf = c0[2] + 2 * period;
    assert(!coalescer.deadlineNs(0b0100, 0b1111, {0, 0, cam2FirstHalf, 0}, cam2FirstHalf, win, 0));
    coalescer.consumed(0b0100, {0, 0, cam2FirstHalf, 0});

    // Second-half peer (+20 ms, 13.33 ms + 1.5 ms grace <= 16 ms hold cap):
    // turn-signal single preview (leader = -1) wakes immediately, whereas composite mode defers to leader.
    std::array<int64_t, evcam::kCameraCount> pending{0, 0, 0, c0[3] + 2 * period};
    assert(!coalescer.deadlineNs(0b1000, 0b1111, pending, pending[3], evcam::ArrivalCoalescer::kWindowNs, -1));
    const auto waitLeader = coalescer.deadlineNs(0b1000, 0b1111, pending, pending[3], win, 0);
    assert(waitLeader && *waitLeader == cycle3Leader + evcam::ArrivalCoalescer::kWindowNs);

    // Leader arrives at cycle3Leader; Cam 1 (+2 ms behind leader) falls within both leader's composite
    // window and Cam 3's 16 ms hold cap, merging Cam 3 + Leader 0 + Cam 1 into one single wake!
    pending[0] = cycle3Leader;
    const auto waitPeer1 = coalescer.deadlineNs(0b1001, 0b1111, pending, cycle3Leader, win, 0);
    assert(waitPeer1 && *waitPeer1 == pending[3] + evcam::ArrivalCoalescer::kMaxLeaderHoldNs);
    pending[1] = c0[1] + 3 * period;
    assert(pending[1] < *waitPeer1);
    assert(!coalescer.deadlineNs(0b1011, 0b1111, pending, pending[1], win, 0));

    // Wait: why did `0b1011 != 0b1111` return nullopt at `pending[1]`? Because Cam 2 (`0b0100`) is expected
    // at `cycle3Leader + 8 ms > *waitPeer1`, so once Cam 1 arrives, no remaining peer is due within limit!
    coalescer.consumed(0b1011, pending);

    // If the leader stalls past expected + grace in the next cycle, second-half peers are not deferred.
    coalescer.consumed(0b1100, {0, 0, c0[2] + 3 * period, c0[3] + 3 * period});
    const int64_t cam3AfterLeaderStall = c0[3] + 4 * period;
    assert(!coalescer.deadlineNs(0b1000, 0b1111, {0, 0, 0, cam3AfterLeaderStall}, cam3AfterLeaderStall, win, 0));

    // Even when HAL contention stretches observed period to 50 ms (20 fps), retention stays capped at 16 ms.
    evcam::ArrivalCoalescer contended;
    constexpr int64_t slow50 = 50'000'000;
    contended.consumed(0b0011, {100'000'000, 128'000'000, 0, 0});
    contended.consumed(0b0011, {100'000'000 + slow50, 128'000'000 + slow50, 0, 0});
    const int64_t slowPeer22msBeforeLeader = 128'000'000 + 2 * slow50;
    assert(!contended.deadlineNs(0b0010, 0b0011, {0, slowPeer22msBeforeLeader, 0, 0}, slowPeer22msBeforeLeader, win, 0));

    // A faster 60 fps peer (16.67 ms period vs 33.33 ms leader) is never held back for the 30 fps leader.
    evcam::ArrivalCoalescer mixedRate;
    constexpr int64_t fast60 = 16'666'667;
    mixedRate.consumed(0b0011, {100'000'000, 100'000'000, 0, 0});
    mixedRate.consumed(0b0011, {100'000'000 + period, 100'000'000 + fast60, 0, 0});
    const int64_t fastArrival = 100'000'000 + 2 * fast60;
    assert(!mixedRate.deadlineNs(0b0010, 0b0011, {0, fastArrival, 0, 0}, fastArrival, win, 0));
}

void deferredReadOverlapsSwapAndDrainsBeforeIdleOrRetainsOnFailure() {
    evcam::DeferredRead<std::shared_ptr<int>, int> deferred;
    FrameHandoff<std::shared_ptr<int>> frames;
    std::weak_ptr<int> first, second;
    std::binary_semaphore firstPresented(0), allowSecond(0), idleDrained(0);
    int idleCalls = 0;

    std::thread encoder([&] {
        int count = 0;
        const auto drain = [&] {
            ++idleCalls;
            const bool hadActive = deferred.active();
            const bool ok = deferred.drain([](std::shared_ptr<int>& img, int& fenceId) {
                assert(img && fenceId > 0);
                img.reset();
                return true;
            });
            if (hadActive) idleDrained.release();
            return ok;
        };
        const auto present = [&](auto& frame) {
            // Retire previous in-flight draw before swap, then stage current if GPU still busy.
            const bool ok = deferred.drain([](std::shared_ptr<int>& img, int&) {
                img.reset();
                return true;
            });
            assert(ok && !deferred.active());
            ++count;
            deferred.stage(std::move(frame.image), int{count});
            assert(!frame.image && deferred.active());
            if (count == 1) firstPresented.release();
            return true;
        };
        assert(frames.consume([&] { allowSecond.release(); }, present, drain));
    });

    // Frame 1 finishes swap with GPU fence still pending; no Frame 2 yet -> idle callback drains it immediately.
    auto* f1 = frames.select(1'000).write;
    assert(f1);
    f1->image = std::make_shared<int>(10);
    first = f1->image;
    frames.submit();
    firstPresented.acquire();
    idleDrained.acquire();
    assert(first.expired() && !deferred.active() && idleCalls >= 1);

    // Frame 2 staged, then close() drains the trailing in-flight read before consume() exits.
    auto* f2 = frames.select(2'000).write;
    assert(f2);
    f2->image = std::make_shared<int>(20);
    second = f2->image;
    frames.submit();
    frames.close();
    encoder.join();
    assert(second.expired() && !deferred.active());

    // A failed fence wait must keep the image alive until explicit GPU drain reset().
    std::weak_ptr<int> stuck;
    {
        auto img = std::make_shared<int>(99);
        stuck = img;
        deferred.stage(std::move(img), 3);
    }
    assert(!deferred.drain([](auto&, int&) { return false; }));
    assert(!stuck.expired() && deferred.active());
    deferred.reset();
    assert(stuck.expired() && !deferred.active());
}
}  // namespace

int main() {
    sensorCadenceIsIndependentOfCallbackBurstsAndWindowBoundaries();
    bufferLifetimeSeparatesSensorGapsFromEncoderRetention();
    latestFrameDoesNotInheritTheOldestCallbackTime();
    onlyFreshFramesKeepTheirOwnSlotOnline();
    followsFastestCameraInsteadOfCountingEveryCallback();
    delayedCallbacksDoNotStartAnotherMosaic();
    coalescedCallbacksKeepTheLeadingSensorTime();
    anyPrimedCameraCanContinueAlone();
    staggeredCamerasKeepOneMosaicPerCapturePeriod();
    rotationKeepsTheDequeuedSyncFrameOutOfTheCodecQueue();
    recordingPreservesSensorIntervalsWhileMosaicDelayConverges();
    recordingReanchorsOnSourceAndTimeBaseChanges();
    preservesCaptureTimeThroughJitterAndGaps();
    blockedEncoderNeverOwnsThePreviewLoop();
    codecBacklogDropsOnlyRecordingWorkAndReleasesOnProgress();
    acquireFenceRequiresReadinessWithoutErrors();
    repeatedReadSupersedesOnlyItsOwnContext();
    partialFenceExportCannotReleaseAMosaic();
    failedPreSwapWaitKeepsImageUntilGpuDrain();
    closeWithoutAConsumerPickup();
    frameClockConvergesOutFirstFrameDispatchJitterSmoothly();
    arrivalCoalescerBatchesOnlyPhaseLockedPeersWithinMicroWindow();
    arrivalCoalescerBatchesG2dStaggeredPeersAndCapsAtQuarterPeriod();
    arrivalCoalescerAlignsWideStaggeredPeersToMosaicLeader();
    deferredReadOverlapsSwapAndDrainsBeforeIdleOrRetainsOnFailure();
}
