#include "diagnostics/timing.h"
#include "parallel_batch.h"
#include "render/fisheye_lut.h"
#include "render/hardware_buffer_cache.h"
#include "render/render_loop.h"
#include "render/renderer_geometry.h"
#include "render/window_policy.h"

#include <cassert>
#include <cmath>
#include <future>
#include <memory>
#include <mutex>
#include <optional>
#include <utility>

using namespace evcam;
using namespace evcam::geometry;
using namespace std::chrono_literals;

// The looper may fail while a command is pending, or just after committing
// an ownership transfer but before the borrower has observed its result.
static void terminalRenderChannel(bool committed) {
    std::mutex mutex;
    RenderChannel channel;
    channel.start();
    const RenderChannel::Command command;
    std::promise<void> submitted, competing;
    auto borrower = std::async(std::launch::async, [&] {
        std::unique_lock lock(mutex);
        RenderChannel::Request request{command, false};
        return channel.submit(lock, request, [&] { submitted.set_value(); });
    });
    assert(submitted.get_future().wait_for(1s) == std::future_status::ready);
    auto next = std::async(std::launch::async, [&] {
        std::unique_lock lock(mutex);
        competing.set_value();
        RenderChannel::Request request{command, false};
        return channel.submit(lock, request, [] { assert(false); });
    });
    assert(competing.get_future().wait_for(1s) == std::future_status::ready);
    bool released = false;
    auto render = std::async(std::launch::async, [&] {
        std::unique_lock lock(mutex);
        if (committed) channel.complete(true);
        channel.retire(lock);
        return released;
    });
    assert(borrower.wait_for(1s) == std::future_status::ready && borrower.get() == committed);
    assert(next.wait_for(1s) == std::future_status::ready && !next.get());
    {
        std::unique_lock lock(mutex);
        RenderChannel::Request late{command, false};
        assert(!channel.submit(lock, late, [] { assert(false); }));
        assert(render.wait_for(0s) == std::future_status::timeout);
        released = true;
        channel.stop();
    }
    assert(render.wait_for(1s) == std::future_status::ready && render.get());
}

static void previewBindingRecovery() {
    OutputMasks outputs;
    constexpr auto composite = OutputMasks::compositeBit;
    constexpr auto main = OutputMasks::previewBit(2, false);
    constexpr auto second = OutputMasks::previewBit(2, true);
    assert(outputs.bind(composite) && outputs.bind(main) && outputs.bind(second));
    assert(!outputs.readyOutputs && outputs.previewMask() == 0b0100);
    outputs.presented(second);
    assert(outputs.readyOutputs == 0x80);  // A peer cannot mark the primary ready.
    outputs.presented(main);
    assert(!outputs.bind(main));  // Replacement rejected, old presentation preserved.
    assert(outputs.readyOutputs == 0x88);

    SurfaceRetry retry;
    auto now = SurfaceRetry::Clock::time_point{};
    for (int i = 0; i < 4; ++i) {
        outputs.lost(main, retry.failed(now));
        assert(outputs.readyOutputs == second);
        if (i < 3) assert(!outputs.bind(main));
        now += 500ms;
    }
    assert(outputs.boundOutputs == (composite | second));
    assert(outputs.bind(main) && outputs.readyOutputs == second);
    outputs.lost(second, false);
    assert(outputs.previewMask() == 0b0100 && !outputs.readyOutputs);
    outputs.presented(main);
    outputs.presented(composite);
    outputs.lost(main, false);
    assert(!outputs.previewMask() && outputs.readyOutputs == composite);
    outputs.lost(composite, false);
    assert(!outputs.hasComposite() && !outputs.readyOutputs);
    assert(outputs.bind(composite) && !outputs.readyOutputs);
}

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
    TimingWindow preview, composite;
    auto now = TimingWindow::Clock::time_point{};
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

