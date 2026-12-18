#include "metrics.h"

#include "camera/camera_input.h"
#include "diagnostics/log.h"
#include "render/compositor.h"
#include "render/native_window.h"
#include "render/watermark.h"
#include "storage/storage.h"

#include <android/bitmap.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <system_error>
#include <utility>
#include <vector>

namespace evcam {
namespace {

Compositor& owner(jlong handle) { return *reinterpret_cast<Compositor*>(handle); }

// The writer retains these references until all segment publications have
// joined. Each delivery attaches its own thread only for the callback.
struct SegmentListener {
    JavaVM* vm = nullptr;
    jobject target = nullptr;
    jmethodID method = nullptr;
    jclass identityType = nullptr;
    jmethodID identityConstructor = nullptr;

    ~SegmentListener() {
        JNIEnv* env = nullptr;
        if (vm && vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
            if (target) env->DeleteGlobalRef(target);
            if (identityType) env->DeleteGlobalRef(identityType);
        }
    }

    void notify(const SegmentTransaction& transaction, const PublishedSegment* published) const {
        JNIEnv* env = nullptr;
        bool attachedHere = false;
        const jint state = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (state == JNI_EDETACHED) {
            JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamPublish"), nullptr};
            if (vm->AttachCurrentThread(&env, &args) != JNI_OK) {
                throw std::runtime_error("Cannot attach segment notification thread");
            }
            attachedHere = true;
        } else if (state != JNI_OK) {
            throw std::runtime_error("Cannot obtain JNIEnv for segment notification");
        }
        auto path = published ? env->NewStringUTF(published->path.c_str()) : nullptr;
        jobject identity = nullptr;
        jbyteArray pixels = nullptr;
        if (path && published->identity) {
            const auto& id = *published->identity;
            identity = env->NewObject(identityType, identityConstructor, path,
                static_cast<jlong>(id.directoryDevice), static_cast<jlong>(id.directoryInode),
                static_cast<jlong>(id.device), static_cast<jlong>(id.inode), static_cast<jlong>(id.length),
                static_cast<jlong>(id.modifiedSeconds), static_cast<jlong>(id.modifiedNanos),
                static_cast<jlong>(id.changedSeconds), static_cast<jlong>(id.changedNanos));
            if (!identity) env->ExceptionClear();  // The path is still indexable without a cover.
            const auto& rgba = published->thumbnail;
            if (identity && !rgba.empty()) {
                pixels = env->NewByteArray(static_cast<jsize>(rgba.size()));
                if (pixels) {
                    env->SetByteArrayRegion(pixels, 0, static_cast<jsize>(rgba.size()),
                                            reinterpret_cast<const jbyte*>(rgba.data()));
                } else {
                    env->ExceptionClear();
                }
            }
        }
        if (!env->ExceptionCheck()) {
            const auto& id = transaction.id;
            env->CallVoidMethod(target, method, static_cast<jlong>(id.sessionId),
                static_cast<jlong>(id.segmentId), static_cast<jlong>(id.destinationId),
                static_cast<jint>(transaction.phase), static_cast<jint>(transaction.fault),
                path, pixels, identity);
        }
        const bool failed = env->ExceptionCheck();
        if (failed) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        if (pixels) env->DeleteLocalRef(pixels);
        if (identity) env->DeleteLocalRef(identity);
        if (path) env->DeleteLocalRef(path);
        if (attachedHere) vm->DetachCurrentThread();
        if (failed) throw std::runtime_error("Cannot deliver segment result");
    }
};

namespace lensLayout {
#define VERSION(value) constexpr int version = value; enum Field : int {
#define FIELD(name) name,
#include "lens.def"
    stride
};
#undef FIELD
#undef VERSION
}  // namespace lensLayout

bool readProfiles(JNIEnv* env, jint version, jfloatArray values, bool main, bool blindSpot, Scene& scene) {
    constexpr int count = 2 * kCameraCount * lensLayout::stride;
    if (version != lensLayout::version || !values || env->GetArrayLength(values) != count) {
        setError("Incompatible lens configuration");
        return false;
    }
    std::array<jfloat, count> fields;
    env->GetFloatArrayRegion(values, 0, count, fields.data());
    if (env->ExceptionCheck()) return false;
    for (int i = 0; i < 2 * kCameraCount; ++i) {
        const float* p = fields.data() + lensLayout::stride * i;
        auto& lens = i < kCameraCount ? scene.main[i] : scene.blindSpot[i - kCameraCount];
        lens.enabled = i < kCameraCount ? main : blindSpot;
#define VERSION(value)
#define FIELD(name) lens.name = p[lensLayout::name];
#include "lens.def"
#undef FIELD
#undef VERSION
        if (!std::all_of(p, p + lensLayout::stride, [](float x) { return std::isfinite(x); }) ||
            lens.zoom <= 0 || lens.fx <= 0 || lens.fy <= 0 || lens.sourceWidth <= 0 || lens.sourceHeight <= 0) {
            setError("Invalid camera calibration %d", i);
            return false;
        }
    }
    return true;
}

namespace startLayout {
#define VERSION(value) constexpr int version = value; enum Field : int {
#define FIELD(name, source) name,
#include "recording_start.def"
    count
};
#undef FIELD
#undef VERSION
}  // namespace startLayout

