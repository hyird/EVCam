#pragma once

#include "renderer.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <utility>

namespace evcam {

struct InterleavedVertex {
    float x, y, u, v;
};

namespace geometry {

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

constexpr int kWatermarkGlyphCount = 14;
// Visible characters in "YYYY年MM月DD日 HH:MM:SS" (20 chars minus 1 space).
constexpr int kWatermarkVisibleChars = 19;
constexpr int kWatermarkMaxVertices = kWatermarkVisibleChars * 6;

struct WatermarkGlyph {
    float u0 = 0, u1 = 0, advance = 0;
};

struct WatermarkLayout {
    int canvasWidth = 0;
    int canvasHeight = 0;
    float cellHeight = 0;
    float spaceAdvance = 0;
    float padX = 0;
    float originX = 0;
    float originY = 0;
    std::array<WatermarkGlyph, kWatermarkGlyphCount> glyphs{};
};

inline std::size_t buildWatermarkVertices(
        const WatermarkLayout& layout,
        int year, int mon, int day, int hour, int min, int sec,
        std::array<InterleavedVertex, kWatermarkMaxVertices>& vertices) {
    if (layout.canvasWidth <= 0 || layout.canvasHeight <= 0) return 0;
    year = std::clamp(year, 0, 9999);
    mon = std::clamp(mon, 1, 12);
    day = std::clamp(day, 1, 31);
    hour = std::clamp(hour, 0, 23);
    min = std::clamp(min, 0, 59);
    sec = std::clamp(sec, 0, 59);

    // Glyph indices: 0..9 digits, 10 '年', 11 '月', 12 '日', 13 ':' and -1 for space.
    const int sequence[20] = {
        (year / 1000) % 10, (year / 100) % 10, (year / 10) % 10, year % 10, 10,
        (mon / 10) % 10, mon % 10, 11,
        (day / 10) % 10, day % 10, 12,
        -1,
        (hour / 10) % 10, hour % 10, 13,
        (min / 10) % 10, min % 10, 13,
        (sec / 10) % 10, sec % 10,
    };

    const float dx = 2.f / static_cast<float>(layout.canvasWidth);
    const float dy = 2.f / static_cast<float>(layout.canvasHeight);
    float penX = layout.originX;
    const float top = 1.f - layout.originY * dy;
    const float bottom = top - layout.cellHeight * dy;

    std::size_t out = 0;
    for (const int glyphIndex : sequence) {
        if (glyphIndex < 0) {
            penX += layout.spaceAdvance;
            continue;
        }
        if (glyphIndex >= kWatermarkGlyphCount || out + 6 > vertices.size()) break;
        const auto& g = layout.glyphs[glyphIndex];
        const float left = (penX - layout.padX) * dx - 1.f;
        const float right = (penX + g.advance + layout.padX) * dx - 1.f;
        vertices[out++] = {left, top, g.u0, 0.f};
        vertices[out++] = {right, top, g.u1, 0.f};
        vertices[out++] = {left, bottom, g.u0, 1.f};
        vertices[out++] = {right, top, g.u1, 0.f};
        vertices[out++] = {left, bottom, g.u0, 1.f};
        vertices[out++] = {right, bottom, g.u1, 1.f};
        penX += g.advance;
    }
    return out;
}

}  // namespace geometry
}  // namespace evcam
