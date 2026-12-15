#include "compositor.h"

#include "log.h"
#include "recording/segment_budget.h"
#include "recording/segment_space.h"

#include "watermark.h"

#include <android/native_window_jni.h>
#include <android/surface_texture_jni.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <system_error>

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

    void notify(const std::string& path) const {
        JNIEnv* env = nullptr;
        JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamMux"), nullptr};
        if (vm->AttachCurrentThread(&env, &args) != JNI_OK) {
            setError("Cannot attach segment notification thread");
            return;
        }
        if (auto text = env->NewStringUTF(path.c_str())) {
            env->CallVoidMethod(target, method, text);
            env->DeleteLocalRef(text);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            setError("Segment index notification failed");
        }
        vm->DetachCurrentThread();
    }
};

bool readProfiles(JNIEnv* env, jfloatArray values, bool main, bool blindSpot, Scene& scene) {
    constexpr int stride = 11;
    constexpr int count = 2 * kCameraCount * stride;
    if (env->GetArrayLength(values) != count) {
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
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_create(JNIEnv* env, jobject) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) return 0;
    try {
        auto compositor = std::make_unique<Compositor>(vm);
        if (compositor->ready()) return reinterpret_cast<jlong>(compositor.release());
    } catch (const std::system_error& error) {
        setError("Cannot start EGL thread: %s", error.what());
    }
    return 0;
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_frameLooper(JNIEnv* env, jobject, jlong handle) {
    return env->NewLocalRef(owner(handle).frameLooper());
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

extern "C" JNIEXPORT jint JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_createTexture(JNIEnv*, jobject, jlong handle, jint slot) {
    unsigned name = 0;
    owner(handle).invoke([slot, &name](Renderer& renderer) {
        name = renderer.createTexture(slot);
        return name != 0;
    });
    return static_cast<jint>(name);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_bindInput(JNIEnv* env, jobject, jlong handle, jint slot, jobject texture) {
    auto* input = ASurfaceTexture_fromSurfaceTexture(env, texture);
    if (!input) return false;
    const bool bound = owner(handle).invoke([slot, input](Renderer& renderer) { return renderer.bindInput(slot, input); });
    if (!bound) ASurfaceTexture_release(input);
    return bound;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_destroyInput(JNIEnv*, jobject, jlong handle, jint slot) {
    if (slot >= 0 && slot < kCameraCount) owner(handle).destroyInput(slot);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_signalFrame(JNIEnv*, jobject, jlong handle, jint slot) {
    if (slot >= 0 && slot < kCameraCount) owner(handle).signal(slot);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setComposite(JNIEnv* env, jobject, jlong handle, jobject surface) {
    Window window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr, ANativeWindow_release);
    return (!surface || window) && owner(handle).setComposite(window.get());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setPreview(JNIEnv* env, jobject, jlong handle, jint slot, jobject surface,
                                                          jboolean secondary, jboolean blindSpot, jint rotation) {
    Window window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr, ANativeWindow_release);
    if (surface && !window) return false;
    return owner(handle).invoke([slot, secondary, blindSpot, rotation, &window](Renderer& renderer) {
        return renderer.setPreview(slot, secondary, window.get(),
                                   {.useBlindSpotFisheye = blindSpot != 0, .rotation = rotation});
    }, surface != nullptr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_setCorrection(JNIEnv*, jobject, jlong handle, jint slot,
        jfloat scaleX, jfloat scaleY, jfloat tx, jfloat ty, jfloat rotation, jboolean mirrorH, jboolean mirrorV) {
    if (slot < 0 || slot >= kCameraCount) return false;
    const Correction correction{scaleX, scaleY, tx, ty, rotation, mirrorH != 0, mirrorV != 0};
    return owner(handle).invoke([slot, &correction](Renderer& renderer) {
        renderer.setCorrection(slot, correction);
        return true;
    }, true);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_startRecording(JNIEnv* env, jobject, jlong handle,
        jstring directory, jint width, jint height, jint bitrate, jint rateHint, jlong duration, jlong wallMs,
        jlong reserved, jstring codecName, jboolean hevc, jobject listener, jboolean dual) {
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
    auto type = env->GetObjectClass(listener);
    if (!type) return false;
    callback->method = env->GetMethodID(type, "onNativeSegmentFinalized", "(Ljava/lang/String;)V");
    if (!callback->method) return false;
    callback->target = env->NewGlobalRef(listener);
    if (!callback->target) return false;
    auto local = env->FindClass("io/github/hyird/evcam/media/recording/RecordingWatermark");
    if (!local) return false;
    auto watermark = static_cast<jclass>(env->NewGlobalRef(local));
    if (!watermark) return false;
    const bool started = owner(handle).startRecording(config, {callback->vm, watermark},
        [callback](const std::string& name) { callback->notify(name); });
    env->DeleteGlobalRef(watermark);
    return started;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_prepareStorage(JNIEnv* env, jobject, jstring directory,
        jint bitrate, jlong duration, jlong reserved, jlong measured, jlong remaining, jstring latest) {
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
    const auto target = writer::spaceTarget(bitrate, duration, reserved, measured, remaining);
    if (writer::checkSpace(root, target, reserved > 0, protectedPath)) return true;
    setError("Storage preparation failed for %s: %s", root.c_str(), strerror(errno));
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
Java_io_github_hyird_evcam_media_jni_GlesNative_configureNext(JNIEnv* env, jobject, jlong handle,
        jstring directory, jlong duration, jlong reserved) {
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
    constexpr int header = 23;
    std::array<jlong, header + 2 * kCameraCount> fields{
        stats.composite, stats.fpsMilli, stats.requested, stats.rendered, writer.written, stats.dropped, writer.segment,
        writer.bytes, writer.bitrate, stats.recording, static_cast<jlong>(stats.fault), stats.online,
        writer.dequeued, static_cast<jlong>(writer.stage), stats.gopRejected, stats.lateRejected, stats.backlogRejected,
        writer.ioUs, writer.syncUs, writer.rotationUs, writer.remainingMs, writer.observedBytesPerSecond, stats.gopWaitUs};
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
