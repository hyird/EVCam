#pragma once

#include <cerrno>
#include <poll.h>
#include <unistd.h>

namespace evcam {

// Keep the CPU fallback well below a frame period. The caller owns the fd.
constexpr int kAcquireTimeoutMs = 5;

inline int pollAcquireFence(int fd, int timeoutMs) {
    pollfd pending{.fd = fd, .events = POLLIN, .revents = 0};
    const int result = TEMP_FAILURE_RETRY(poll(&pending, 1, timeoutMs));
    if (result < 0) return errno;
    if (result == 0) return ETIMEDOUT;
    // A failed sync file can signal POLLIN together with an error.
    if (pending.revents & POLLNVAL) return EBADF;
    return pending.revents == POLLIN ? 0 : EIO;
}

}  // namespace evcam
