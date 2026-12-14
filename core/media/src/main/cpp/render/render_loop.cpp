#include "render_loop.h"

#include "log.h"

#include <android/looper.h>
#include <sys/eventfd.h>
#include <sys/timerfd.h>
#include <unistd.h>

#include <cerrno>
#include <cstdint>
#include <cstring>

namespace evcam {

RenderLoop::RenderLoop(JNIEnv* env) : env_(env) {
    type_ = env->FindClass("android/os/Looper");
    if (!type_) return;
    const auto prepare = env->GetStaticMethodID(type_, "prepare", "()V");
    const auto current = env->GetStaticMethodID(type_, "myLooper", "()Landroid/os/Looper;");
    loop_ = env->GetStaticMethodID(type_, "loop", "()V");
    quit_ = env->GetMethodID(type_, "quit", "()V");
    if (env->ExceptionCheck()) return;
    env->CallStaticVoidMethod(type_, prepare);
    if (env->ExceptionCheck()) return;
    const auto local = env->CallStaticObjectMethod(type_, current);
    if (!local || env->ExceptionCheck()) return;
    queue_ = ALooper_forThread();
    wakeFd_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    timerFd_ = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (!queue_ || wakeFd_ < 0 || timerFd_ < 0) return;
    for (int fd : {wakeFd_, timerFd_}) {
        if (ALooper_addFd(queue_, fd, ALOOPER_POLL_CALLBACK, ALOOPER_EVENT_INPUT, receive, this) != 1) return;
    }
    looper_ = env->NewGlobalRef(local);
}

RenderLoop::~RenderLoop() {
    for (int fd : {wakeFd_, timerFd_}) {
        if (fd < 0) continue;
        if (queue_) ALooper_removeFd(queue_, fd);
        close(fd);
    }
    if (looper_) env_->DeleteGlobalRef(looper_);
    if (env_->ExceptionCheck()) {
        env_->ExceptionDescribe();
        env_->ExceptionClear();
    }
}

void RenderLoop::run(const std::function<bool()>& dispatch) {
    dispatch_ = &dispatch;
    env_->CallStaticVoidMethod(type_, loop_);
    dispatch_ = nullptr;
}

int RenderLoop::receive(int fd, int, void* context) {
    auto& self = *static_cast<RenderLoop*>(context);
    uint64_t count;
    if (TEMP_FAILURE_RETRY(read(fd, &count, sizeof(count))) != sizeof(count)) return 1;
    if (fd == self.timerFd_) self.armed_ = Time::max();
    if (!(*self.dispatch_)()) {
        self.env_->CallVoidMethod(self.looper_, self.quit_);
        return 0;
    }
    return 1;
}

void RenderLoop::arm(Time deadline) {
    // Normal arrivals only move deadlines later. Recheck at the old deadline
    // instead of performing a timer syscall on every camera frame.
    if (deadline >= armed_) return;
    const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(deadline.time_since_epoch()).count();
    itimerspec timer{};
    timer.it_value.tv_sec = ns / 1'000'000'000;
    timer.it_value.tv_nsec = ns % 1'000'000'000;
    if (timerfd_settime(timerFd_, TFD_TIMER_ABSTIME, &timer, nullptr) == 0) armed_ = deadline;
    else setError("Cannot arm input expiry: %s", strerror(errno));
}

void RenderLoop::wake() const {
    const uint64_t one = 1;
    if (TEMP_FAILURE_RETRY(write(wakeFd_, &one, sizeof(one))) < 0 && errno != EAGAIN)
        setError("Cannot wake render loop: %s", strerror(errno));
}

}  // namespace evcam
