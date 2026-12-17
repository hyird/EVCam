#include "camera/camera_input.h"

#include "diagnostics/log.h"
#include "diagnostics/timing.h"
#include "render/compositor.h"

#include <android/hardware_buffer.h>
#include <camera/NdkCameraManager.h>

#include <chrono>
#include <memory>
#include <string>
#include <utility>

namespace evcam {
namespace {

bool ok(camera_status_t status, const char* operation) {
    if (status == ACAMERA_OK) return true;
    setError("%s failed (%d)", operation, status);
    return false;
}

AImageReader* createImageReader(const CaptureStream& stream, const char* id) {
    // The HAL may advertise different FPS ranges at the same size. Only Kotlin
    // selects a fallback, as a complete new plan, never as a reader substitution.
    switch (stream.format) {
#define FORMAT(name, code) case CaptureFormat::name: static_assert(AIMAGE_FORMAT_##name == code); break;
#include "jni/capture_format.def"
#undef FORMAT
        default:
            setError("Camera %s: invalid capture format", id);
            return nullptr;
    }
    constexpr uint64_t kUsage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    constexpr int32_t kMaxImages = 8;
    const int32_t format = static_cast<int32_t>(stream.format);
    AImageReader* reader = nullptr;
    const auto status = AImageReader_newWithUsage(
        stream.width, stream.height, format, kUsage, kMaxImages, &reader);
    if (status == AMEDIA_OK && reader) return reader;
    setError("Camera %s: AImageReader_newWithUsage format=%d failed (%d)", id, format, status);
    return nullptr;
}

}  // namespace

ImageReaderHandle::ImageReaderHandle(AImageReader* raw, Compositor* owner, int slotIndex)
    : reader(raw), compositor(owner), slot(slotIndex) {}

ImageReaderHandle::~ImageReaderHandle() {
    disableListener();
    if (reader) AImageReader_delete(reader);
}

bool ImageReaderHandle::startListening() {
    if (!reader) return false;
    listener.context = this;
    listener.onImageAvailable = [](void* context, AImageReader* source) {
        auto* self = static_cast<ImageReaderHandle*>(context);
        if (self->reader != source) return;
        if (auto* owner = self->compositor.load(std::memory_order_acquire)) {
            owner->signal(*self);
        }
    };
    return AImageReader_setImageListener(reader, &listener) == AMEDIA_OK;
}

void ImageReaderHandle::disableListener() {
    if (compositor.exchange(nullptr, std::memory_order_acq_rel) != nullptr && reader) {
        AImageReader_setImageListener(reader, nullptr);
    }
}

ANativeWindow* ImageReaderHandle::window() const {
    ANativeWindow* out = nullptr;
    if (!reader || AImageReader_getWindow(reader, &out) != AMEDIA_OK) return nullptr;
    return out;
}

// Session callbacks may run after close. They must never dereference a retired slot.
// Note: `window` obtained from AImageReader_getWindow is owned by `reader`; never call
// ANativeWindow_release on it unless ANativeWindow_acquire was explicitly called.
struct CameraInputHandle {
    std::shared_ptr<ImageReaderHandle> reader;
    ACameraManager* manager = ACameraManager_create();
    ACameraDevice* device = nullptr;
    ACaptureSessionOutputContainer* outputs = nullptr;
    ACaptureSessionOutput* output = nullptr;
    ACameraOutputTarget* target = nullptr;
    ACaptureRequest* request = nullptr;
    ACameraCaptureSession* session = nullptr;

    CameraInputHandle() = default;
    CameraInputHandle(const CameraInputHandle&) = delete;
    CameraInputHandle& operator=(const CameraInputHandle&) = delete;
    ~CameraInputHandle() { stopSession(); }

    void stopSession() {
        if (session) {
            ACameraCaptureSession_stopRepeating(session);
            ACameraCaptureSession_close(std::exchange(session, nullptr));
        }
        if (device) ACameraDevice_close(std::exchange(device, nullptr));
        if (request) ACaptureRequest_free(std::exchange(request, nullptr));
        if (target) ACameraOutputTarget_free(std::exchange(target, nullptr));
        if (outputs) ACaptureSessionOutputContainer_free(std::exchange(outputs, nullptr));
        if (output) ACaptureSessionOutput_free(std::exchange(output, nullptr));
        if (manager) ACameraManager_delete(std::exchange(manager, nullptr));
    }

