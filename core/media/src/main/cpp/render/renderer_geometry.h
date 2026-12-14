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
    // Slot order is front, rear, left, right. Apply the mount rotation exactly once.
    constexpr std::array<int, kCameraCount> mount{0, 0, 270, 90};
    const int display = degrees(options.rotation);
    Quad result{kScreen, rotatedImage(degrees(mount[slot] + display))};

    // The primary overlay mirrors its vertices *after* translation and rotation.
    // The secondary display mirrors UVs instead, so compensate in screen space first.
    if (c.mirrorH) c.translateX = -c.translateX;
    if (c.mirrorV) c.translateY = -c.translateY;
    if (c.mirrorH != c.mirrorV) c.rotation = -c.rotation;

    if (display == 90 || display == 180 || display == 270) {
        if (display != 180) std::swap(c.translateX, c.translateY);
        if (display != 90) c.translateX = -c.translateX;
        if (display != 270) c.translateY = -c.translateY;
        c.rotation = -c.rotation;
        std::swap(c.mirrorH, c.mirrorV);
    }

    const float angle = c.rotation * (3.14159265f / 180.f);
    const float cosine = std::cos(angle);
    const float sine = std::sin(angle);
    for (int i = 0; i < 8; i += 2) {
        const float x = kScreen[i] * c.scaleX;
        const float y = kScreen[i + 1] * c.scaleY;
        result.position[i] = x * cosine - y * sine + 2 * c.translateX;
        result.position[i + 1] = x * sine + y * cosine - 2 * c.translateY;
        if (c.mirrorH) result.uv[i] = 1 - result.uv[i];
        if (c.mirrorV) result.uv[i + 1] = 1 - result.uv[i + 1];
    }
    return result;
}

}  // namespace evcam::geometry
