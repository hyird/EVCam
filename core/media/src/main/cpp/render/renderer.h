#pragma once

#include "media_time.h"

#include <array>
#include <chrono>
#include <cstdint>
#include <memory>
#include <optional>

struct ANativeWindow;

namespace evcam {

constexpr int kCameraCount = 4;

// A bit belongs to one window until detach. Surface loss invalidates the
// presentation, but a bounded recovery may still own the same window.
struct OutputMasks {
    static constexpr unsigned compositeBit = 1u;
    static constexpr unsigned previewBit(int slot, bool secondary) {
        return 1u << (1 + slot + (secondary ? kCameraCount : 0));
    }

    unsigned boundOutputs = 0, readyOutputs = 0;

    bool bind(unsigned bit) {
        if (boundOutputs & bit) return false;
        boundOutputs |= bit;
        return true;
    }
    void presented(unsigned bit) { readyOutputs |= bit; }
    void lost(unsigned bit, bool retrying) {
        readyOutputs &= ~bit;
        if (!retrying) boundOutputs &= ~bit;
    }

    bool hasComposite() const { return (boundOutputs & compositeBit) != 0; }
    unsigned previewMask() const {
        const unsigned cameras = boundOutputs >> 1;
        return (cameras | (cameras >> kCameraCount)) & ((1u << kCameraCount) - 1);
    }
};

struct Lens {
    bool enabled = false;
    float k1 = 0, k2 = 0, k3 = 0, k4 = 0;
    float zoom = 1, centerX = .5f, centerY = .5f;
    float fx = 1920, fy = 1536, sourceWidth = 1920, sourceHeight = 1536;
};

struct Scene {
    std::array<Lens, kCameraCount> main{}, blindSpot{};
};

struct PreviewOptions {
    bool useBlindSpotFisheye = false;
    int rotation = 0;
};

struct Correction {
    float scaleX = 1, scaleY = 1, translateX = 0, translateY = 0, rotation = 0;
    bool mirrorH = false, mirrorV = false;
};

class EncoderSurface;
struct CapturedInputs;
struct LensPlan;
struct ImageReaderHandle;

// All mutating methods run on the EGL render thread.
class Renderer {
public:
    Renderer();
    ~Renderer();
    bool initialize();
    bool supportsLut() const;
    void configure(const std::shared_ptr<const LensPlan>& lenses);
    bool bindInput(int slot, std::shared_ptr<ImageReaderHandle> input);
    bool destroyInput(int slot, const ImageReaderHandle* expected = nullptr);
    std::optional<MappedNs> latch(int slot, MonotonicNs arrivalNs);
    SensorNs inputTimestamp(int slot) const;

    // Windows are borrowed. Detach with null before changing targets.
    bool setPreview(int slot, bool secondary, ANativeWindow* window, PreviewOptions options);
    void setCorrection(int slot, bool secondary, Correction correction);
    bool setComposite(ANativeWindow* window);
    std::unique_ptr<EncoderSurface> prepareEncoder(int width, int height);
    void capture(CapturedInputs& bank) const;
    bool expireInput(int slot, std::chrono::steady_clock::time_point now);
    std::chrono::steady_clock::time_point inputDeadline(int slot) const;
    OutputMasks outputs() const;
    // Explicit redraws also apply when a camera arrival was coalesced with a command.
    bool renderPreview(int slot, bool redraw);
    bool renderComposite();

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace evcam