static std::optional<std::pair<float, float>> sampleTriangle(
        const Quad& q, int a, int b, int c, float px, float py) {
    const float ax = q.position[2 * a], ay = q.position[2 * a + 1];
    const float bx = q.position[2 * b], by = q.position[2 * b + 1];
    const float cx = q.position[2 * c], cy = q.position[2 * c + 1];
    const float det = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy);
    if (std::abs(det) < 1e-7f) return std::nullopt;
    const float w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) / det;
    const float w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) / det;
    const float w2 = 1.f - w0 - w1;
    constexpr float kEps = -1e-5f;
    if (w0 < kEps || w1 < kEps || w2 < kEps) return std::nullopt;
    const float u = w0 * q.uv[2 * a] + w1 * q.uv[2 * b] + w2 * q.uv[2 * c];
    const float v = w0 * q.uv[2 * a + 1] + w1 * q.uv[2 * b + 1] + w2 * q.uv[2 * c + 1];
    return std::pair{u, v};
}

// Evaluates the GL_TRIANGLE_STRIP (0,1,2) + (1,2,3) at display NDC point (px, py).
static std::optional<std::pair<float, float>> sampleQuad(const Quad& q, float px, float py) {
    if (const auto hit = sampleTriangle(q, 0, 1, 2, px, py)) return hit;
    return sampleTriangle(q, 1, 2, 3, px, py);
}

static std::pair<float, float> rotateToDisplay(float vx, float vy, int display) {
    switch (degrees(display)) {
        case 90: return {vy, -vx};
        case 180: return {-vx, -vy};
        case 270: return {-vy, vx};
        default: return {vx, vy};
    }
}

static void expectSameSample(const std::optional<std::pair<float, float>>& a,
                             const std::optional<std::pair<float, float>>& b) {
    assert(a.has_value() == b.has_value());
    if (a) {
        assert(std::abs(a->first - b->first) < 1e-4f);
        assert(std::abs(a->second - b->second) < 1e-4f);
    }
}

static void uprightMirrorAndTransformIndependence() {
    // Side previews are upright; the recorded four-up mosaic keeps raw sensor orientation.
    expect(preview(0, {}, {}).uv, kImage);
    expect(preview(1, {}, {}).uv, kImage);
    expect(preview(2, {}, {}).uv, {1, 0, 1, 1, 0, 0, 0, 1});
    expect(preview(3, {}, {}).uv, {0, 1, 0, 0, 1, 1, 1, 0});
    expect(preview(2, {}, {}).position, kScreen);
    expect(preview(3, {}, {}).position, kScreen);
    expect(kComposite[2].uv, kImage);
    expect(kComposite[3].uv, kImage);

    // Mirroring happens in upright content space: left/right mirror swaps upright TL<->TR and BL<->BR
    // even on 270°/90° mounted side cameras, and never reverses vertex translation or clockwise rotation.
    const Correction unmirrored{1.5f, 0.75f, 0.125f, 0.25f, 90.f, false, false};
    const Correction mirroredH{1.5f, 0.75f, 0.125f, 0.25f, 90.f, true, false};
    const Correction mirroredV{1.5f, 0.75f, 0.125f, 0.25f, 90.f, false, true};
    const Correction mirroredHV{1.5f, 0.75f, 0.125f, 0.25f, 90.f, true, true};

    for (int slot = 0; slot < kCameraCount; ++slot) {
        const auto q0 = preview(slot, {}, unmirrored);
        const auto qH = preview(slot, {}, mirroredH);
        const auto qV = preview(slot, {}, mirroredV);
        const auto qHV = preview(slot, {}, mirroredHV);
        // Vertex positions are completely independent of mirrorH / mirrorV.
        expect(qH.position, q0.position);
        expect(qV.position, q0.position);
        expect(qHV.position, q0.position);
    }

    // Verify upright horizontal & vertical mirror on left side camera (slot 2, mount 270°):
    // Base upright UVs: TL=(1,0), TR=(1,1), BL=(0,0), BR=(0,1).
    expect(preview(2, {}, {1, 1, 0, 0, 0, true, false}).uv, {1, 1, 1, 0, 0, 1, 0, 0});
    expect(preview(2, {}, {1, 1, 0, 0, 0, false, true}).uv, {0, 0, 0, 1, 1, 0, 1, 1});

    // Verify intuitive upright transform directions on primary display (0°):
    // scale (2, 0.5) -> kScreen becomes TL=(-2, 0.5), TR=(2, 0.5), BL=(-2, -0.5), BR=(2, -0.5).
    // 90° clockwise rotation -> (ux, uy) = (sy, -sx):
    //   TL -> (0.5, 2), TR -> (0.5, -2), BL -> (-0.5, 2), BR -> (-0.5, -2).
    // translate (+0.125 right -> +0.25 X, +0.25 down -> -0.5 Y):
    //   TL -> (0.75, 1.5), TR -> (0.75, -2.5), BL -> (-0.25, 1.5), BR -> (-0.25, -2.5).
    const auto rotated = preview(0, {}, {2.f, .5f, .125f, .25f, 90.f, true, false});
    expect(rotated.position, {.75f, 1.5f, .75f, -2.5f, -.25f, 1.5f, -.25f, -2.5f});
    expect(rotated.uv, {1, 0, 0, 0, 1, 1, 0, 1});
}

