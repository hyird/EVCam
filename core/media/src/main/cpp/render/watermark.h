#pragma once

#include "gl.h"

#include <jni.h>

namespace evcam {

// The class is borrowed only during synchronous encoder startup. The worker
// keeps its own JNI local references until it detaches from the VM.
struct WatermarkSource {
    JavaVM* vm;
    jclass type;
};

class Watermark {
public:
    bool initialize(JNIEnv* env, jclass type, int width, int height);
    bool drawTime(JNIEnv* env);
    void release();

private:
    bool upload(JNIEnv* env, jlong wallMs);
    jobject source_ = nullptr;
    jmethodID draw_ = nullptr;
    GLuint texture_ = 0, program_ = 0;
    int width_ = 0, height_ = 0;
    int64_t second_ = -1;
    geometry::Quad quad_{};
};

}  // namespace evcam
