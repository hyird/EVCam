#include "log.h"

#include <android/native_window_jni.h>
#include <camera/NdkCameraManager.h>
#include <jni.h>

#include <memory>

namespace {
using evcam::logInfo;
using evcam::setError;

bool ok(camera_status_t status, const char* operation) {
    if (status == ACAMERA_OK) return true;
    setError("%s failed (%d)", operation, status);
    return false;
}

// Session callbacks may run after close. They must never dereference a retired slot.
struct Capture {
    ACameraManager* manager = ACameraManager_create();
    ANativeWindow* window = nullptr;
    ACameraDevice* device = nullptr;
    ACaptureSessionOutputContainer* outputs = nullptr;
    ACaptureSessionOutput* output = nullptr;
    ACameraOutputTarget* target = nullptr;
    ACaptureRequest* request = nullptr;
    ACameraCaptureSession* session = nullptr;

    Capture() = default;
    Capture(const Capture&) = delete;
    Capture& operator=(const Capture&) = delete;
    ~Capture() {
        if (session) {
            ACameraCaptureSession_stopRepeating(session);
            ACameraCaptureSession_close(session);
        }
        if (device) ACameraDevice_close(device);
        if (request) ACaptureRequest_free(request);
        if (target) ACameraOutputTarget_free(target);
        if (outputs) ACaptureSessionOutputContainer_free(outputs);
        if (output) ACaptureSessionOutput_free(output);
        if (window) ANativeWindow_release(window);
        if (manager) ACameraManager_delete(manager);
    }

    bool start(const char* id, int minFps, int maxFps) {
        if (!manager || !window) {
            setError("Camera %s: missing manager or input surface", id);
            return false;
        }
        ACameraDevice_StateCallbacks callbacks{
            .context = nullptr,
            .onDisconnected = [](void*, ACameraDevice*) { setError("Camera disconnected"); },
            .onError = [](void*, ACameraDevice*, int error) { setError("Camera device error %d", error); },
            .onClientSharedAccessPriorityChanged = nullptr,
        };
        if (!ok(ACameraManager_openCamera(manager, id, &callbacks, &device), "openCamera") ||
            !ok(ACaptureSessionOutputContainer_create(&outputs), "create outputs") ||
            !ok(ACaptureSessionOutput_create(window, &output), "create output") ||
            !ok(ACaptureSessionOutputContainer_add(outputs, output), "add output") ||
            !ok(ACameraDevice_createCaptureRequest(device, TEMPLATE_PREVIEW, &request), "create request") ||
            !ok(ACameraOutputTarget_create(window, &target), "create target") ||
            !ok(ACaptureRequest_addTarget(request, target), "add target")) return false;
        if (minFps > 0 && maxFps >= minFps) {
            const int32_t range[] = {minFps, maxFps};
            const auto result = ACaptureRequest_setEntry_i32(request, ACAMERA_CONTROL_AE_TARGET_FPS_RANGE, 2, range);
            if (result != ACAMERA_OK) logInfo("Camera %s rejected %d-%d fps (%d); using device default", id, minFps, maxFps, result);
        }
        ACameraCaptureSession_stateCallbacks state{
            .context = nullptr,
            .onClosed = [](void*, ACameraCaptureSession*) { logInfo("Capture session closed"); },
            .onReady = [](void*, ACameraCaptureSession*) { logInfo("Capture session ready"); },
            .onActive = [](void*, ACameraCaptureSession*) { logInfo("Capture session active"); },
        };
        return ok(ACameraDevice_createCaptureSession(device, outputs, &state, &session), "create capture session") &&
               ok(ACameraCaptureSession_setRepeatingRequest(session, nullptr, 1, &request, nullptr), "start capture");
    }
};
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_openCamera(JNIEnv* env, jobject, jstring cameraId,
                                                          jobject surface, jint minFps, jint maxFps) {
    auto capture = std::make_unique<Capture>();
    capture->window = ANativeWindow_fromSurface(env, surface);
    if (env->ExceptionCheck()) return 0;
    const char* id = env->GetStringUTFChars(cameraId, nullptr);
    if (!id) return 0;
    const bool started = capture->start(id, minFps, maxFps);
    env->ReleaseStringUTFChars(cameraId, id);
    return started ? reinterpret_cast<jlong>(capture.release()) : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_closeCamera(JNIEnv*, jobject, jlong handle) {
    std::unique_ptr<Capture> capture(reinterpret_cast<Capture*>(handle));
}