static void crossDisplayVisualConsistency() {
    // At identity correction, a rotated display renders the exact same pixels as rotatedImage(mount + display).
    for (int slot = 0; slot < kCameraCount; ++slot) {
        constexpr std::array<int, kCameraCount> mount{0, 0, 270, 90};
        for (const int rot : {0, 90, 180, 270, -90}) {
            const auto q = preview(slot, {.rotation = rot}, {});
            const Quad ref{kScreen, rotatedImage(degrees(mount[slot] + rot))};
            for (const float y : {-.75f, -.25f, .25f, .75f}) {
                for (const float x : {-.75f, -.25f, .25f, .75f}) {
                    expectSameSample(sampleQuad(q, x, y), sampleQuad(ref, x, y));
                }
            }
        }
    }

    // Any Correction produces the exact same visual image on primary (0°) and rotated secondary
    // displays (90°, 180°, 270°, -90°) for every camera slot and mirror combination.
    const Correction cases[] = {
        {1.f, 1.f, .2f, -.15f, 0.f, false, false},
        {1.35f, .8f, -.12f, .18f, 23.5f, true, false},
        {.75f, 1.25f, .1f, .22f, -37.f, false, true},
        {1.6f, .9f, -.25f, -.1f, 125.f, true, true},
    };
    for (int slot = 0; slot < kCameraCount; ++slot) {
        for (const auto& c : cases) {
            const auto primary = preview(slot, {.rotation = 0}, c);
            for (const int displayRot : {90, 180, 270, -90}) {
                const auto secondary = preview(slot, {.rotation = displayRot}, c);
                for (int gy = -4; gy <= 4; ++gy) {
                    for (int gx = -4; gx <= 4; ++gx) {
                        // Avoid boundary points lying right on a rotated quad edge.
                        const float vx = gx * 0.21f;
                        const float vy = gy * 0.19f;
                        const auto [dx, dy] = rotateToDisplay(vx, vy, displayRot);
                        expectSameSample(sampleQuad(primary, vx, vy), sampleQuad(secondary, dx, dy));
                    }
                }
            }
        }
    }
}

static void encoderConfigRanking() {
    constexpr int kImplDefined = 0x22;  // AHARDWAREBUFFER_FORMAT_IMPLEMENTATION_DEFINED
    constexpr int kRgba8888 = 0x01;
    std::vector<EncoderConfigAttr> configs{
        // Shared RGBA8888 fallback with depth
        {.index = 0, .red = 8, .green = 8, .blue = 8, .alpha = 8, .depth = 16, .visualId = kRgba8888, .isSharedFallback = true},
        // MSAA config -> must be filtered out
        {.index = 1, .red = 8, .green = 8, .blue = 8, .alpha = 0, .samples = 4, .visualId = kImplDefined},
        // 16-bit RGB565 -> must be filtered out
        {.index = 2, .red = 5, .green = 6, .blue = 5, .alpha = 0, .bufferSize = 16},
        // Standard RGBA8888 forcing visualId=1 (Tier 3)
        {.index = 3, .red = 8, .green = 8, .blue = 8, .alpha = 8, .visualId = kRgba8888},
        // RGB888 with depth buffer (penalized behind zero-depth configs)
        {.index = 4, .red = 8, .green = 8, .blue = 8, .alpha = 0, .depth = 24, .visualId = kImplDefined},
        // RGB888 with mismatched visualId (Tier 1)
        {.index = 5, .red = 8, .green = 8, .blue = 8, .alpha = 0, .visualId = 0x02},
        // RGB888 preserving IMPLEMENTATION_DEFINED visualId (Tier 0)
        {.index = 6, .red = 8, .green = 8, .blue = 8, .alpha = 0, .visualId = kImplDefined},
        // YUV buffer config (Tier 0, preferred ahead of RGB Tier 0)
        {.index = 7, .colorBufferType = kEglYuvBufferExt, .bufferSize = 12, .visualId = kImplDefined},
    };
    rankEncoderConfigs(configs, kImplDefined);
    assert(configs.size() == 6);
    assert(configs[0].index == 7);  // YUV Tier 0 without depth
    assert(configs[1].index == 6);  // RGB888 matching IMPLEMENTATION_DEFINED Tier 0 without depth
    assert(configs[2].index == 5);  // RGB888 Tier 1 without depth
    assert(configs[3].index == 3);  // RGBA8888 Tier 3 without depth
    assert(configs[4].index == 4);  // RGB888 with depth
    assert(configs[5].index == 0);  // Shared RGBA8888 fallback with depth
}

