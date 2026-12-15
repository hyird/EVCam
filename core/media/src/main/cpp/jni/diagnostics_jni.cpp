#include "diagnostics/log.h"

#include <jni.h>

extern "C" JNIEXPORT jint JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_openLogReader(JNIEnv*, jobject) {
    return evcam::openLogReader();
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_getLastError(JNIEnv* env, jobject) {
    return env->NewStringUTF(evcam::lastError().c_str());
}
