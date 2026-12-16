#include "diagnostics/log.h"
#include "diagnostics/timing.h"
#include "playback/playback_files.h"
#include "playback/staging.h"
#include "recording/segment_budget.h"
#include "recording/segment_space.h"
#include "storage/file_publication.h"

#include <jni.h>

#include <cerrno>
#include <chrono>
#include <cinttypes>
#include <cstring>
#include <exception>
#include <memory>

namespace {

bool readStrings(JNIEnv* env, jobjectArray array, std::vector<std::string>& values) {
    const jsize count = env->GetArrayLength(array);
    values.reserve(count);
    for (jsize i = 0; i < count; ++i) {
        const auto value = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        if (!value) return false;
        const char* text = env->GetStringUTFChars(value, nullptr);
        if (!text) return false;
        {
            const auto release = [env, value](const char* chars) { env->ReleaseStringUTFChars(value, chars); };
            std::unique_ptr<const char, decltype(release)> borrowed(text, release);
            values.emplace_back(text);
        }
        env->DeleteLocalRef(value);
    }
    return true;
}

jobjectArray entries(JNIEnv* env, const std::vector<evcam::PlaybackFile>& files) {
    const auto type = env->FindClass("io/github/hyird/evcam/domain/storage/PlaybackListEntry");
    if (!type) return nullptr;
    const auto ctor = env->GetMethodID(type, "<init>", "(Ljava/lang/String;Ljava/lang/String;JJLjava/lang/String;JZ)V");
    if (!ctor) return nullptr;
    const auto array = env->NewObjectArray(static_cast<jsize>(files.size()), type, nullptr);
    if (!array) return nullptr;
    jsize index = 0;
    for (const auto& file : files) {
        if (env->PushLocalFrame(4) < 0) return nullptr;
        const auto key = env->NewStringUTF(file.key.c_str());
        if (!key) return nullptr;
        const auto path = env->NewStringUTF(file.path.c_str());
        if (!path) return nullptr;
        jstring thumbnail = nullptr;
        if (!file.thumbnailPath.empty()) {
            thumbnail = env->NewStringUTF(file.thumbnailPath.c_str());
            if (!thumbnail) return nullptr;
        }
        const auto entry = env->NewObject(type, ctor, key, path, static_cast<jlong>(file.length),
                                          static_cast<jlong>(file.modified), thumbnail,
                                          static_cast<jlong>(file.thumbnailModified),
                                          static_cast<jboolean>(file.locked));
        if (!entry) return nullptr;
        env->SetObjectArrayElement(array, index++, entry);
        env->PopLocalFrame(nullptr);
        if (env->ExceptionCheck()) return nullptr;
    }
    return array;
}

}  // namespace

namespace evcam {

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
    const int error = errno;
    const int64_t elapsedMs = elapsedUsSince(started) / 1000;
    if (cleanup.count > 0) {
        logInfo("Storage cleanup in %s: removed=%" PRId64 " freed=%" PRId64 "MB avail=%" PRId64 "MB target=%" PRId64 "MB elapsed=%" PRId64 "ms",
                root.c_str(), cleanup.count, cleanup.bytes >> 20, cleanup.available >> 20, target >> 20, elapsedMs);
    } else if (elapsedMs >= 200) {
        logWarn("Storage prepare slow in %s: ready=%d target=%" PRId64 "MB elapsed=%" PRId64 "ms",
                root.c_str(), ready ? 1 : 0, target >> 20, elapsedMs);
    }
    if (ready) return true;
    setError("Storage preparation failed for %s (target=%" PRId64 "MB): %s",
             root.c_str(), target >> 20, strerror(error));
    return false;
}

}  // namespace evcam

extern "C" JNIEXPORT jobjectArray JNICALL
Java_io_github_hyird_evcam_media_jni_NativePlayback_scan(JNIEnv* env, jobject, jobjectArray directories,
                                                        jboolean photos, jobjectArray selection) {
    try {
        std::vector<std::string> roots, paths;
        if (!readStrings(env, directories, roots) || (selection && !readStrings(env, selection, paths)))
            return nullptr;
        return entries(env, evcam::scanPlayback(roots, photos, selection ? &paths : nullptr));
    } catch (const std::exception& error) {
        // Never replace a valid index with a partially scanned list.
        if (!env->ExceptionCheck()) {
            if (auto type = env->FindClass("java/io/IOException")) env->ThrowNew(type, error.what());
        }
        return nullptr;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_NativePlayback_deleteVideo(JNIEnv* env, jobject,
                                                               jobjectArray directories, jstring path) {
    std::vector<std::string> roots;
    if (!readStrings(env, directories, roots)) return JNI_FALSE;
    const char* text = env->GetStringUTFChars(path, nullptr);
    if (!text) return JNI_FALSE;
    const bool deleted = evcam::deletePlaybackVideo(roots, text);
    env->ReleaseStringUTFChars(path, text);
    return deleted;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_hyird_evcam_media_jni_NativePlayback_setLocked(JNIEnv* env, jobject,
                                                             jobjectArray directories, jstring path,
                                                             jboolean locked) {
    std::vector<std::string> roots;
    if (!readStrings(env, directories, roots)) return JNI_FALSE;
    const char* text = env->GetStringUTFChars(path, nullptr);
    if (!text) return JNI_FALSE;
    const bool success = evcam::lockPlaybackVideo(roots, text, locked);
    env->ReleaseStringUTFChars(path, text);
    return success;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_io_github_hyird_evcam_media_jni_NativePlayback_takeRemoved(JNIEnv* env, jobject) {
    std::vector<std::string> paths;
    if (!evcam::takeRemovedVideos(paths)) return nullptr;
    const auto type = env->FindClass("java/lang/String");
    if (!type) return nullptr;
    const auto result = env->NewObjectArray(static_cast<jsize>(paths.size()), type, nullptr);
    if (!result) return nullptr;
    jsize i = 0;
    for (const auto& path : paths) {
        const auto text = env->NewStringUTF(path.c_str());
        if (!text) return nullptr;
        env->SetObjectArrayElement(result, i++, text);
        env->DeleteLocalRef(text);
        if (env->ExceptionCheck()) return nullptr;
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_hyird_evcam_media_jni_NativePlayback_recover(JNIEnv* env, jobject, jobjectArray directories) {
    try {
        std::vector<std::string> roots;
        if (readStrings(env, directories, roots)) evcam::recoverRecordings(roots);
    } catch (const std::exception& error) {
        evcam::logWarn("Recovery aborted: %s", error.what());
    }
}
