#include "render/renderer_geometry.h"
#include "render/window_policy.h"

#include <cassert>
#include <cmath>

using namespace evcam;
using namespace evcam::geometry;
using namespace std::chrono_literals;

static void previewIsolation() {
    PreviewBackoff slow, peer;
    auto now = PreviewBackoff::Clock::time_point{};
    for (int i = 0; i < 3; ++i) {
        assert(slow.admit(now, false, true));
        now += 16ms;
        slow.presented(now, 16ms);
        peer.presented(now, i == 1 ? 1ms : 20ms);
    }
    assert(!slow.admit(now + 1ms, false, true));
    assert(peer.admit(now + 1ms, false, true));
    assert(slow.admit(now + 1ms, true, true));  // Rotation or correction.
    for (const auto delay : {64ms, 128ms, 256ms, 500ms, 500ms}) {
        assert(!slow.admit(now + delay - 1ms, false, true));
        assert(slow.admit(now + delay, false, true));
        now += delay + 20ms;
        slow.presented(now, 20ms);
    }
    now += 500ms;
    assert(slow.admit(now, false, true));
    slow.presented(now + 1ms, 1ms);
    assert(slow.admit(now + 2ms, false, true));

    for (int i = 0; i < 3; ++i) slow.presented(now += 20ms, 20ms);
    assert(!slow.admit(now, false, true));
    assert(slow.admit(now, false, false));  // Draw offline without waiting for a probe.
    assert(slow.admit(now + 1ms, false, true));
}

static void boundedSurfaceRecovery() {
    SurfaceRetry retry;
    auto now = SurfaceRetry::Clock::time_point{};
    assert(retry.failed(now));
    assert(retry.ready(now));  // Try the next draw immediately.
    assert(retry.failed(now));
    assert(!retry.ready(now + 99ms));
    assert(retry.ready(now += 100ms));
    // Successful creation alone must not reset the budget.
    assert(retry.failed(now));
    assert(!retry.ready(now + 499ms));
    assert(retry.ready(now += 500ms));
    assert(!retry.failed(now));

    SurfaceRetry recovered;
    assert(recovered.failed(now));
    assert(recovered.failed(now));
    now += 100ms;
    recovered.presented();
    assert(recovered.failed(now));
    assert(recovered.ready(now));
}

static void swapPercentiles() {
    SwapTiming preview, composite;
    auto now = SwapTiming::Clock::time_point{};
    assert(!composite.record(now, 17us));
    // Reverse order; 101 samples put nearest ranks at 96 and 100.
    for (int i = 101; i > 1; --i) {
        assert(!preview.record(now, i * 1ms));
        preview.skip();
        now += 100ms;
    }
    auto report = preview.record(now, 1ms);
    assert(report && report->count == 101 && report->skips == 100);
    assert(report->p95Us == 96000 && report->p99Us == 100000 && report->maxUs == 101000);
    report = composite.record(now, 23us);
    assert(report && report->count == 2 && !report->skips);
    assert(report->p95Us == 23 && report->p99Us == 23 && report->maxUs == 23);
    assert(!preview.record(now, 5us));
    report = preview.record(now + 10s, 1us);
    assert(report && report->count == 2 && !report->skips && report->maxUs == 5);

    // A busy consumer fills the sample bank before the reporting deadline.
    for (int i = 1; i < 1024; ++i) assert(!composite.record(now += 1ms, i * 1us));
    report = composite.record(now + 1ms, 1024us);
    assert(report && report->count == 1024 && report->p95Us == 973 && report->p99Us == 1014);
}

static void expect(const Corners& actual, const Corners& expected) {
    for (int i = 0; i < 8; ++i) assert(std::abs(actual[i] - expected[i]) < 1e-5f);
}

int main() {
    previewIsolation();
    boundedSurfaceRecovery();
    swapPercentiles();

    // Side previews are upright; the recorded four-up mosaic keeps sensor orientation.
    expect(preview(0, {}, {}).uv, kImage);
    expect(preview(1, {}, {}).uv, kImage);
    expect(preview(2, {}, {}).uv, {1, 0, 1, 1, 0, 0, 0, 1});
    expect(preview(3, {}, {}).uv, {0, 1, 0, 0, 1, 1, 1, 0});
    expect(kComposite[2].uv, kImage);
    expect(kComposite[3].uv, kImage);

    // A display rotation can cancel the side camera's mount rotation.
    PreviewOptions options;
    options.rotation = 90;
    expect(preview(2, options, {}).uv, kImage);
    options.rotation = -90;
    expect(preview(3, options, {}).uv, kImage);
    expect(preview(0, options, {}).uv, {1, 0, 1, 1, 0, 0, 0, 1});

    // A single mirror reverses the fine rotation and only its own axis of translation.
    Correction correction{2, .5f, .125f, .25f, 90, true, false};
    auto quad = preview(0, {}, correction);
    expect(quad.position, {.25f, 1.5f, .25f, -2.5f, -.75f, 1.5f, -.75f, -2.5f});
    expect(quad.uv, {1, 0, 0, 0, 1, 1, 0, 1});

    // The inverted display compensates after the mirror, not before it.
    options.rotation = 180;
    quad = preview(2, options, correction);
    expect(quad.position, {-.25f, -1.5f, -.25f, 2.5f, .75f, -1.5f, .75f, 2.5f});
    expect(quad.uv, {0, 0, 0, 1, 1, 0, 1, 1});

    correction = {1, 1, .125f, .25f, 0, false, true};
    options.rotation = 90;
    expect(preview(0, options, correction).position,
           {-1.5f, 1.25f, .5f, 1.25f, -1.5f, -.75f, .5f, -.75f});
    options.rotation = 270;
    expect(preview(0, options, correction).position,
           {-.5f, .75f, 1.5f, .75f, -.5f, -1.25f, 1.5f, -1.25f});

    // A bitmap's origin is the top-left of the encoded image, not the GL bottom-left.
    quad = watermark(160, 180, 320, 90, 1280, 720);
    expect(quad.position, {-.75f, .5f, -.25f, .5f, -.75f, .25f, -.25f, .25f});
    expect(quad.uv, {0, 0, 1, 0, 0, 1, 1, 1});
}
