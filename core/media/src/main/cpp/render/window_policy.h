#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <optional>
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

    // Tier 0: native visual / YUV buffer without alpha override (preserves IMPLEMENTATION_DEFINED -> NV12/AFBC)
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

// Owned by one output on the render thread. Select exact nearest ranks in
// place only at reporting time; a busy output cannot crowd out another one.
class SwapTiming {
public:
    using Clock = std::chrono::steady_clock;
    struct Report {
        unsigned count, skips;
        int64_t p95Us, p99Us, maxUs;
    };

    void skip() { ++skips_; }

    std::optional<Report> record(Clock::time_point end, Clock::duration elapsed) {
        if (!count_) due_ = end + std::chrono::seconds(10);
        const int64_t us = std::chrono::duration_cast<std::chrono::microseconds>(elapsed).count();
        samples_[count_++] = us;
        maxUs_ = std::max(maxUs_, us);
        if (count_ < samples_.size() && end < due_) return std::nullopt;

        const auto first = samples_.begin(), last = first + count_;
        const auto p95 = first + (count_ * 95 - 1) / 100;
        const auto p99 = first + (count_ * 99 - 1) / 100;
        std::nth_element(first, p95, last);
        if (p99 != p95) std::nth_element(p95 + 1, p99, last);
        Report report{count_, skips_, *p95, *p99, maxUs_};
        count_ = skips_ = 0;
        maxUs_ = 0;
        return report;
    }

private:
    std::array<int64_t, 1024> samples_{};
    Clock::time_point due_{};
    unsigned count_ = 0, skips_ = 0;
    int64_t maxUs_ = 0;
};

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
