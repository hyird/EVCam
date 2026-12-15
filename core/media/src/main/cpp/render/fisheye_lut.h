#pragma once

#include "renderer.h"

#include <algorithm>
#include <array>
#include <bit>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <utility>

namespace evcam {

// Slots 0..3: main/recording cameras; 4..7: blind-spot cameras; 8: identity blit.
constexpr int kActiveLensSlots = 2 * kCameraCount;
constexpr int kIdentityLensSlot = kActiveLensSlots;
constexpr int kLensSlotCount = kIdentityLensSlot + 1;

// 128x128 RG16F displacement LUT per active lens slot (64 KiB/layer, < 0.05 px error at 1920x1536).
constexpr int kFisheyeLutSize = 128;
constexpr std::size_t kFisheyeLutLayerHalfCount =
    static_cast<std::size_t>(kFisheyeLutSize) * kFisheyeLutSize * 2;
constexpr double kFisheyeLutClampDelta = 8.0;

struct LensUniforms {
    float inverseZoom = 0.f;
    float distortion[4]{};
    float lens[4]{};

    static LensUniforms from(const Lens& source) noexcept {
        if (!source.enabled) return {};
        const float zoom = source.zoom > .01f ? source.zoom : 1.f;
        const float fx = source.fx > 1.f ? source.fx : 1920.f;
        const float fy = source.fy > 1.f ? source.fy : 1536.f;
        const float width = source.sourceWidth > 1.f ? source.sourceWidth : 1920.f;
        const float height = source.sourceHeight > 1.f ? source.sourceHeight : 1536.f;
        return {1.f / zoom,
                {source.k1, source.k2, source.k3, source.k4},
                {source.centerX, source.centerY, width / fx, height / fy}};
    }

