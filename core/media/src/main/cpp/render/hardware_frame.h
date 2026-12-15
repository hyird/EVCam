#pragma once

#include "camera/camera_input.h"
#include "fisheye_lut.h"
#include "gl.h"

#include <media/NdkImage.h>

#include <array>
#include <cstdint>
#include <memory>

namespace evcam {

// Cached per BufferQueue slot. An in-flight frame may outlive the render cache.
struct EglImageSlot {
    const EGLDisplay display;
    const EGLImageKHR image;

    EglImageSlot(EGLDisplay d, EGLImageKHR img) noexcept : display(d), image(img) {}
    EglImageSlot(const EglImageSlot&) = delete;
    EglImageSlot& operator=(const EglImageSlot&) = delete;
    ~EglImageSlot() { EglExt::get().destroyImageKHR(display, image); }
};

struct ImageRelease {
    void operator()(AImage* image) const noexcept { AImage_delete(image); }
};

// Destruction order matters: the reader must outlive both the image and the
// cached EGL import. Only the frame itself is shared across the two consumers.
struct HardwareFrame {
    ~HardwareFrame() {
        if (!image) return;
        image.reset();
        owner->timing->buffers.release(acquiredNs, monotonicNs(), replacedNs, lastReadNs);
    }
    HardwareFrame() = default;
    HardwareFrame(const HardwareFrame&) = delete;
    HardwareFrame& operator=(const HardwareFrame&) = delete;

    std::shared_ptr<ImageReaderHandle> owner;
    std::shared_ptr<EglImageSlot> eglSlot;
    std::unique_ptr<AImage, ImageRelease> image;
    EglSync acquireSync;
    uint64_t id = 0;
    // One writer per field. Only the final shared owner reads both timestamps.
    int64_t acquiredNs = 0, replacedNs = 0, lastReadNs = 0;

    void readComplete(int64_t nowNs) {
        lastReadNs = nowNs;
        owner->timing->buffers.readComplete(acquiredNs, nowNs);
    }
};

struct CapturedInputs {
    std::array<std::shared_ptr<HardwareFrame>, kCameraCount> frames{};
    std::shared_ptr<const LensTable> lenses;
    uint64_t lensRevision = 0;
    uint8_t enableMask = 0;

    // A skipped draw has no read timestamp. Never call this on a failed wait.
    void clear(int64_t readDoneNs = 0) {
        for (auto& frame : frames) {
            if (frame && readDoneNs) frame->readComplete(readDoneNs);
            frame.reset();
        }
        lenses.reset();
        enableMask = 0;
    }
};

}  // namespace evcam
