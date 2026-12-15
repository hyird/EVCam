#include "render_loop.h"

#include "diagnostics/log.h"

#include <android/looper.h>
#include <sys/eventfd.h>
#include <sys/timerfd.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstring>

namespace evcam {

RenderLoop::RenderLoop() {
    queue_ = ALooper_prepare(0);
    wakeFd_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    timerFd_ = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (!queue_ || wakeFd_ < 0 || timerFd_ < 0) return;
    for (int fd : {wakeFd_, timerFd_}) {
        if (ALooper_addFd(queue_, fd, ALOOPER_POLL_CALLBACK, ALOOPER_EVENT_INPUT, receive, this) != 1) return;
    }
    ready_ = true;
}

RenderLoop::~RenderLoop() {
    for (int fd : {wakeFd_, timerFd_}) {
        if (fd < 0) continue;
        if (queue_) ALooper_removeFd(queue_, fd);
        close(fd);
    }
}

void RenderLoop::run(const std::function<bool()>& dispatch) {
    dispatch_ = &dispatch;
    running_ = true;
    while (running_) {
        if (ALooper_pollOnce(-1, nullptr, nullptr, nullptr) == ALOOPER_POLL_ERROR) break;
    }
    dispatch_ = nullptr;
}

int RenderLoop::receive(int fd, int, void* context) {
    auto& self = *static_cast<RenderLoop*>(context);
    uint64_t count = 0;
    if (TEMP_FAILURE_RETRY(read(fd, &count, sizeof(count))) != sizeof(count)) return 1;
    if (fd == self.timerFd_) {
        std::scoped_lock lock(self.timerMutex_);
        self.armed_ = Time::max();
        self.coalesceArmed_ = false;
    }
    if (!self.running_) return 0;
    if (!(*self.dispatch_)()) {
        self.running_ = false;
        return 0;
    }
    return 1;
}

void RenderLoop::arm(Time deadline, bool coalesce) {
    std::scoped_lock lock(timerMutex_);
    // Normal arrivals only push health deadlines later. Rearm only when moving
    // earlier, or when replacing an already-satisfied coalesce micro-window.
    if (deadline >= armed_ && !(coalesceArmed_ && !coalesce)) return;
    if (deadline == Time::max()) {
        itimerspec disarm{};
        if (timerfd_settime(timerFd_, TFD_TIMER_ABSTIME, &disarm, nullptr) == 0) {
            armed_ = Time::max();
            coalesceArmed_ = false;
        }
        return;
    }
    const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(deadline.time_since_epoch()).count();
    itimerspec timer{};
    timer.it_value.tv_sec = std::max<int64_t>(0, ns / 1'000'000'000);
    timer.it_value.tv_nsec = std::max<int64_t>(0, ns % 1'000'000'000);
    if (timer.it_value.tv_sec == 0 && timer.it_value.tv_nsec == 0) timer.it_value.tv_nsec = 1;
    if (timerfd_settime(timerFd_, TFD_TIMER_ABSTIME, &timer, nullptr) == 0) {
        armed_ = deadline;
        coalesceArmed_ = coalesce;
    } else {
        setError("Cannot arm render timer: %s", strerror(errno));
    }
}

void RenderLoop::wake() const {
    const uint64_t one = 1;
    if (TEMP_FAILURE_RETRY(write(wakeFd_, &one, sizeof(one))) < 0 && errno != EAGAIN)
        setError("Cannot wake render loop: %s", strerror(errno));
}

}  // namespace evcam
