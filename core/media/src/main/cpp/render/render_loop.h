#pragma once

#include <jni.h>

#include <chrono>
#include <functional>

struct ALooper;

namespace evcam {

// SurfaceTexture requires an Android Looper. Run it on the EGL owner itself;
// native control and codec completions wake the same queue through eventfd.
class RenderLoop final {
public:
    using Time = std::chrono::steady_clock::time_point;
    explicit RenderLoop(JNIEnv* env);
    ~RenderLoop();
    RenderLoop(const RenderLoop&) = delete;
    RenderLoop& operator=(const RenderLoop&) = delete;

    jobject looper() const { return looper_; }
    void run(const std::function<bool()>& dispatch);
    void arm(Time deadline);
    // The only operation also called by other threads. Its lifetime is bounded by join().
    void wake() const;

private:
    static int receive(int fd, int events, void* context);
    JNIEnv* const env_;
    ALooper* queue_ = nullptr;
    jclass type_ = nullptr;
    jobject looper_ = nullptr;
    jmethodID loop_ = nullptr, quit_ = nullptr;
    int wakeFd_ = -1, timerFd_ = -1;
    Time armed_ = Time::max();
    const std::function<bool()>* dispatch_ = nullptr;
};

}  // namespace evcam
