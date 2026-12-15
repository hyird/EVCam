#pragma once

#include "renderer.h"

#include <cmath>
#include <utility>

namespace evcam::geometry {

// Triangle strip: top left, top right, bottom left, bottom right.
using Corners = std::array<float, 8>;
struct Quad {
    Corners position;
    Corners uv;
};

constexpr Corners rectangle(float left, float top, float right, float bottom) {
    return {left, top, right, top, left, bottom, right, bottom};
}

constexpr Corners kScreen = rectangle(-1, 1, 1, -1);
constexpr Corners kImage = rectangle(0, 0, 1, 1);
// Camera buffers and Android bitmaps start at the top. FBO textures start at the bottom.
constexpr Quad kBlit{kScreen, rectangle(0, 1, 1, 0)};
// The recorded mosaic uses the raw sensor orientations. Side rotation is preview-only.
constexpr std::array<Quad, kCameraCount> kComposite{{
    {rectangle(-1, 1, 0, 0), kImage}, {rectangle(0, 1, 1, 0), kImage},
    {rectangle(-1, 0, 0, -1), kImage}, {rectangle(0, 0, 1, -1), kImage},
}};

inline Quad watermark(int x, int y, int width, int height, int canvasWidth, int canvasHeight) {
    const float dx = 2.f / canvasWidth;
    const float dy = 2.f / canvasHeight;
    const float left = x * dx - 1;
    const float top = 1 - y * dy;
    return {rectangle(left, top, left + width * dx, top - height * dy), kImage};
}

constexpr int degrees(int angle) {
    return (angle % 360 + 360) % 360;
}

constexpr Corners rotatedImage(int angle) {
    switch (angle) {
        case 90: return {0, 1, 0, 0, 1, 1, 1, 0};
        case 180: return rectangle(1, 1, 0, 0);
        case 270: return {1, 0, 1, 1, 0, 0, 0, 1};
        default: return kImage;
    }
}

inline Quad preview(int slot, PreviewOptions options, Correction c) {
    // 1. Rotate sensor UVs by camera mount orientation (front, rear, left, right) into upright space.
    constexpr std::array<int, kCameraCount> mount{0, 0, 270, 90};
    Corners uv = rotatedImage(mount[slot]);

    // 2. Mirror in upright content space (strip order: TL=0, TR=2, BL=4, BR=6).
    if (c.mirrorH) {
        std::swap(uv[0], uv[2]);
        std::swap(uv[1], uv[3]);
        std::swap(uv[4], uv[6]);
        std::swap(uv[5], uv[7]);
    }
    if (c.mirrorV) {
        std::swap(uv[0], uv[4]);
        std::swap(uv[1], uv[5]);
        std::swap(uv[2], uv[6]);
        std::swap(uv[3], uv[7]);
    }

    // 3. Transform upright screen vertices: scale -> clockwise rotation -> translation (+X right, +Y down).
    const float angle = c.rotation * (3.14159265358979323846f / 180.f);
    const float cosine = std::cos(angle);
    const float sine = std::sin(angle);
    const int display = degrees(options.rotation);

    Corners position{};
    for (int i = 0; i < 8; i += 2) {
        const float sx = kScreen[i] * c.scaleX;
        const float sy = kScreen[i + 1] * c.scaleY;
        const float ux = sx * cosine + sy * sine + 2.f * c.translateX;
        const float uy = -sx * sine + sy * cosine - 2.f * c.translateY;
        // 4. Rotate upright coordinates into the physical display orientation.
        switch (display) {
            case 90:
                position[i] = uy;
                position[i + 1] = -ux;
                break;
            case 180:
                position[i] = -ux;
                position[i + 1] = -uy;
                break;
            case 270:
                position[i] = -uy;
                position[i + 1] = ux;
                break;
            default:
                position[i] = ux;
                position[i + 1] = uy;
                break;
        }
    }
    return {position, uv};
}

}  // namespace evcam::geometry
