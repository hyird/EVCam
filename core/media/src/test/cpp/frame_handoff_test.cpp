#include "camera/capture_timing.h"
#include "recording/segment_timeline.h"
#include "render/acquire_fence.h"
#include "render/frame_clock.h"
#include "render/frame_handoff.h"
#include "render/release_fence.h"

#include <array>
#include <cassert>
#include <chrono>
#include <concepts>
#include <latch>
#include <memory>
#include <semaphore>
#include <thread>

namespace {
using evcam::FrameClock;
using evcam::FrameHandoff;
using evcam::MappedNs;
using evcam::MonotonicNs;
using evcam::MosaicClock;
using evcam::MosaicNs;
using evcam::RecordingPtsNs;
using evcam::RecordingPtsUs;
using evcam::SegmentPtsUs;
using evcam::SensorNs;
using evcam::WallMs;
using evcam::mappedAt;
using evcam::mosaicAt;
using evcam::recordingUs;
using evcam::writer::SegmentTimeline;
using std::nullopt;
using namespace std::chrono_literals;

template<class A, class B>
concept CanSubtract = requires(A a, B b) { a - b; };

static_assert(!CanSubtract<SensorNs, MonotonicNs> && !CanSubtract<SensorNs, MappedNs>);
static_assert(!CanSubtract<MappedNs, MosaicNs> && !CanSubtract<MosaicNs, RecordingPtsNs>);
static_assert(!CanSubtract<RecordingPtsNs, RecordingPtsUs> && !CanSubtract<RecordingPtsUs, SegmentPtsUs>);
static_assert(!CanSubtract<WallMs, MonotonicNs> && !CanSubtract<WallMs, RecordingPtsUs>);
static_assert(!std::convertible_to<int64_t, RecordingPtsNs> && !std::convertible_to<SegmentPtsUs, int64_t>);
static_assert(!std::invocable<decltype(&FrameClock::latch), FrameClock&, MonotonicNs, SensorNs>);
static_assert(!std::invocable<decltype(&SegmentTimeline::next), SegmentTimeline&, SegmentPtsUs, bool>);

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
    evcam::ArrivalCoalescer peers;
    peers.consumed(0b11, {MonotonicNs{34ms}, MonotonicNs{34ms}});
    peers.consumed(0b11, {MonotonicNs{67ms}, MonotonicNs{67ms}});
    evcam::ArrivalBatch batch;
    assert(batch.queue(0, MonotonicNs{100ms}));
    assert(!batch.queue(0, MonotonicNs{101ms}));
    assert(peers.deadlineNs(batch.dirty, 0b11, batch.firstNs, MonotonicNs{101ms}) == MonotonicNs{101'500us});
    // The render thread is delayed for two periods. There is still only one
    // wake for this slot, but acquireLatest returns the newest exposure.
    assert(!batch.queue(0, MonotonicNs{166ms}));
    assert(batch.queue(1, MonotonicNs{167ms}));
    assert(batch.dirty == 0b11 && batch.latestNs[1] == MonotonicNs{167ms});
    FrameClock clock;
    assert(clock.latch(SensorNs{500ms}, batch.latestNs[0]) == MappedNs{166ms});
    evcam::InputHealth health;
    health.received(batch.latestNs[0]);
    assert(!health.expire(evcam::InputHealth::Time(3100ms)));
    assert(health.expire(evcam::InputHealth::Time(3166ms)));
    batch.dirty = 0;
    assert(batch.queue(0, MonotonicNs{199ms}));
    assert(batch.firstNs[0] == MonotonicNs{199ms} && batch.latestNs[0] == MonotonicNs{199ms});
}

void onlyFreshFramesKeepTheirOwnSlotOnline() {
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
        const MappedNs timeNs{tick * 8'333'333ns};
        previews += clock.advance({nullopt, nullopt, nullopt, timeNs}).has_value();
        if (tick % 2 == 0) {
            previews += clock.advance({timeNs + 500us}).has_value();
            previews += clock.advance({nullopt, timeNs + 1ms}).has_value();
        }
        if (tick % 4 == 0) previews += clock.advance({nullopt, nullopt, timeNs + 1500us}).has_value();
        assert(!clock.advance({}));
    }
    assert(previews == 120);
    // The original leader disappears. Combined signals still advance the mosaic.
    assert(clock.advance({MappedNs{1s}, MappedNs{1s}, MappedNs{1s}}));
    constexpr MappedNs next{1'016'666'667};
    assert(clock.advance({next, next, next}));
    // A faster camera must not be capped by the previous period.
    assert(clock.advance({nullopt, nullopt, MappedNs{1020ms}}));
}

void delayedCallbacksDoNotStartAnotherMosaic() {
    MosaicClock clock;
    assert(clock.advance({MappedNs{}}) == MosaicNs{});
    assert(!clock.advance({nullopt, MappedNs{5ms}}));
    assert(clock.advance({MappedNs{33'333us}}) == MosaicNs{33'333us});
    // A late pair from another camera can arrive after a newer mosaic.
    // Neither the late image nor its next in-burst update starts a frame.
    assert(!clock.advance({nullopt, nullopt, MappedNs{12ms}}));
    assert(!clock.advance({nullopt, nullopt, MappedNs{45'333us}}));
    assert(!clock.advance({nullopt, MappedNs{38'333us}}));
    assert(clock.advance({MappedNs{66'666us}}) == MosaicNs{66'666us});
    assert(!clock.advance({nullopt, MappedNs{66'666us}}));
    assert(clock.advance({nullopt, MappedNs{99'999us}}) == MosaicNs{99'999us});
    assert(clock.advance({nullopt, MappedNs{199'998us}}) == MosaicNs{199'998us});
}

void coalescedCallbacksKeepTheLeadingSensorTime() {
    MosaicClock clock;
    assert(clock.advance({nullopt, MappedNs{10ms}}) == MosaicNs{10ms});
    assert(!clock.advance({MappedNs{22ms}}));
    assert(clock.advance({MappedNs{55ms}, MappedNs{43ms}}) == MosaicNs{43ms});
    assert(clock.advance({nullopt, MappedNs{76ms}}) == MosaicNs{76ms});
    // A real gap on the leading input must survive into the movie.
    assert(clock.advance({MappedNs{188ms}, MappedNs{176ms}}) == MosaicNs{176ms});
}

void anyPrimedCameraCanContinueAlone() {
    for (int slot = 0; slot < evcam::kCameraCount; ++slot) {
        MosaicClock clock;
        assert(clock.advance({MappedNs{}, MappedNs{2ms}, MappedNs{4ms}, MappedNs{6ms}}));
        MosaicClock::Captures captures{};
        for (const auto stamp : {17ms, 97ms, 128ms, 253ms}) {
            captures[slot] = MappedNs{stamp};
            assert(clock.advance(captures) == MosaicNs{stamp});
        }
    }
}

void staggeredCamerasKeepOneMosaicPerCapturePeriod() {
    MosaicClock clock;
    constexpr auto step = 33'333'333ns;
    constexpr auto phase = 12'900us;
    assert(clock.advance({MappedNs{}}) == MosaicNs{});
    assert(!clock.advance({nullopt, MappedNs{phase}}));
    assert(clock.advance({MappedNs{step}}) == MosaicNs{step});
    assert(!clock.advance({nullopt, MappedNs{step + phase}}));
    // The offset camera's next frame arrives before the leading callback.
    // A later frame from the leader is still part of that same capture cycle.
    for (int i = 2; i < 60; ++i) {
        assert(!clock.advance({nullopt, MappedNs{i * step + phase}}));
        assert(clock.advance({MappedNs{i * step}}) == MosaicNs{i * step});
    }
    // No detach notification: a healthy peer must take over on its own.
    assert(!clock.advance({nullopt, MappedNs{60 * step + phase}}));
    assert(clock.advance({nullopt, MappedNs{61 * step + phase}}) == MosaicNs{61 * step + phase});
    clock.forget(1);
    assert(clock.advance({MappedNs{62 * step}}) == MosaicNs{62 * step});
}

void rotationKeepsTheDequeuedSyncFrameOutOfTheCodecQueue() {
    evcam::CodecBacklog codec;
    SegmentTimeline timeline(WallMs{59'998}, 60s, 30);
    using Action = SegmentTimeline::Action;
    assert(timeline.next(RecordingPtsUs{}, true).action == Action::Start);
    int presented = 1, dequeued = 1;
    const auto present = [&](int64_t ms) {
        if (!codec.admit(RecordingPtsNs{std::chrono::milliseconds{ms}}, presented, dequeued)) return false;
        ++presented;
        return true;
    };

    // The last write completed at t=0. Two swaps precede the sync sample
    // coming out at t=50 ms. The old file is still closing at t=105 ms.
    assert(present(5));
    assert(present(32));
    assert(timeline.next(RecordingPtsUs{5ms}, true).action == Action::Start);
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
    constexpr MonotonicNs start{8s};
    constexpr SensorNs sensor{42s};
    evcam::RecordingClock recording(start);
    SegmentTimeline timeline(WallMs{10'000}, 60s, 60);
    const auto capture = [&](auto delta, auto delay) {
        const auto mapped = mosaic.advance({camera.latch(sensor + delta, start + delta + delay)});
        assert(mapped);
        return recording.advance(mosaic.leader(), sensor + delta, *mapped);
    };
    assert(!capture(-50ms, 30ms));
    const auto verify = [&](auto delta, auto delay) {
        const auto pts = capture(delta, delay);
        assert(pts && *pts == RecordingPtsNs{24ms + delta});
        const auto sample = timeline.next(recordingUs(*pts), delta == 0ms);
        assert(sample.presentationUs == SegmentPtsUs{delta});
    };
    verify(0ms, 24ms);
    verify(17ms, 23'950us);
    verify(97ms, 2ms);
    verify(128ms, 0ms);
    verify(253ms, 8ms);
    verify(1253ms, 0ms);
}

void recordingReanchorsOnSourceAndTimeBaseChanges() {
    evcam::RecordingClock recording(MonotonicNs{100ms});
    assert(recording.advance(0, SensorNs{500ms}, MosaicNs{124ms}) == RecordingPtsNs{24ms});
    assert(recording.advance(0, SensorNs{600ms}, MosaicNs{200ms}) == RecordingPtsNs{124ms});
    // The new source is ahead in mosaic time but behind in recording time.
    assert(recording.advance(1, SensorNs{7s}, MosaicNs{210ms}) == RecordingPtsNs{134ms});
    recording.forget(0);
    assert(recording.advance(1, SensorNs{7033ms}, MosaicNs{241ms}) == RecordingPtsNs{167ms});
    recording.forget(1);
    assert(recording.advance(1, SensorNs{7050ms}, MosaicNs{310ms}) == RecordingPtsNs{210ms});
    assert(recording.advance(1, SensorNs{1}, MosaicNs{350ms}) == RecordingPtsNs{250ms});

    FrameClock restarted;
    assert(restarted.latch(SensorNs{1}, MonotonicNs{350ms}) == MappedNs{350ms});
    const auto jumped = restarted.latch(SensorNs{60s}, MonotonicNs{390ms});
    assert(jumped && recording.advance(1, SensorNs{60s}, mosaicAt(*jumped)) == RecordingPtsNs{290ms});
    assert(recording.advance(1, SensorNs{60'010ms}, MosaicNs{1s}) == RecordingPtsNs{900ms});
}

void reconnectPreservesOutageAndRebasesOnlyTheNewSegment() {
    constexpr MonotonicNs start{24h};
    constexpr WallMs wall{59'800};
    FrameClock camera;
    MosaicClock mosaic;
    evcam::RecordingClock recording(start);
    SegmentTimeline timeline(wall, 60s, 30);
    evcam::InputHealth health;
    const auto deliver = [&](SensorNs sensor, MonotonicNs arrival, bool sync) {
        const auto stamp = mosaic.advance({camera.latch(sensor, arrival)});
        assert(stamp);
        health.received(arrival);
        const auto pts = recording.advance(mosaic.leader(), sensor, *stamp);
        assert(pts);
        return timeline.next(recordingUs(*pts), sync);
    };

    const auto first = deliver(SensorNs{42s}, start + 150ms, true);
    assert(first.wallMs == WallMs{59'950} && first.presentationUs == SegmentPtsUs{});
    assert(health.expire(start + 3150ms));
    mosaic.forget(0);
    recording.forget(0);
    mosaic = {};
    camera = {};
    // The restarted reader reuses the same slot and starts a new sensor epoch.
    const auto resumed = deliver(SensorNs{}, start + 4s, false);
    assert(resumed.action == SegmentTimeline::Action::Append && resumed.presentationUs == SegmentPtsUs{3850ms});
    const auto opening = deliver(SensorNs{33ms}, start + 4040ms, true);
    assert(opening.action == SegmentTimeline::Action::Start && opening.wallMs == WallMs{63'833});
    assert(opening.presentationUs == SegmentPtsUs{});
    const auto next = deliver(SensorNs{73ms}, start + 4090ms, false);
    assert(next.wallMs == WallMs{63'873} && next.presentationUs == SegmentPtsUs{40ms});
}

void multiDayRecordingNeverAccumulatesTruncationAcrossSegments() {
    constexpr MonotonicNs start{720h};
    constexpr SensorNs sensor{24h};
    constexpr WallMs wall{1'800'000'000'000};
    FrameClock camera;
    MosaicClock mosaic;
    evcam::RecordingClock recording(start);
    SegmentTimeline timeline(wall, 60s, 30);
    // Sample both sides of each minute over three days, with fractional
    // microseconds and varying callback delay. No synthetic intermediate frames.
    for (int minute = 0; minute < 3 * 24 * 60; ++minute) {
        const auto base = minute * 60s + 17'000'901ns;
        for (const auto offset : {0ns, 33'333'333ns, 59'950'000'000ns}) {
            const auto elapsed = base + offset;
            const auto arrival = start + elapsed + (offset == 0ns ? 0ms : 4ms);
            const auto stamp = mosaic.advance({camera.latch(sensor + elapsed, arrival)});
            assert(stamp);
            const auto pts = recording.advance(mosaic.leader(), sensor + elapsed, *stamp);
            assert(pts == RecordingPtsNs{elapsed});
            const auto sample = timeline.next(recordingUs(*pts), offset == 0ns);
            assert((sample.action == SegmentTimeline::Action::Start) == (offset == 0ns));
            assert(sample.wallMs == wall + std::chrono::duration_cast<std::chrono::milliseconds>(elapsed));
            // Truncate the absolute codec timestamps, not each frame interval.
            assert(sample.presentationUs == SegmentPtsUs{elapsed.count() / 1000 - base.count() / 1000});
        }
    }
}

void preservesCaptureTimeThroughJitterAndGaps() {
    FrameClock camera;
    FrameHandoff<int> frames;
    SegmentTimeline timeline(WallMs{10'000}, 60s, 60);
    constexpr MonotonicNs arrival{8s};
    constexpr SensorNs sensor{42s};
    evcam::RecordingClock recording(arrival);
    constexpr std::array<int64_t, 5> deltas{0, 16'667'000, 25'000'000, 101'003'000, 700'000'000};
    std::binary_semaphore ready(0);
    std::thread encoder([&] {
        size_t index = 0;
        const auto submit = [&](const auto& frame) {
            assert(index < deltas.size() && frame.ptsNs == RecordingPtsNs{deltas[index]});
            const auto sample = timeline.next(recordingUs(frame.ptsNs), index == 0);
            assert(sample.presentationUs == SegmentPtsUs{deltas[index] / 1000});
            ++index;
            return true;
        };
        assert(frames.consume([&] { ready.release(); }, submit));
        assert(index == deltas.size());
    });
    const auto select = [&](RecordingPtsNs ns) {
        auto selection = frames.select(ns);
        if (!selection.write) {
            ready.acquire();
            selection = frames.select(nullopt);
        }
        return selection;
    };
    for (const int64_t delta : deltas) {
        const std::chrono::nanoseconds offset{delta};
        const auto stamp = camera.latch(sensor + offset, arrival + offset + offset / 10);
        assert(stamp && *stamp == mappedAt(arrival) + offset);
        assert(!camera.latch(sensor + offset, arrival + offset + 100ms));
        const auto pts = recording.advance(0, sensor + offset, mosaicAt(*stamp));
        assert(pts);
        const auto selection = select(*pts);
        assert(!selection.dropped && selection.write && selection.write->ptsNs == RecordingPtsNs{delta});
        frames.submit();
        assert(!frames.select(std::nullopt).write); // Never generate a new frame on a control event.
    }
    // A new sensor time base must not introduce a backwards timestamp in the MP4.
    assert(camera.latch(SensorNs{1}, arrival + 800ms) == mappedAt(arrival) + 800ms);
    const auto late = select(RecordingPtsNs{699'999'999});
    assert(late.write && late.write->ptsNs > RecordingPtsNs{700ms});
    frames.close();
    encoder.join();
    const auto corrected = timeline.next(recordingUs(late.write->ptsNs), false);
    assert(corrected.presentationUs > SegmentPtsUs{700'100});
    assert(timeline.next(RecordingPtsUs{733'333}, false).presentationUs == SegmentPtsUs{733'333});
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
                assert(*frame.image == 1 && frame.ptsNs == RecordingPtsNs{});
                frame.image.reset();
                swapping.count_down();
                swapDone.wait();
            } else {
                assert(*frame.image == 61 && frame.ptsNs == RecordingPtsNs{1s});
            }
            return true;
        };
        assert(frames.consume([&] { available.count_down(); }, submit));
        assert(submitted == 2);
    });
    int previews = 0, dropped = 0;
    for (int i = 0; i <= 60; ++i) {
        const MappedNs captureNs{i * 1'000'000'000LL / 60};
        if (!clock.advance({captureNs, captureNs, captureNs, captureNs})) continue;
        ++previews;
        const auto selected = frames.select(RecordingPtsNs{captureNs - MappedNs{}});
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
    assert(!resumed.dropped && resumed.write && resumed.write->ptsNs == RecordingPtsNs{1s});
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
        const MappedNs ns{i * 1'000'000'000LL / 60};
        if (clock.advance({ns, ns, ns, ns})) ++previews;
        // A software codec accepts swaps immediately, but only produces one sample in six.
        if (backlog.admit(RecordingPtsNs{ns - MappedNs{}}, presented, i / 6)) ++presented;
    }
    assert(previews == 60 && presented == 12);
    for (int i = 60; i < 120; ++i) {
        const auto ns = i * 1'000'000'000LL / 60;
        assert(backlog.admit(RecordingPtsNs{ns}, presented, presented));
        ++presented;
    }
    // Stop receiving output again. The counters never roll backwards within a session.
    const int dequeued = presented - 1;
    assert(backlog.admit(RecordingPtsNs{2s}, presented, dequeued));
    ++presented;
    assert(backlog.admit(RecordingPtsNs{2'016'666'667}, presented, dequeued));
    ++presented;
    assert(!backlog.admit(RecordingPtsNs{2'033'333'333}, presented, dequeued));
    // Missing output must not permanently starve a codec with internal lookahead.
    assert(backlog.admit(RecordingPtsNs{2300ms}, presented, dequeued));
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
        auto* initial = frames.select(RecordingPtsNs{}).write;
        initial->image = std::make_shared<int>(1);
        first = initial->image;
        frames.submit();
        assert(!frames.select(RecordingPtsNs{1us}).write);
        assert(!frames.consume([] { assert(false); }, [](auto&) { return false; }));
        assert(!frames.select(RecordingPtsNs{2us}).write && !first.expired());
        frames.close();
    }
    assert(first.expired());
}

void closeWithoutAConsumerPickup() {
    for (bool submitted : {false, true}) {
        FrameHandoff<int> frames;
        if (submitted) {
            frames.select(RecordingPtsNs{123}).write->image = 42;
            frames.submit();
            assert(!frames.select(RecordingPtsNs{1us}).write);
        }
        frames.close();
        // Finish the borrowed frame once, never resume a detached producer.
        int delivered = 0;
        assert(frames.consume([] { assert(false); }, [&](const auto& frame) {
            ++delivered;
            return frame.ptsNs == RecordingPtsNs{123} && frame.image == 42;
        }));
        assert(delivered == (submitted ? 1 : 0));
    }
}

void frameClockConvergesOutFirstFrameDispatchJitterSmoothly() {
    FrameClock delayed, clean;
    constexpr int64_t step = 33'333'333;
    // Camera 0's first callback suffered a 24 ms Looper stall; camera 1 arrived cleanly.
    const auto first = delayed.latch(SensorNs{100ms}, MonotonicNs{124ms});
    assert(first && *first == MappedNs{124ms});
    assert(clean.latch(SensorNs{100ms}, MonotonicNs{100ms}) == MappedNs{100ms});
    auto prev = *first;
    for (int i = 1; i <= 5; ++i) {
        const std::chrono::nanoseconds t{100'000'000 + i * step};
        const auto d = delayed.latch(SensorNs{t}, MonotonicNs{t});
        const auto c = clean.latch(SensorNs{t}, MonotonicNs{t});
        assert(d && c && *d > prev);
        prev = *d;
        if (i >= 3) assert(*d == *c);
    }
}

void arrivalCoalescerBatchesOnlyPhaseLockedPeersWithinMicroWindow() {
    evcam::ArrivalCoalescer coalescer;
    constexpr auto period = 33'333'333ns;
    // Prime four synchronized cameras arriving within 0.8 ms of each other.
    for (const auto t : {MonotonicNs{100ms}, MonotonicNs{100ms} + period})
        coalescer.consumed(0b1111, {t, t + 300us, t + 600us, t + 800us});

    const MonotonicNs nextCycle{100ms + 2 * period};
    std::array<MonotonicNs, evcam::kCameraCount> arrivals{nextCycle};
    // Camera 0 arrives first while peers 1..3 are due within < 1 ms: arm micro-window.
    const auto wait = coalescer.deadlineNs(0b0001, 0b1111, arrivals, nextCycle + 100us);
    assert(wait && *wait == nextCycle + evcam::ArrivalCoalescer::kWindowNs);
    // All four arrive 0.9 ms later: render immediately without waiting out the 1.5 ms cap.
    arrivals = {nextCycle, nextCycle + 300us, nextCycle + 600us, nextCycle + 900us};
    assert(!coalescer.deadlineNs(0b1111, 0b1111, arrivals, nextCycle + 900us));
    // Once the 1.5 ms cap elapses, never block for a dropped peer frame.
    assert(!coalescer.deadlineNs(0b0111, 0b1111, arrivals, nextCycle + evcam::ArrivalCoalescer::kWindowNs));

    // A static peer (primed once, no observed period) or an asynchronous peer (12 ms offset) causes zero delay.
    evcam::ArrivalCoalescer mixed;
    constexpr MonotonicNs t0{10ms};
    mixed.consumed(0b1111, {t0, t0, t0, t0});
    mixed.consumed(0b0011, {t0 + period, t0 + 12ms + period});
    const auto t2 = t0 + 2 * period;
    assert(!mixed.deadlineNs(0b0001, 0b1111, {t2}, t2));
    assert(!mixed.deadlineNs(0b0001, 0b1111, {t2}, t2, evcam::ArrivalCoalescer::kBackgroundWindowNs));
}

void arrivalCoalescerBatchesG2dStaggeredPeersAndCapsAtQuarterPeriod() {
    evcam::ArrivalCoalescer coalescer;
    constexpr auto period = 33'333'333ns;
    // Four 30 fps cameras serialized through G2D: 0 ms, 1.8 ms, 3.6 ms, 5.4 ms.
    for (const auto t : {MonotonicNs{100ms}, MonotonicNs{100ms} + period})
        coalescer.consumed(0b1111, {t, t + 1800us, t + 3600us, t + 5400us});

    const MonotonicNs base{100ms + 2 * period};
    std::array<MonotonicNs, evcam::kCameraCount> pending{base};
    // Tight 1.5 ms turn-signal window wakes immediately when the next peer is 1.8 ms out.
    assert(!coalescer.deadlineNs(0b0001, 0b1111, pending, base + 50us, evcam::ArrivalCoalescer::kWindowNs));
    // Quad composite (6 ms) and headless recording (8 ms) coalesce all four into a single wake.
    for (const auto win : {evcam::ArrivalCoalescer::kCompositeWindowNs, evcam::ArrivalCoalescer::kBackgroundWindowNs}) {
        auto d1 = coalescer.deadlineNs(0b0001, 0b1111, pending, base + 50us, win);
        assert(d1 && *d1 == base + win);
        pending[1] = base + 1800us;
        assert(coalescer.deadlineNs(0b0011, 0b1111, pending, pending[1], win) == base + win);
        pending[2] = base + 3600us;
        assert(coalescer.deadlineNs(0b0111, 0b1111, pending, pending[2], win) == base + win);
        pending[3] = base + 5400us;
        // Once the last online camera arrives, wake immediately without waiting out the cap.
        assert(!coalescer.deadlineNs(0b1111, 0b1111, pending, pending[3], win));
        pending = {base};
    }

    // High-rate 120 fps streams (8.33 ms period) cap the window to period / 4 (~2.08 ms).
    evcam::ArrivalCoalescer fast;
    constexpr auto fastPeriod = 8'333'333ns;
    constexpr MonotonicNs f0{10ms};
    fast.consumed(0b0011, {f0, f0 + 1500us});
    fast.consumed(0b0011, {f0 + fastPeriod, f0 + 1500us + fastPeriod});
    const auto f2 = f0 + 2 * fastPeriod;
    const auto capped = fast.deadlineNs(0b0001, 0b0011, {f2}, f2, evcam::ArrivalCoalescer::kBackgroundWindowNs);
    assert(capped && *capped == f2 + fastPeriod / 4);
}

void arrivalCoalescerAlignsWideStaggeredPeersToMosaicLeader() {
    evcam::ArrivalCoalescer coalescer;
    constexpr auto period = 33'333'333ns;
    constexpr auto win = evcam::ArrivalCoalescer::kCompositeWindowNs;
    // Real automotive stagger: 0 ms (leader=0), +2 ms (Cam 1), +8 ms (Cam 2, first half), +20 ms (Cam 3, second half).
    constexpr MonotonicNs start{100ms};
    for (const auto t : {start, start + period})
        coalescer.consumed(0b1111, {t, t + 2ms, t + 8ms, t + 20ms});

    const auto nextLeader = start + 2 * period;
    coalescer.consumed(0b0011, {nextLeader, nextLeader + 2ms});
    const auto cycle3Leader = start + 3 * period;

    // First-half peer (+8 ms, > 16 ms before cycle3Leader) must drain AImageReader promptly
    // rather than holding an un-acquired buffer across the entire 33.3 ms period.
    const auto cam2FirstHalf = nextLeader + 8ms;
    std::array<MonotonicNs, evcam::kCameraCount> pending{};
    pending[2] = cam2FirstHalf;
    assert(!coalescer.deadlineNs(0b0100, 0b1111, pending, cam2FirstHalf, win, 0));
    coalescer.consumed(0b0100, pending);

    // Second-half peer (+20 ms, 13.33 ms + 1.5 ms grace <= 16 ms hold cap):
    // turn-signal single preview (leader = -1) wakes immediately, whereas composite mode defers to leader.
    pending[3] = nextLeader + 20ms;
    assert(!coalescer.deadlineNs(0b1000, 0b1111, pending, pending[3], evcam::ArrivalCoalescer::kWindowNs, -1));
    const auto waitLeader = coalescer.deadlineNs(0b1000, 0b1111, pending, pending[3], win, 0);
    assert(waitLeader && *waitLeader == cycle3Leader + evcam::ArrivalCoalescer::kWindowNs);

    // Leader arrives at cycle3Leader; Cam 1 (+2 ms behind leader) falls within both leader's composite
    // window and Cam 3's 16 ms hold cap, merging Cam 3 + Leader 0 + Cam 1 into one single wake!
    pending[0] = cycle3Leader;
    const auto waitPeer1 = coalescer.deadlineNs(0b1001, 0b1111, pending, cycle3Leader, win, 0);
    assert(waitPeer1 && *waitPeer1 == pending[3] + evcam::ArrivalCoalescer::kMaxLeaderHoldNs);
    pending[1] = cycle3Leader + 2ms;
    assert(pending[1] < *waitPeer1);
    assert(!coalescer.deadlineNs(0b1011, 0b1111, pending, pending[1], win, 0));

    // Wait: why did `0b1011 != 0b1111` return nullopt at `pending[1]`? Because Cam 2 (`0b0100`) is expected
    // at `cycle3Leader + 8 ms > *waitPeer1`, so once Cam 1 arrives, no remaining peer is due within limit!
    coalescer.consumed(0b1011, pending);

    // If the leader stalls past expected + grace in the next cycle, second-half peers are not deferred.
    pending[2] = cycle3Leader + 8ms;
    pending[3] = cycle3Leader + 20ms;
    coalescer.consumed(0b1100, pending);
    pending[3] += period;
    assert(!coalescer.deadlineNs(0b1000, 0b1111, pending, pending[3], win, 0));

    // Even when HAL contention stretches observed period to 50 ms (20 fps), retention stays capped at 16 ms.
    evcam::ArrivalCoalescer contended;
    constexpr auto slow50 = 50ms;
    contended.consumed(0b0011, {start, start + 28ms});
    contended.consumed(0b0011, {start + slow50, start + 28ms + slow50});
    const auto slowPeer22msBeforeLeader = start + 28ms + 2 * slow50;
    assert(!contended.deadlineNs(0b0010, 0b0011, {MonotonicNs{}, slowPeer22msBeforeLeader},
                                 slowPeer22msBeforeLeader, win, 0));

    // A faster 60 fps peer (16.67 ms period vs 33.33 ms leader) is never held back for the 30 fps leader.
    evcam::ArrivalCoalescer mixedRate;
    constexpr auto fast60 = 16'666'667ns;
    mixedRate.consumed(0b0011, {start, start});
    mixedRate.consumed(0b0011, {start + period, start + fast60});
    const auto fastArrival = start + 2 * fast60;
    assert(!mixedRate.deadlineNs(0b0010, 0b0011, {MonotonicNs{}, fastArrival}, fastArrival, win, 0));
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
    auto* f1 = frames.select(RecordingPtsNs{1us}).write;
    assert(f1);
    f1->image = std::make_shared<int>(10);
    first = f1->image;
    frames.submit();
    firstPresented.acquire();
    idleDrained.acquire();
    assert(first.expired() && !deferred.active() && idleCalls >= 1);

    // Frame 2 staged, then close() drains the trailing in-flight read before consume() exits.
    auto* f2 = frames.select(RecordingPtsNs{2us}).write;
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
    reconnectPreservesOutageAndRebasesOnlyTheNewSegment();
    multiDayRecordingNeverAccumulatesTruncationAcrossSegments();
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
