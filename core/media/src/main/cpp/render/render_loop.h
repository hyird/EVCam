#pragma once

#include <chrono>
#include <functional>
#include <mutex>

struct ALooper;

namespace evcam {

// Pure native ALooper driving the EGL render thread via eventfd and timerfd,
// with zero JVM attachment or Java Looper reflection.
class RenderLoop final {
public:
    using Time = std::chrono::steady_clock::time_point;
    RenderLoop();
    ~RenderLoop();
    RenderLoop(const RenderLoop&) = delete;
    RenderLoop& operator=(const RenderLoop&) = delete;

    bool ready() const { return ready_; }
    void run(const std::function<bool()>& dispatch);
    void arm(Time deadline, bool coalesce = false);
    // Safe to call from camera listener and control threads while alive.
    void wake() const;

private:
    static int receive(int fd, int events, void* context);

    ALooper* queue_ = nullptr;
    int wakeFd_ = -1, timerFd_ = -1;
    bool ready_ = false, running_ = false;
    std::mutex timerMutex_;
    Time armed_ = Time::max();
    bool coalesceArmed_ = false;
    const std::function<bool()>* dispatch_ = nullptr;
};

}  // namespace evcam