    bool operator==(const LensUniforms& other) const noexcept {
        if (inverseZoom != other.inverseZoom) return false;
        for (int i = 0; i < 4; ++i) {
            if (distortion[i] != other.distortion[i] || lens[i] != other.lens[i]) return false;
        }
        return true;
    }
};

using LensTable = std::array<LensUniforms, kLensSlotCount>;
using FisheyeLutLayer = std::array<uint16_t, kFisheyeLutLayerHalfCount>;

// Portable IEEE-754 binary32 -> binary16 round-to-nearest-even conversion.
inline uint16_t floatToHalf(float value) noexcept {
    const uint32_t bits = std::bit_cast<uint32_t>(value);
    const uint32_t sign = (bits >> 16) & 0x8000u;
    const uint32_t absBits = bits & 0x7fff'ffffu;
    if (absBits > 0x7f80'0000u) return static_cast<uint16_t>(sign | 0x7e00u);
    if (absBits >= 0x477f'f000u) return static_cast<uint16_t>(sign | 0x7c00u);
    if (absBits < 0x3880'0000u) {
        if (absBits <= 0x3300'0000u) return static_cast<uint16_t>(sign);
        const uint32_t exp = absBits >> 23;
        const uint32_t mantissa = (absBits & 0x007f'ffffu) | 0x0080'0000u;
        const uint32_t shift = 126u - exp;
        const uint32_t halfBit = 1u << (shift - 1u);
        const uint32_t rounded =
            (mantissa + halfBit - 1u + ((mantissa >> shift) & 1u)) >> shift;
        return static_cast<uint16_t>(sign | rounded);
    }
    const uint32_t rebiased = absBits - 0x3800'0000u;
    const uint32_t rounded = rebiased + 0x0000'0fffu + ((rebiased >> 13) & 1u);
    return static_cast<uint16_t>(sign | (rounded >> 13));
}

inline float halfToFloat(uint16_t h) noexcept {
    const uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
    const uint32_t exp = (h >> 10) & 0x1fu;
    const uint32_t mant = h & 0x03ffu;
    if (exp == 0) {
        if (mant == 0) return std::bit_cast<float>(sign);
        uint32_t m = mant;
        uint32_t e = 113u;
        while ((m & 0x0400u) == 0) {
            m <<= 1;
            --e;
        }
        m &= 0x03ffu;
        return std::bit_cast<float>(sign | (e << 23) | (m << 13));
    }
    if (exp == 31u) return std::bit_cast<float>(sign | 0x7f80'0000u | (mant << 13));
    return std::bit_cast<float>(sign | ((exp + 112u) << 23) | (mant << 13));
}

inline std::pair<double, double> evaluateFisheyeUv(const LensUniforms& p, double u, double v) noexcept {
    if (p.inverseZoom <= 0.f) return {u, v};
    const double cx = p.lens[0], cy = p.lens[1];
    const double sx = p.lens[2], sy = p.lens[3];
    const double invZoom = p.inverseZoom;
    const double dx = (u - cx) * invZoom;
    const double dy = (v - cy) * invZoom;
    const double coordX = dx * sx;
    const double coordY = dy * sy;
    const double r2 = coordX * coordX + coordY * coordY;
    const double scale =
        1.0 + r2 * (static_cast<double>(p.distortion[0]) +
                    r2 * (static_cast<double>(p.distortion[1]) +
                          r2 * (static_cast<double>(p.distortion[2]) +
                                r2 * static_cast<double>(p.distortion[3]))));
    return {cx + dx * scale, cy + dy * scale};
}

// Stores smooth unclamped displacement (p - uv) bounded to [-8, 8] so hardware GL_LINEAR
// interpolation stays exact across the [0, 1] visibility edge without fp16 Inf/NaN overflow.
inline void buildFisheyeLutLayer(const LensUniforms& profile, FisheyeLutLayer& out) noexcept {
    constexpr double kInvMax = 1.0 / static_cast<double>(kFisheyeLutSize - 1);
    std::size_t cursor = 0;
    for (int iy = 0; iy < kFisheyeLutSize; ++iy) {
        const double v = static_cast<double>(iy) * kInvMax;
        for (int ix = 0; ix < kFisheyeLutSize; ++ix) {
            const double u = static_cast<double>(ix) * kInvMax;
            const auto [px, py] = evaluateFisheyeUv(profile, u, v);
            const double du = std::clamp(px - u, -kFisheyeLutClampDelta, kFisheyeLutClampDelta);
            const double dv = std::clamp(py - v, -kFisheyeLutClampDelta, kFisheyeLutClampDelta);
            out[cursor++] = floatToHalf(static_cast<float>(du));
            out[cursor++] = floatToHalf(static_cast<float>(dv));
        }
    }
}

// Mirrors GLES 3.0 GL_LINEAR + GL_CLAMP_TO_EDGE sampling with half-texel alignment:
// lutUV = uv * ((N - 1) / N) + (0.5 / N).
inline std::pair<float, float> sampleFisheyeLutUv(const FisheyeLutLayer& layer, float u, float v) noexcept {
    const float gx = std::clamp(u, 0.f, 1.f) * static_cast<float>(kFisheyeLutSize - 1);
    const float gy = std::clamp(v, 0.f, 1.f) * static_cast<float>(kFisheyeLutSize - 1);
    const int x0 = std::clamp(static_cast<int>(gx), 0, kFisheyeLutSize - 1);
    const int y0 = std::clamp(static_cast<int>(gy), 0, kFisheyeLutSize - 1);
    const int x1 = std::min(x0 + 1, kFisheyeLutSize - 1);
    const int y1 = std::min(y0 + 1, kFisheyeLutSize - 1);
    const float tx = gx - static_cast<float>(x0);
    const float ty = gy - static_cast<float>(y0);

    const auto load = [&](int x, int y) -> std::pair<float, float> {
        const std::size_t idx = (static_cast<std::size_t>(y) * kFisheyeLutSize + x) * 2;
        return {halfToFloat(layer[idx]), halfToFloat(layer[idx + 1])};
    };
    const auto [du00, dv00] = load(x0, y0);
    const auto [du10, dv10] = load(x1, y0);
    const auto [du01, dv01] = load(x0, y1);
    const auto [du11, dv11] = load(x1, y1);

    const float du0 = du00 + (du10 - du00) * tx;
    const float du1 = du01 + (du11 - du01) * tx;
    const float dv0 = dv00 + (dv10 - dv00) * tx;
    const float dv1 = dv01 + (dv11 - dv01) * tx;
    return {u + (du0 + (du1 - du0) * ty), v + (dv0 + (dv1 - dv0) * ty)};
}

// Fixed-capacity, zero-allocation LRU cache keyed by AHardwareBuffer* per AImageReader session.
// Capacity 16 covers an 8-slot AImageReader BufferQueue plus producer/consumer slack.
template <typename Value, std::size_t Capacity = 16>
class HardwareBufferCache {
public:
    static_assert(Capacity > 0);

    template <typename Factory>
    Value findOrCreate(const void* key, Factory&& create) {
        if (!key) return Value{};
        std::size_t target = 0;
        bool hasEmpty = false;
        uint64_t oldestTick = UINT64_MAX;
        for (std::size_t i = 0; i < Capacity; ++i) {
            auto& entry = entries_[i];
            if (entry.value && entry.key == key) {
                entry.lastUsed = ++tick_;
                ++hits_;
                return entry.value;
            }
            if (!entry.value) {
                if (!hasEmpty) {
                    target = i;
                    hasEmpty = true;
                }
            } else if (!hasEmpty && entry.lastUsed < oldestTick) {
                oldestTick = entry.lastUsed;
                target = i;
            }
        }
        Value created = create();
        if (!created) return Value{};
        ++misses_;
        entries_[target] = Entry{key, ++tick_, created};
        return created;
    }

    void clear() noexcept {
        entries_ = {};
        tick_ = hits_ = misses_ = 0;
    }

    uint64_t hits() const noexcept { return hits_; }
    uint64_t misses() const noexcept { return misses_; }

private:
    struct Entry {
        const void* key = nullptr;
        uint64_t lastUsed = 0;
        Value value{};
    };

    std::array<Entry, Capacity> entries_{};
    uint64_t tick_ = 0, hits_ = 0, misses_ = 0;
};

}  // namespace evcam
