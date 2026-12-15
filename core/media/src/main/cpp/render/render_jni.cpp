#include "compositor.h"

#include "camera/camera_input.h"
#include "log.h"
#include "recording/segment_budget.h"
#include "recording/segment_file.h"
#include "recording/segment_space.h"
#include "watermark.h"

#include <android/bitmap.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cinttypes>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <memory>
#include <string>
#include <system_error>
#include <utility>
#include <vector>

namespace evcam {
namespace {

Compositor& owner(jlong handle) { return *reinterpret_cast<Compositor*>(handle); }

using Window = std::unique_ptr<ANativeWindow, decltype(&ANativeWindow_release)>;

// These references live until the encoder has joined. The drain thread borrows
// them only during delivery; each notification owns its own VM attachment.
struct SegmentListener {
    JavaVM* vm = nullptr;
    jobject target = nullptr;
    jmethodID method = nullptr;

    ~SegmentListener() {
        JNIEnv* env = nullptr;
        if (target && vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
            env->DeleteGlobalRef(target);
        }
    }

    void notify(const std::string& path, const std::vector<uint8_t>& rgba) const {
        JNIEnv* env = nullptr;
        bool attachedHere = false;
        const jint state = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (state == JNI_EDETACHED) {
            JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamMux"), nullptr};
            if (vm->AttachCurrentThread(&env, &args) != JNI_OK) {
                setError("Cannot attach segment notification thread");
                return;
            }
            attachedHere = true;
        } else if (state != JNI_OK) {
            setError("Cannot obtain JNIEnv for segment notification");
            return;
        }
        if (auto text = env->NewStringUTF(path.c_str())) {
            jbyteArray pixels = nullptr;
            if (!rgba.empty()) {
                pixels = env->NewByteArray(static_cast<jsize>(rgba.size()));
                if (pixels) {
                    env->SetByteArrayRegion(pixels, 0, static_cast<jsize>(rgba.size()),
                                            reinterpret_cast<const jbyte*>(rgba.data()));
                } else {
                    env->ExceptionClear();
                }
            }
            env->CallVoidMethod(target, method, text, pixels);
            if (pixels) env->DeleteLocalRef(pixels);
            env->DeleteLocalRef(text);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            setError("Segment index notification failed");
        }
        if (attachedHere) vm->DetachCurrentThread();
    }
};

bool readProfiles(JNIEnv* env, jfloatArray values, bool main, bool blindSpot, Scene& scene) {
    constexpr int stride = 11;
    constexpr int count = 2 * kCameraCount * stride;
    if (!values || env->GetArrayLength(values) != count) {
        setError("Expected two lens profiles for each camera");
        return false;
    }
    std::array<jfloat, count> fields;
    env->GetFloatArrayRegion(values, 0, count, fields.data());
    if (env->ExceptionCheck()) return false;
    for (int i = 0; i < 2 * kCameraCount; ++i) {
        const float* p = fields.data() + stride * i;
        if (!std::all_of(p, p + stride, [](float x) { return std::isfinite(x); }) ||
            p[4] <= 0 || p[7] <= 0 || p[8] <= 0 || p[9] <= 0 || p[10] <= 0) {
            setError("Invalid camera calibration %d", i);
            return false;
        }
        auto& lens = i < kCameraCount ? scene.main[i] : scene.blindSpot[i - kCameraCount];
        lens = {i < kCameraCount ? main : blindSpot, p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8], p[9], p[10]};
    }
    return true;
}

bool bakeWatermarkAtlas(JNIEnv* env, jint canvasWidth, jint canvasHeight, WatermarkAtlas& atlas) {
    auto type = env->FindClass("io/github/hyird/evcam/media/recording/RecordingWatermark");
    if (!type || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        setError("Cannot locate RecordingWatermark class");
        return false;
    }
    const auto bake = env->GetStaticMethodID(type, "bakeAtlas", "(II[F)Landroid/graphics/Bitmap;");
    if (!bake || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        env->DeleteLocalRef(type);
        setError("Cannot locate RecordingWatermark.bakeAtlas");
        return false;
    }
    constexpr jsize kMetricCount = WatermarkAtlas::kMetricCount;
    jfloatArray metricArray = env->NewFloatArray(kMetricCount);
    if (!metricArray || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(type);
        setError("Cannot allocate watermark metric array");
        return false;
    }
    jobject bitmap = env->CallStaticObjectMethod(type, bake, canvasWidth, canvasHeight, metricArray);
    env->DeleteLocalRef(type);
    if (env->ExceptionCheck() || !bitmap) {
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        env->DeleteLocalRef(metricArray);
        if (bitmap) env->DeleteLocalRef(bitmap);
        setError("RecordingWatermark.bakeAtlas failed");
        return false;
    }

    env->GetFloatArrayRegion(metricArray, 0, kMetricCount, atlas.metrics.data());
    env->DeleteLocalRef(metricArray);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(bitmap);
        setError("Cannot read watermark glyph metrics");
        return false;
    }

    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.width == 0 || info.height == 0 ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.stride < info.width * 4 ||
        AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        env->DeleteLocalRef(bitmap);
        setError("Cannot lock RGBA watermark atlas pixels");
        return false;
    }

    atlas.width = static_cast<int>(info.width);
    atlas.height = static_cast<int>(info.height);
    const std::size_t rowBytes = static_cast<std::size_t>(info.width) * 4;
    atlas.rgba.resize(rowBytes * static_cast<std::size_t>(info.height));
    const auto* src = static_cast<const uint8_t*>(pixels);
    if (info.stride == rowBytes) {
        std::memcpy(atlas.rgba.data(), src, atlas.rgba.size());
    } else {
        for (uint32_t row = 0; row < info.height; ++row) {
            std::memcpy(atlas.rgba.data() + static_cast<std::size_t>(row) * rowBytes,
                        src + static_cast<std::size_t>(row) * info.stride, rowBytes);
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    env->DeleteLocalRef(bitmap);
    return true;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_create(JNIEnv*, jobject) {
    try {
        auto compositor = std::make_unique<Compositor>();
        if (compositor->ready()) return reinterpret_cast<jlong>(compositor.release());
    } catch (const std::system_error& error) {
        setError("Cannot start native EGL thread: %s", error.what());
    }
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_release(JNIEnv*, jobject, jlong handle) {
    std::unique_ptr<Compositor> compositor(reinterpret_cast<Compositor*>(handle));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_configure(JNIEnv* env, jobject, jlong handle,
                                                          jboolean main, jboolean blindSpot, jfloatArray values) {
    Scene scene;
    if (!readProfiles(env, values, main, blindSpot, scene)) return false;
    return owner(handle).invoke([&scene](Renderer& renderer) {
        renderer.configure(scene);
        return true;
    }, true);
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_openCameraInput(
        JNIEnv* env, jobject, jlong handle, jint slot, jstring cameraId,
        jint width, jint height, jint minFps, jint maxFps) {
    if (!handle || !cameraId) return 0;
    const char* rawId = env->GetStringUTFChars(cameraId, nullptr);
    if (!rawId) return 0;
    const std::string id(rawId);
    env->ReleaseStringUTFChars(cameraId, rawId);
    auto* opened = openCameraSlot(owner(handle), slot, id.c_str(), width, height, minFps, maxFps);
    return reinterpret_cast<jlong>(opened);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_closeCameraInput(
        JNIEnv*, jobject, jlong handle, jint slot, jlong camera) {
    closeCameraSlot(handle ? &owner(handle) : nullptr, slot, reinterpret_cast<CameraInputHandle*>(camera));
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_createInputSurface(
        JNIEnv* env, jobject, jlong handle, jint slot, jint width, jint height) {
    if (!handle) return nullptr;
    ANativeWindow* window = createSyntheticInputWindow(owner(handle), slot, width, height);
    if (!window) return nullptr;
    jobject surface = ANativeWindow_toSurface(env, window);
    if (!surface || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        owner(handle).destroyInput(slot);
        setError("ANativeWindow_toSurface failed for slot %d", slot);
        return nullptr;
    }
    return surface;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_destroyInput(JNIEnv*, jobject, jlong handle, jint slot) {
    if (handle && slot >= 0 && slot < kCameraCount) owner(handle).destroyInput(slot);
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_inputTimestamp(JNIEnv*, jobject, jlong handle, jint slot) {
    if (!handle || slot < 0 || slot >= kCameraCount) return 0;
    return owner(handle).inputTimestamp(slot);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setComposite(JNIEnv* env, jobject, jlong handle, jobject surface) {
    Window window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr, ANativeWindow_release);
    return (!surface || window) && owner(handle).setComposite(window.get());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setPreview(
        JNIEnv* env, jobject, jlong handle, jint slot, jobject surface,
        jboolean secondary, jboolean blindSpot, jint rotation) {
    Window window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr, ANativeWindow_release);
    if (surface && !window) return false;
    return owner(handle).invoke([slot, secondary, blindSpot, rotation, &window](Renderer& renderer) {
        return renderer.setPreview(slot, secondary != 0, window.get(),
                                   {.useBlindSpotFisheye = blindSpot != 0, .rotation = rotation});
    }, surface != nullptr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setCorrection(
        JNIEnv*, jobject, jlong handle, jint slot, jboolean secondary,
        jfloat scaleX, jfloat scaleY, jfloat tx, jfloat ty, jfloat rotation,
        jboolean mirrorH, jboolean mirrorV) {
    if (slot < 0 || slot >= kCameraCount) return false;
    const Correction correction{scaleX, scaleY, tx, ty, rotation, mirrorH != 0, mirrorV != 0};
    return owner(handle).invoke([slot, secondary, &correction](Renderer& renderer) {
        renderer.setCorrection(slot, secondary != 0, correction);
        return true;
    }, true);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_startRecording(
        JNIEnv* env, jobject, jlong handle, jstring directory, jint width, jint height,
        jint bitrate, jint rateHint, jlong duration, jlong wallMs, jlong reserved,
        jstring codecName, jboolean hevc, jobject listener, jboolean dual) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return false;
    RecordingConfig config{path, width, height, bitrate, rateHint, duration, wallMs, reserved, {}, hevc != 0, dual != 0};
    env->ReleaseStringUTFChars(directory, path);
    const char* codec = env->GetStringUTFChars(codecName, nullptr);
    if (!codec) return false;
    config.codecName = codec;
    env->ReleaseStringUTFChars(codecName, codec);

    auto callback = std::make_shared<SegmentListener>();
    if (env->GetJavaVM(&callback->vm) != JNI_OK) return false;
    auto listenerType = env->GetObjectClass(listener);
    if (!listenerType) return false;
    callback->method = env->GetMethodID(listenerType, "onNativeSegmentFinalized", "(Ljava/lang/String;[B)V");
    env->DeleteLocalRef(listenerType);
    if (!callback->method || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    callback->target = env->NewGlobalRef(listener);
    if (!callback->target) return false;

    WatermarkAtlas atlas;
    if (!bakeWatermarkAtlas(env, width, height, atlas)) return false;

    return owner(handle).startRecording(
        config, std::move(atlas),
        [callback](const std::string& name, const std::vector<uint8_t>& rgba) { callback->notify(name, rgba); });
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_probePublication(JNIEnv* env, jobject, jstring directory) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return false;
    const bool ready = writer::probePublication(path);
    if (!ready) {
        const int error = errno;
        setError("USB publication probe failed in %s: errno=%d (%s)", path, error, strerror(error));
    }
    env->ReleaseStringUTFChars(directory, path);
    return ready;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_prepareStorage(
        JNIEnv* env, jobject, jstring directory, jint bitrate, jlong duration,
        jlong reserved, jlong measured, jlong remaining, jstring latest) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return false;
    const std::string root(path);
    env->ReleaseStringUTFChars(directory, path);
    std::string protectedPath;
    if (latest) {
        const char* text = env->GetStringUTFChars(latest, nullptr);
        if (!text) return false;
        protectedPath = text;
        env->ReleaseStringUTFChars(latest, text);
    }
    const auto started = std::chrono::steady_clock::now();
    const auto target = writer::spaceTarget(bitrate, duration, reserved, measured, remaining);
    CleanupResult cleanup{};
    const bool ready = writer::checkSpace(root, target, reserved > 0, protectedPath, &cleanup);
    const int64_t elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - started).count();
    if (cleanup.count > 0) {
        logInfo("Storage cleanup in %s: removed=%" PRId64 " freed=%" PRId64 "MB avail=%" PRId64 "MB target=%" PRId64 "MB elapsed=%" PRId64 "ms",
                root.c_str(), cleanup.count, cleanup.bytes >> 20, cleanup.available >> 20, target >> 20, elapsedMs);
    } else if (elapsedMs >= 200) {
        logWarn("Storage prepare slow in %s: ready=%d target=%" PRId64 "MB elapsed=%" PRId64 "ms",
                root.c_str(), ready ? 1 : 0, target >> 20, elapsedMs);
    }
    if (ready) return true;
    setError("Storage preparation failed for %s (target=%" PRId64 "MB): %s",
             root.c_str(), target >> 20, strerror(errno));
    return false;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_detachRecording(JNIEnv*, jobject, jlong handle) {
    return reinterpret_cast<jlong>(owner(handle).detachRecording().release());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_joinEncoder(JNIEnv*, jobject, jlong retired) {
    reinterpret_cast<RetiringRecording*>(retired)->joinEncoder();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_releaseEncoder(JNIEnv*, jobject, jlong handle, jlong retired) {
    owner(handle).releaseEncoder(*reinterpret_cast<RetiringRecording*>(retired));
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_finishRecording(JNIEnv*, jobject, jlong retired, jlong timeoutMs) {
    std::unique_ptr<RetiringRecording> recording(reinterpret_cast<RetiringRecording*>(retired));
    return static_cast<jint>(recording->finish(timeoutMs));
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_recordingError(JNIEnv* env, jobject, jlong handle) {
    return env->NewStringUTF(owner(handle).recordingError().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_requestBitrate(JNIEnv*, jobject, jlong handle, jint bitrate) {
    owner(handle).requestBitrate(bitrate);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_configureNext(
        JNIEnv* env, jobject, jlong handle, jstring directory, jlong duration, jlong reserved) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return;
    SegmentOptions options{path, duration, reserved};
    env->ReleaseStringUTFChars(directory, path);
    owner(handle).configureNext(std::move(options));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_usingDirectory(JNIEnv* env, jobject, jlong handle, jstring directory) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return false;
    const bool matches = owner(handle).usingDirectory(path);
    env->ReleaseStringUTFChars(directory, path);
    return matches;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_readMetrics(JNIEnv* env, jobject, jlong handle, jlongArray destination) {
    const auto stats = owner(handle).snapshot();
    const auto& writer = stats.writer;
    constexpr int header = 24;
    std::array<jlong, header + 2 * kCameraCount> fields{
        stats.composite, stats.fpsMilli, stats.requested, stats.rendered, writer.written, stats.dropped, writer.segment,
        writer.bytes, writer.bitrate, stats.recording, static_cast<jlong>(stats.fault), stats.online,
        writer.dequeued, static_cast<jlong>(writer.stage), stats.gopRejected, stats.lateRejected, stats.backlogRejected,
        writer.ioUs, writer.syncUs, writer.rotationUs, writer.remainingMs, writer.observedBytesPerSecond, stats.gopWaitUs,
        stats.writeLagMs};
    for (int i = 0; i < kCameraCount; ++i) {
        fields[header + 2 * i] = stats.latched[i];
        fields[header + 2 * i + 1] = stats.previews[i];
    }
    env->SetLongArrayRegion(destination, 0, fields.size(), fields.data());
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_getLastError(JNIEnv* env, jobject) {
    return env->NewStringUTF(lastError().c_str());
}

}  // namespace evcam
