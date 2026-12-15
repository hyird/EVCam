#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <vector>

namespace evcam {

inline constexpr int kEglRgbBuffer = 0x308E;
inline constexpr int kEglYuvBufferExt = 0x3300;

struct EncoderConfigAttr {
    int index = 0;
    int colorBufferType = kEglRgbBuffer;
    int red = 0, green = 0, blue = 0, alpha = 0;
    int depth = 0, stencil = 0, samples = 0;
    int bufferSize = 0;
    int visualId = 0;
    bool isSharedFallback = false;

    bool matchesNativeFormat(int windowFormat) const {
        return visualId == 0 || (windowFormat > 0 && visualId == windowFormat);
    }

    // Tier 0: native visual / YUV buffer without an alpha override.
    // Tier 1: 8-bit RGB888 / RGBX8888 (alpha == 0)
    // Tier 2: RGBA8888 with native visual match
    // Tier 3: standard RGBA8888 / shared preview config fallback
    int tier(int windowFormat) const {
        if (colorBufferType == kEglYuvBufferExt) return 0;
        if (alpha == 0) return matchesNativeFormat(windowFormat) ? 0 : 1;
        return matchesNativeFormat(windowFormat) ? 2 : 3;
    }
};

inline bool eligibleEncoderConfig(const EncoderConfigAttr& c) {
    if (c.isSharedFallback) return true;
    if (c.samples > 0) return false;
    if (c.colorBufferType == kEglYuvBufferExt) return c.bufferSize >= 12 && c.bufferSize <= 24;
    if (c.colorBufferType == kEglRgbBuffer) {
        return c.red == 8 && c.green == 8 && c.blue == 8 && (c.alpha == 0 || c.alpha == 8);
    }
    return false;
}

inline void rankEncoderConfigs(std::vector<EncoderConfigAttr>& candidates, int windowFormat) {
    std::erase_if(candidates, [](const EncoderConfigAttr& c) { return !eligibleEncoderConfig(c); });
    std::stable_sort(candidates.begin(), candidates.end(), [windowFormat](const auto& a, const auto& b) {
        const bool aExtra = (a.depth > 0 || a.stencil > 0);
        const bool bExtra = (b.depth > 0 || b.stencil > 0);
        if (aExtra != bExtra) return !aExtra;
        const int aTier = a.tier(windowFormat);
        const int bTier = b.tier(windowFormat);
        if (aTier != bTier) return aTier < bTier;
        const bool aYuv = a.colorBufferType == kEglYuvBufferExt;
        const bool bYuv = b.colorBufferType == kEglYuvBufferExt;
        if (aYuv != bYuv) return aYuv;
        const bool aExact = windowFormat > 0 && a.visualId == windowFormat;
        const bool bExact = windowFormat > 0 && b.visualId == windowFormat;
        if (aExact != bExact) return aExact;
        const int aAux = a.depth + a.stencil;
        const int bAux = b.depth + b.stencil;
        if (aAux != bAux) return aAux < bAux;
        return a.index < b.index;
    });
}

// Only optional previews use this gate. No timer: the first new arrival
// beyond the cooldown probes the consumer, and one fast swap restores it.
class PreviewBackoff {
public:
    using Clock = std::chrono::steady_clock;
    enum class Transition { None, Entered, Extended, Recovered };

    bool admit(Clock::time_point now, bool redraw, bool online) {
        if (!online) {
            *this = {};
            return true;
        }
        return redraw || now >= probe_;
    }

    Transition presented(Clock::time_point end, Clock::duration elapsed) {
        using namespace std::chrono_literals;
        if (elapsed < 16ms) {
            const bool wasBackingOff = delay_.count() > 0;
            if (slow_) *this = {};
            return wasBackingOff ? Transition::Recovered : Transition::None;
        }
        if (slow_ < 3) ++slow_;
        if (slow_ < 3) return Transition::None;
        const bool entered = delay_.count() == 0;
        delay_ = std::min(500ms, std::max(64ms, delay_ * 2));
        probe_ = end + delay_;
        return entered ? Transition::Entered : Transition::Extended;
    }

    int64_t delayMs() const { return delay_.count(); }

private:
    int slow_ = 0;
    std::chrono::milliseconds delay_{};
    Clock::time_point probe_{};
};

// A new EGLSurface is not proof of recovery: it may fail on first use.
// Retry only on render requests, never from a loop or a scheduled wakeup.
class SurfaceRetry {
public:
    using Clock = std::chrono::steady_clock;

    bool failed(Clock::time_point now) {
        using namespace std::chrono_literals;
        constexpr std::array delays{0ms, 100ms, 500ms};
        if (failures_ == delays.size()) return false;
        next_ = now + delays[failures_++];
        return true;
    }

    bool ready(Clock::time_point now) const { return now >= next_; }
    void presented() { failures_ = 0; }

private:
    unsigned failures_ = 0;
    Clock::time_point next_{};
};

}  // namespace evcam
