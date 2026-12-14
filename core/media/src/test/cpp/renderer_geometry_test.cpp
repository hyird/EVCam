#include "render/renderer_geometry.h"

#include <cassert>
#include <cmath>

using namespace evcam;
using namespace evcam::geometry;

static void expect(const Corners& actual, const Corners& expected) {
    for (int i = 0; i < 8; ++i) assert(std::abs(actual[i] - expected[i]) < 1e-5f);
}

int main() {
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
