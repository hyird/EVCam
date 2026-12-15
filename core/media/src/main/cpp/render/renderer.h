#pragma once

#include <array>
#include <chrono>
#include <cstdint>
#include <memory>
#include <optional>

struct ANativeWindow;
struct ASurfaceTexture;

namespace evcam {

constexpr int kCameraCount = 4;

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

// All methods, including construction and destruction, run on the EGL thread.
class Renderer {
public:
    Renderer();
    ~Renderer();
    bool initialize();
    void configure(const Scene& scene);
    unsigned createTexture(int slot);
    // Takes ownership of the ASurfaceTexture reference on success only.
    bool bindInput(int slot, ASurfaceTexture* texture);
    void destroyInput(int slot);
    std::optional<int64_t> latch(int slot, int64_t arrivalNs);

    // Windows are borrowed. Acquire a reference while attached; null detaches.
    bool setPreview(int slot, bool secondary, ANativeWindow* window, PreviewOptions options);
    void setCorrection(int slot, Correction correction);
    bool setComposite(ANativeWindow* window);
    std::unique_ptr<EncoderSurface> prepareEncoder(int width, int height);
    bool capture(CapturedInputs& bank);
    bool expireInput(int slot, std::chrono::steady_clock::time_point now);
    std::chrono::steady_clock::time_point inputDeadline(int slot) const;
    bool hasPreview(int slot) const;
    bool hasComposite() const;
    // Explicit redraws also apply when a camera arrival was coalesced with a command.
    bool renderPreview(int slot, bool redraw);
    bool renderComposite();

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace evcam