static void lensSnapshotsRemainValidAcrossEdits() {
    Scene scene;
    for (int i = 0; i < kCameraCount; ++i) {
        scene.main[i] = {.enabled = true, .k1 = .12f * (i + 1), .zoom = 1.4f};
        scene.blindSpot[i] = scene.main[i];
    }
    const auto first = prepareLenses(scene, nullptr, true);
    assert(prepareLenses(scene, first, true) == first);
    FisheyeLutLayer expected;
    for (int i = 0; i < kCameraCount; ++i) {
        buildFisheyeLutLayer(LensUniforms::from(scene.main[i]), expected);
        assert(*first->layers[i] == expected);
        assert(first->layers[i] == first->layers[kCameraCount + i]);
    }
    scene.blindSpot[0].enabled = false;
    scene.main[1].zoom = 1.9f;
    const auto changed = prepareLenses(scene, first, true);
    assert(!changed->layers[kCameraCount] && first->layers[kCameraCount]);
    assert(changed->layers[1] != first->layers[1]);
    assert(changed->layers[1 + kCameraCount] == first->layers[1]);
    buildFisheyeLutLayer(LensUniforms::from(scene.main[1]), expected);
    assert(*changed->layers[1] == expected && *first->layers[1] != expected);
    const auto es2 = prepareLenses(scene, nullptr, false);
    assert(es2->profiles == changed->profiles);
    for (const auto& layer : es2->layers) assert(!layer);
}

