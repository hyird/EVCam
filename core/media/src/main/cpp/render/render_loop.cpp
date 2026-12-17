#include "render_loop.h"

#include "diagnostics/log.h"

#include <android/looper.h>
#include <sys/timerfd.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstring>

namespace evcam {

namespace {
constexpr int kTimer = 1;
}

RenderLoop::RenderLoop() {
    queue_ = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
    if (!queue_) {
        setError("Cannot prepare native render looper");
        return;
    }
    timerFd_ = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (timerFd_ < 0) {
        setError("Cannot create render timer: %s", strerror(errno));
        return;
    }
    ready_ = ALooper_addFd(queue_, timerFd_, kTimer, ALOOPER_EVENT_INPUT, nullptr, nullptr) == 1;
    if (!ready_) setError("Cannot register render timer");
}

RenderLoop::~RenderLoop() {
    if (ready_) ALooper_removeFd(queue_, timerFd_);
    if (timerFd_ >= 0) close(timerFd_);
}

bool RenderLoop::poll() {
    int events = 0;
    const int result = ALooper_pollOnce(-1, nullptr, &events, nullptr);
    if (result == ALOOPER_POLL_ERROR) {
        setError("Native render looper poll failed");
        return false;
    }
    std::scoped_lock lock(timerMutex_);
    if (timerError_) {
        setError("Cannot arm render timer: %s", strerror(timerError_));
        return false;
    }
    // ALooper_wake may be coalesced with any other event. Always dispatch.
    if (result != kTimer) return true;
    if (events & (ALOOPER_EVENT_ERROR | ALOOPER_EVENT_HANGUP | ALOOPER_EVENT_INVALID)) {
        setError("Render timer failed (events=0x%x)", events);
        return false;
    }
    uint64_t count = 0;
    const auto bytes = TEMP_FAILURE_RETRY(read(timerFd_, &count, sizeof(count)));
    if (bytes < 0 && errno == EAGAIN) return true;  // Rearmed before we took the lock.
    if (bytes != sizeof(count)) {
        setError("Cannot read render timer: %s", bytes < 0 ? strerror(errno) : "short read");
        return false;
    }
    armed_ = Time::max();
    coalesceArmed_ = false;
    return true;
}

void RenderLoop::arm(Time deadline, bool coalesce) {
    std::scoped_lock lock(timerMutex_);
    // Normal arrivals only push health deadlines later. Rearm only when moving
    // earlier, or when replacing an already-satisfied coalesce micro-window.
    if (deadline >= armed_ && !(coalesceArmed_ && !coalesce)) return;
    itimerspec timer{};
    if (deadline != Time::max()) {
        const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(deadline.time_since_epoch()).count();
        timer.it_value.tv_sec = std::max<int64_t>(0, ns / 1'000'000'000);
        timer.it_value.tv_nsec = std::max<int64_t>(0, ns % 1'000'000'000);
        if (timer.it_value.tv_sec == 0 && timer.it_value.tv_nsec == 0) timer.it_value.tv_nsec = 1;
    }
    if (timerfd_settime(timerFd_, TFD_TIMER_ABSTIME, &timer, nullptr) == 0) {
        armed_ = deadline;
        coalesceArmed_ = coalesce;
    } else {
        timerError_ = errno;
        wake();
    }
}

void RenderLoop::wake() const {
    ALooper_wake(queue_);
}

}  // namespace evcam