enum class EncoderMode : jlong {
#define MODE(name, code, hevc, dual, cbr) name = code,
#include "encoder_mode.def"
#undef MODE
};

bool readStart(JNIEnv* env, jint version, jlongArray values, RecordingConfig& config) {
    if (version != startLayout::version || !values || env->GetArrayLength(values) != startLayout::count) {
        setError("Incompatible recording configuration");
        return false;
    }
    std::array<jlong, startLayout::count> fields;
    env->GetLongArrayRegion(values, 0, startLayout::count, fields.data());
    if (env->ExceptionCheck()) return false;
    for (auto index : {startLayout::width, startLayout::height, startLayout::bitrate, startLayout::rateHint}) {
        if (fields[index] <= 0 || fields[index] > std::numeric_limits<int>::max()) {
            setError("Invalid recording dimensions, bitrate or rate hint");
            return false;
        }
    }
    config.width = static_cast<int>(fields[startLayout::width]);
    config.height = static_cast<int>(fields[startLayout::height]);
    config.bitrate = static_cast<int>(fields[startLayout::bitrate]);
    config.rateHint = static_cast<int>(fields[startLayout::rateHint]);
    config.segmentDurationMs = fields[startLayout::segmentDurationMs];
    config.startWallMs = fields[startLayout::startWallMs];
    config.reservedBytes = fields[startLayout::reservedBytes];
    if (config.segmentDurationMs <= 0 || config.startWallMs < 0 || config.reservedBytes < 0) {
        setError("Invalid recording duration, start time or storage reservation");
        return false;
    }
    switch (static_cast<EncoderMode>(fields[startLayout::mode])) {
#define MODE(name, code, useHevc, useDual, useCbr) \
        case EncoderMode::name: config.hevc = useHevc; config.dual = useDual; config.cbr = useCbr; return true;
#include "encoder_mode.def"
#undef MODE
    }
    setError("Unknown encoder mode");
    return false;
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

extern "C" JNIEXPORT jint JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_subscribe(JNIEnv*, jobject, jlong handle) {
    return owner(handle).subscribe();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_release(JNIEnv*, jobject, jlong handle) {
    std::unique_ptr<Compositor> compositor(reinterpret_cast<Compositor*>(handle));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_configure(JNIEnv* env, jobject, jlong handle, jint version,
                                                          jboolean main, jboolean blindSpot, jfloatArray values) {
    Scene scene;
    if (!readProfiles(env, version, values, main, blindSpot, scene)) return false;
    return owner(handle).configure(scene);
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_openCameraInput(
        JNIEnv* env, jobject, jlong handle, jint slot, jstring cameraId,
        jint width, jint height, jint format, jint minFps, jint maxFps) {
    if (!handle || !cameraId) return 0;
    const char* rawId = env->GetStringUTFChars(cameraId, nullptr);
    if (!rawId) return 0;
    std::string id(rawId);
    env->ReleaseStringUTFChars(cameraId, rawId);
    const CaptureStream stream{width, height, static_cast<CaptureFormat>(format), minFps, maxFps};
    auto* opened = openCameraSlot(owner(handle), slot, std::move(id), stream);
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
    NativeWindow window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr);
    return (!surface || window) && owner(handle).setComposite(window.get());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setPreview(
        JNIEnv* env, jobject, jlong handle, jint slot, jobject surface,
        jboolean secondary, jboolean blindSpot, jint rotation) {
    NativeWindow window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr);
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

extern "C" JNIEXPORT jint JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_startRecordingNative(
        JNIEnv* env, jobject, jlong handle, jstring directory, jstring codecName, jint version,
        jlongArray values, jobject listener) {
    constexpr auto invalid = static_cast<jint>(RecordingStage::Configuration);
    if (!handle) return static_cast<jint>(RecordingStage::Present);
    RecordingConfig config{};
    if (!readStart(env, version, values, config)) return invalid;
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return invalid;
    config.directory = path;
    env->ReleaseStringUTFChars(directory, path);
    const char* codec = env->GetStringUTFChars(codecName, nullptr);
    if (!codec) return invalid;
    config.codecName = codec;
    env->ReleaseStringUTFChars(codecName, codec);

    auto callback = std::make_shared<SegmentListener>();
    if (env->GetJavaVM(&callback->vm) != JNI_OK) {
        setError("Cannot obtain JVM for segment notifications");
        return invalid;
    }
    auto listenerType = env->GetObjectClass(listener);
    if (!listenerType) return invalid;
    const auto bind = env->GetMethodID(listenerType, "bindNativeSession", "()J");
    if (bind) callback->method = env->GetMethodID(listenerType, "onNativeSegmentResult",
        "(JJJIILjava/lang/String;[BLio/github/hyird/evcam/domain/storage/PlaybackIdentity;)V");
    env->DeleteLocalRef(listenerType);
    if (callback->method) {
        if (auto type = env->FindClass("io/github/hyird/evcam/domain/storage/PlaybackIdentity")) {
            callback->identityConstructor = env->GetMethodID(type, "<init>", "(Ljava/lang/String;JJJJJJJJJ)V");
            if (callback->identityConstructor) callback->identityType = static_cast<jclass>(env->NewGlobalRef(type));
            env->DeleteLocalRef(type);
        }
    }
    if (!callback->identityType || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        setError("Cannot locate segment result protocol");
        return invalid;
    }
    callback->target = env->NewGlobalRef(listener);
    if (!callback->target) return invalid;
    config.sessionId = env->CallLongMethod(listener, bind);
    if (env->ExceptionCheck() || config.sessionId <= 0) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        setError("Segment listener already bound to another writer");
        return invalid;
    }

    WatermarkAtlas atlas;
    if (!bakeWatermarkAtlas(env, config.width, config.height, atlas))
        return static_cast<jint>(RecordingStage::Present);

    const RecordingStage stage = owner(handle).startRecording(
        config, std::move(atlas),
        [callback](const SegmentTransaction& transaction, const PublishedSegment* published) {
            callback->notify(transaction, published);
        });
    return static_cast<jint>(stage);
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
        JNIEnv* env, jobject, jlong handle, jstring directory, jlong duration, jlong reserved, jlong destinationId) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return;
    SegmentOptions options{path, duration, reserved, destinationId};
    env->ReleaseStringUTFChars(directory, path);
    owner(handle).configureNext(std::move(options));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_readMetrics(
        JNIEnv* env, jobject, jlong handle, jint version, jlongArray destination) {
    if (!destination || !metrics::compatible(version, env->GetArrayLength(destination))) return false;
    std::array<jlong, metrics::size> fields;
    metrics::pack(owner(handle).snapshot(), fields);
    env->SetLongArrayRegion(destination, 0, fields.size(), fields.data());
    return !env->ExceptionCheck();
}

}  // namespace evcam
