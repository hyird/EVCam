#pragma once

#include "diagnostics/timing.h"
#include "frame_clock.h"
#include "hardware_buffer_cache.h"
#include "hardware_frame.h"

#include <atomic>
#include <cstdint>
#include <memory>
#include <optional>

namespace evcam {

// Render-thread state shared by the readers. Frame IDs never restart on rebind:
// the encoder can still have a previous session's texture bound.
struct ImageImportContext {
    EGLDisplay display = EGL_NO_DISPLAY;
    bool nativeFenceSupported = false;
    bool eglWaitSyncSupported = false;
    uint64_t nextFrameId = 1;
};

// The BufferQueue key is meaningful only within one reader session. In-flight
// frames retain their own references when the cache evicts or clears a slot.
class HardwareImageCache {
public:
    bool bind(EGLDisplay display, HardwareFrame& frame, GLuint texture, WarningGate& errors);
    void clear();

private:
    HardwareBufferCache<std::shared_ptr<EglImageSlot>> entries_;
    uint64_t importAttempts_ = 0;
    bool formatLogged_ = false;
};

class ImageAcquirer {
public:
    ~ImageAcquirer();
    void bind(std::shared_ptr<ImageReaderHandle> input);
    bool detach(const ImageReaderHandle* expected);
    std::optional<int64_t> latch(ImageImportContext& context, GLuint texture, int64_t arrivalNs);
    bool expire(InputHealth::Time now);
    InputHealth::Time deadline() const { return health_.deadline(); }
    const std::shared_ptr<HardwareFrame>& frame() const { return currentFrame_; }
    // The compositor may read this timestamp outside the render thread.
    int64_t sensorTimestamp() const { return lastSensorNs_.load(std::memory_order_acquire); }

private:
    struct PendingImage;
    struct InputWindow {
        int64_t startNs = 0;
        unsigned attempts = 0, latched = 0, empty = 0, duplicate = 0, acquireErrors = 0;
        unsigned ispReady = 0, ispQueued = 0, ispCpu = 0, ispDrop = 0;
        int64_t queueMaxNs = 0, acquireMaxNs = 0, ispMaxNs = 0, importMaxNs = 0, jitterMaxNs = 0;
    };

    bool synchronize(const ImageImportContext& context, PendingImage& pending, HardwareFrame& frame);
    void report(int64_t nowNs, const char* reason);

    std::shared_ptr<ImageReaderHandle> input_;
    HardwareImageCache cache_;
    std::shared_ptr<HardwareFrame> currentFrame_;
    FrameClock clock_;
    InputHealth health_;
    std::atomic<int64_t> lastSensorNs_{0};
    WarningGate fenceWarnings_, acquireWarnings_;
    int64_t lastLatchNs_ = 0;
    InputWindow perf_;
};

}  // namespace evcam