int main() {
    static_assert(batchWidth(8, 0) == 1 && batchWidth(8, 2) == 1);
    static_assert(batchWidth(8, 4) == 2 && batchWidth(8, 32) == 4 && batchWidth(1, 8) == 1);
    lensSnapshotsRemainValidAcrossEdits();
    terminalRenderChannel(false);
    terminalRenderChannel(true);
    previewBindingRecovery();
    previewIsolation();
    boundedSurfaceRecovery();
    swapPercentiles();
    uprightMirrorAndTransformIndependence();
    crossDisplayVisualConsistency();
    encoderConfigRanking();

    // A bitmap's origin is the top-left of the encoded image, not the GL bottom-left.
    const auto quad = watermark(160, 180, 320, 90, 1280, 720);
    expect(quad.position, {-.75f, .5f, -.25f, .5f, -.75f, .25f, -.25f, .25f});
    expect(quad.uv, {0, 0, 1, 0, 0, 1, 1, 1});

    // Timestamp watermark ("YYYY年MM月DD日 HH:MM:SS") emits 19 visible glyphs (114 vertices)
    // and never overflows the VBO vertex array.
    WatermarkLayout wmLayout{
        .canvasWidth = 1920,
        .canvasHeight = 1536,
        .cellHeight = 48.f,
        .spaceAdvance = 12.f,
        .padX = 2.f,
        .originX = 24.f,
        .originY = 24.f,
    };
    for (int i = 0; i < kWatermarkGlyphCount; ++i) {
        wmLayout.glyphs[i] = {
            static_cast<float>(i) / static_cast<float>(kWatermarkGlyphCount),
            static_cast<float>(i + 1) / static_cast<float>(kWatermarkGlyphCount),
            20.f,
        };
    }
    std::array<InterleavedVertex, kWatermarkMaxVertices> wmVerts{};
    const std::size_t wmCount = buildWatermarkVertices(wmLayout, 2026, 12, 15, 17, 48, 59, wmVerts);
    assert(wmCount == kWatermarkMaxVertices);
    assert(wmCount == 19 * 6);
    // First glyph is '2' (index 2), last glyph is '9' (index 9).
    assert(std::abs(wmVerts[0].u - wmLayout.glyphs[2].u0) < 1e-6f);
    assert(std::abs(wmVerts[wmCount - 1].u - wmLayout.glyphs[9].u1) < 1e-6f);
    // Last vertex x matches penX = originX + 19*20 + 12 (space) + padX.
    const float expectedRight = (24.f + 19.f * 20.f + 12.f + 2.f) * (2.f / 1920.f) - 1.f;
    assert(std::abs(wmVerts[wmCount - 1].x - expectedRight) < 1e-5f);
    // Invalid canvas dimensions produce zero vertices.
    WatermarkLayout invalidWm = wmLayout;
    invalidWm.canvasWidth = 0;
    assert(buildWatermarkVertices(invalidWm, 2026, 12, 15, 17, 48, 59, wmVerts) == 0);

    // Encoder EGLConfig ranking prefers no-alpha + native visual/YUV without depth/MSAA,
    // while retaining RGBA8888 and the shared preview config as safe fallbacks.
    constexpr int kImplDefined = 0x22;
    std::vector<EncoderConfigAttr> configs{
        {.index = 0, .red = 5, .green = 6, .blue = 5, .alpha = 0, .bufferSize = 16, .visualId = 4},
        {.index = 1, .red = 10, .green = 10, .blue = 10, .alpha = 2, .bufferSize = 32, .visualId = 43},
        {.index = 2, .red = 8, .green = 8, .blue = 8, .alpha = 0, .samples = 4, .bufferSize = 24, .visualId = kImplDefined},
        {.index = 3, .red = 8, .green = 8, .blue = 8, .alpha = 8, .bufferSize = 32, .visualId = 1, .isSharedFallback = true},
        {.index = 4, .red = 8, .green = 8, .blue = 8, .alpha = 0, .depth = 24, .stencil = 8, .bufferSize = 24, .visualId = kImplDefined},
        {.index = 5, .red = 8, .green = 8, .blue = 8, .alpha = 0, .bufferSize = 24, .visualId = 2},
        {.index = 6, .red = 8, .green = 8, .blue = 8, .alpha = 0, .bufferSize = 24, .visualId = kImplDefined},
        {.index = 7, .colorBufferType = kEglYuvBufferExt, .bufferSize = 12, .visualId = 0x23},
    };
    rankEncoderConfigs(configs, kImplDefined);
    assert(configs.size() == 5);
    assert(configs[0].index == 7);
    assert(configs[1].index == 6);
    assert(configs[2].index == 5);
    assert(configs[3].index == 3);
    assert(configs[4].index == 4);

    // IEEE-754 binary32 <-> binary16 conversion preserves zero, sign, normals, and subnormals.
    assert(halfToFloat(floatToHalf(0.f)) == 0.f);
    assert(std::signbit(halfToFloat(floatToHalf(-0.f))));
    assert(halfToFloat(floatToHalf(1.f)) == 1.f);
    assert(halfToFloat(floatToHalf(-0.5f)) == -0.5f);
    assert(halfToFloat(floatToHalf(65504.f)) == 65504.f);
    const float smallestSubnormal = std::ldexp(1.f, -24);
    assert(halfToFloat(floatToHalf(smallestSubnormal)) == smallestSubnormal);
    assert(halfToFloat(floatToHalf(std::ldexp(1.f, -25))) == 0.f);

    // 128x128 RG16F displacement LUT matches exact 8th-order polynomial within < 0.12 px
    // across 1920x1536 for both default and AVM_960 presets, and never overflows at zoom=0.1.
    const Lens presets[] = {
        {.enabled = true, .k1 = 0.82f, .k2 = 0.22f, .zoom = 1.42f},
        {.enabled = true,
         .k1 = 0.147177f, .k2 = -0.0687642f, .k3 = 0.0210056f, .k4 = -0.00258953f,
         .zoom = 1.65f,
         .centerX = 959.241943f / 1920.f, .centerY = 765.424133f / 1536.f,
         .fx = 444.355f, .fy = 444.942f,
         .sourceWidth = 1920.f, .sourceHeight = 1536.f},
    };
    FisheyeLutLayer layer{};
    for (const auto& lens : presets) {
        const auto uniforms = LensUniforms::from(lens);
        buildFisheyeLutLayer(uniforms, layer);
        for (int gy = 0; gy <= 160; ++gy) {
            const float v = static_cast<float>(gy) / 160.f;
            for (int gx = 0; gx <= 200; ++gx) {
                const float u = static_cast<float>(gx) / 200.f;
                const auto [exactX, exactY] = evaluateFisheyeUv(uniforms, u, v);
                const auto [lutX, lutY] = sampleFisheyeLutUv(layer, u, v);
                assert(std::isfinite(lutX) && std::isfinite(lutY));
                if (exactX >= 0.0 && exactX <= 1.0 && exactY >= 0.0 && exactY <= 1.0) {
                    const double errPxX = std::abs(static_cast<double>(lutX) - exactX) * 1920.0;
                    const double errPxY = std::abs(static_cast<double>(lutY) - exactY) * 1536.0;
                    assert(errPxX < 0.12 && errPxY < 0.12);
                }
            }
        }
    }
    const Lens extreme{
        .enabled = true,
        .k1 = 0.15f, .k2 = -0.07f, .k3 = 0.021f, .k4 = -0.0026f,
        .zoom = 0.1f, .fx = 444.f, .fy = 444.f,
    };
    buildFisheyeLutLayer(LensUniforms::from(extreme), layer);
    for (const uint16_t h : layer) assert(std::isfinite(halfToFloat(h)));
    const auto [cornerX, cornerY] = sampleFisheyeLutUv(layer, 1.f, 1.f);
    assert(std::isfinite(cornerX) && std::isfinite(cornerY));
    assert(cornerX < 0.f || cornerX > 1.f || cornerY < 0.f || cornerY > 1.f);

    // HardwareBufferCache reuses steady-state BufferQueue slots, ignores failed creations,
    // evicts LRU slots, and keeps evicted/cleared handles alive while held by encoder frames.
    int alive = 0;
    struct FakeEglImage {
        int* counter;
        int token;
        FakeEglImage(int* c, int t) : counter(c), token(t) { ++(*counter); }
        ~FakeEglImage() { --(*counter); }
    };
    HardwareBufferCache<std::shared_ptr<FakeEglImage>, 4> cache;
    int dummyBuffers[5]{};
    auto failed = cache.findOrCreate(&dummyBuffers[0], []() -> std::shared_ptr<FakeEglImage> { return nullptr; });
    assert(!failed && cache.hits() == 0 && cache.misses() == 0);
    for (int i = 0; i < 4; ++i) {
        auto slot = cache.findOrCreate(&dummyBuffers[i], [&] {
            return std::make_shared<FakeEglImage>(&alive, 100 + i);
        });
        assert(slot && slot->token == 100 + i);
    }
    assert(alive == 4 && cache.misses() == 4 && cache.hits() == 0);
    auto inFlightOnEncoder = cache.findOrCreate(&dummyBuffers[0], [&] {
        return std::make_shared<FakeEglImage>(&alive, 999);
    });
    for (int i = 1; i < 4; ++i) {
        auto hit = cache.findOrCreate(&dummyBuffers[i], [&] {
            return std::make_shared<FakeEglImage>(&alive, 999);
        });
        assert(hit && hit->token == 100 + i);
    }
    assert(cache.hits() == 4 && cache.misses() == 4);
    auto slot4 = cache.findOrCreate(&dummyBuffers[4], [&] {
        return std::make_shared<FakeEglImage>(&alive, 104);
    });
    assert(slot4 && slot4->token == 104 && alive == 5);
    inFlightOnEncoder.reset();
    assert(alive == 4);
    slot4.reset();
    cache.clear();
    assert(alive == 0);
}
