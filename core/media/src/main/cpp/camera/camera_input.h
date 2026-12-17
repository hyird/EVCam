#pragma once

#include "capture_timing.h"

#include <android/native_window.h>
#include <media/NdkImageReader.h>

#include <atomic>
#include <memory>
#include <string>

namespace evcam {

class Compositor;

enum class CaptureFormat : int32_t {
#define FORMAT(name, code) name = code,
#include "jni/capture_format.def"
#undef FORMAT
};

struct CaptureStream {
    int width, height;
    CaptureFormat format;
    int minFps, maxFps;
};

struct ImageReaderHandle {
    AImageReader* reader = nullptr;
    std::atomic<Compositor*> compositor{nullptr};
    int slot = -1;
    std::string cameraId;
    AImageReader_ImageListener listener{};
    std::shared_ptr<CaptureTiming> timing = std::make_shared<CaptureTiming>();

    ImageReaderHandle(AImageReader* raw, Compositor* owner, int slotIndex);
    ~ImageReaderHandle();
    ImageReaderHandle(const ImageReaderHandle&) = delete;
    ImageReaderHandle& operator=(const ImageReaderHandle&) = delete;

    bool startListening();
    void disableListener();
    ANativeWindow* window() const;
};

struct CameraInputHandle;

CameraInputHandle* openCameraSlot(Compositor& compositor, int slot, std::string id, const CaptureStream& stream);
void closeCameraSlot(Compositor* compositor, int slot, CameraInputHandle* camera);
ANativeWindow* createSyntheticInputWindow(Compositor& compositor, int slot, int width, int height);

}  // namespace evcam