    bool start(const char* id, ANativeWindow* window, int minFps, int maxFps) {
        if (!manager || !window) {
            setError("Camera %s: missing manager or AImageReader window", id);
            return false;
        }
        ACameraDevice_StateCallbacks callbacks{
            .context = nullptr,
            .onDisconnected = [](void*, ACameraDevice* dev) {
                const char* devId = dev ? ACameraDevice_getId(dev) : nullptr;
                setError("Camera %s disconnected", devId ? devId : "?");
            },
            .onError = [](void*, ACameraDevice* dev, int error) {
                const char* devId = dev ? ACameraDevice_getId(dev) : nullptr;
                setError("Camera %s device error %d", devId ? devId : "?", error);
            },
            .onClientSharedAccessPriorityChanged = nullptr,
        };
        if (!ok(ACameraManager_openCamera(manager, id, &callbacks, &device), "openCamera") ||
            !ok(ACaptureSessionOutputContainer_create(&outputs), "create outputs") ||
            !ok(ACaptureSessionOutput_create(window, &output), "create output") ||
            !ok(ACaptureSessionOutputContainer_add(outputs, output), "add output") ||
            (ACameraDevice_createCaptureRequest(device, TEMPLATE_RECORD, &request) != ACAMERA_OK &&
             !ok(ACameraDevice_createCaptureRequest(device, TEMPLATE_PREVIEW, &request), "create request")) ||
            !ok(ACameraOutputTarget_create(window, &target), "create target") ||
            !ok(ACaptureRequest_addTarget(request, target), "add target")) return false;
        if (minFps > 0 && maxFps >= minFps) {
            const int32_t range[] = {minFps, maxFps};
            const auto result = ACaptureRequest_setEntry_i32(request, ACAMERA_CONTROL_AE_TARGET_FPS_RANGE, 2, range);
            if (result != ACAMERA_OK) {
                logWarn("Camera %s rejected %d-%d fps (%d); using device default", id, minFps, maxFps, result);
            }
        }
        // NDK completes in-flight captures before onClosed, possibly after stopSession.
        // Retain only this session's counters, never a slot, reader or compositor.
        using TimingRef = std::shared_ptr<CaptureTiming>;
        auto retained = std::make_unique<TimingRef>(reader->timing);
        ACameraCaptureSession_stateCallbacks state{
            .context = retained.get(),
            .onClosed = [](void* context, ACameraCaptureSession*) {
                delete static_cast<TimingRef*>(context);
            },
            .onReady = nullptr,
            .onActive = nullptr,
        };
        if (!ok(ACameraDevice_createCaptureSession(device, outputs, &state, &session), "create capture session"))
            return false;
        retained.release();
        ACameraCaptureSession_captureCallbacks capture{};
        capture.context = reader->timing.get();
        capture.onCaptureStarted = [](void* context, ACameraCaptureSession*, const ACaptureRequest*, int64_t sensorNs) {
            static_cast<CaptureTiming*>(context)->sensor.record(sensorNs, monotonicNs());
        };
        capture.onCaptureFailed = [](void* context, ACameraCaptureSession*, ACaptureRequest*, ACameraCaptureFailure*) {
            static_cast<CaptureTiming*>(context)->failures.fetch_add(1, std::memory_order_relaxed);
        };
        capture.onCaptureBufferLost = [](void* context, ACameraCaptureSession*, ACaptureRequest*, ANativeWindow*, int64_t) {
            static_cast<CaptureTiming*>(context)->lost.fetch_add(1, std::memory_order_relaxed);
        };
        return ok(ACameraCaptureSession_setRepeatingRequest(session, &capture, 1, &request, nullptr), "start capture");
    }
};

CameraInputHandle* openCameraSlot(Compositor& compositor, int slot, std::string id, const CaptureStream& stream) {
    const auto& [width, height, format, minFps, maxFps] = stream;
    if (slot < 0 || slot >= kCameraCount || id.empty() || width <= 0 || height <= 0) {
        setError("Invalid camera input parameters (slot=%d, %dx%d)", slot, width, height);
        return nullptr;
    }
    const auto started = std::chrono::steady_clock::now();
    AImageReader* raw = createImageReader(stream, id.c_str());
    if (!raw) return nullptr;
    auto reader = std::make_shared<ImageReaderHandle>(raw, &compositor, slot);
    reader->cameraId = std::move(id);
    const char* cameraId = reader->cameraId.c_str();
    if (!reader->startListening()) {
        setError("Camera %s: AImageReader_setImageListener failed", cameraId);
        return nullptr;
    }
    ANativeWindow* window = reader->window();
    if (!window) {
        reader->disableListener();
        setError("Camera %s: AImageReader_getWindow failed", cameraId);
        return nullptr;
    }
    if (!compositor.bindInput(slot, reader)) {
        reader->disableListener();
        return nullptr;
    }
    auto capture = std::make_unique<CameraInputHandle>();
    capture->reader = reader;
    if (!capture->start(cameraId, window, minFps, maxFps)) {
        const std::string err = lastError();
        capture->stopSession();
        reader->disableListener();
        compositor.destroyInput(slot, reader.get());
        relayError(err);
        return nullptr;
    }
    const auto elapsedMs = elapsedUsSince(started) / 1000;
    logInfo("Camera opened slot=%d id=%s %dx%d format=%d fps=%d-%d elapsed=%lldms",
            slot, cameraId, width, height, static_cast<int>(format), minFps, maxFps, static_cast<long long>(elapsedMs));
    return capture.release();
}

void closeCameraSlot(Compositor* compositor, int slot, CameraInputHandle* raw) {
    std::unique_ptr<CameraInputHandle> capture(raw);
    const ImageReaderHandle* expected = nullptr;
    if (capture) {
        const auto started = std::chrono::steady_clock::now();
        capture->stopSession();
        capture->reader->disableListener();
        expected = capture->reader.get();
        const auto elapsedMs = elapsedUsSince(started) / 1000;
        logInfo("Camera closed slot=%d id=%s elapsed=%lldms",
                slot, expected->cameraId.c_str(), static_cast<long long>(elapsedMs));
    }
    if (compositor && slot >= 0 && slot < kCameraCount) {
        compositor->destroyInput(slot, expected);
    }
}

ANativeWindow* createSyntheticInputWindow(Compositor& compositor, int slot, int width, int height) {
    if (slot < 0 || slot >= kCameraCount || width <= 0 || height <= 0) {
        setError("Invalid synthetic input parameters (slot=%d, %dx%d)", slot, width, height);
        return nullptr;
    }
    constexpr int32_t kMaxImages = 8;
    AImageReader* raw = nullptr;
    media_status_t status = AImageReader_newWithUsage(
        width, height, AIMAGE_FORMAT_RGBA_8888,
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
        kMaxImages, &raw);
    if (status != AMEDIA_OK || !raw) {
        raw = nullptr;
        status = AImageReader_newWithUsage(
            width, height, AIMAGE_FORMAT_RGBA_8888,
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, kMaxImages, &raw);
    }
    if (status != AMEDIA_OK || !raw) {
        setError("Synthetic AImageReader_newWithUsage failed for slot %d (%d)", slot, status);
        return nullptr;
    }
    auto reader = std::make_shared<ImageReaderHandle>(raw, &compositor, slot);
    if (!reader->startListening()) {
        setError("Synthetic AImageReader_setImageListener failed for slot %d", slot);
        return nullptr;
    }
    ANativeWindow* window = reader->window();
    if (!window) {
        reader->disableListener();
        setError("Synthetic AImageReader_getWindow failed for slot %d", slot);
        return nullptr;
    }
    if (!compositor.bindInput(slot, reader)) {
        reader->disableListener();
        return nullptr;
    }
    return window;
}

}  // namespace evcam
