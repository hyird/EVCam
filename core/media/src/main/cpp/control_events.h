#pragma once

#include <cerrno>
#include <cstdint>
#include <fcntl.h>
#include <sys/eventfd.h>
#include <unistd.h>

namespace evcam {

// An edge invalidates the control snapshot. The kernel coalesces bursts;
// the state itself stays with its synchronized owner, not in a second queue.
class ControlEvents final {
public:
    ControlEvents() = default;
    ControlEvents(const ControlEvents&) = delete;
    ControlEvents& operator=(const ControlEvents&) = delete;
    ~ControlEvents() { if (fd_ >= 0) close(fd_); }

    // The MessageQueue owns this duplicate independently of a retiring writer.
    int subscribe() const { return fd_ < 0 ? -1 : fcntl(fd_, F_DUPFD_CLOEXEC, 0); }

    void notify() const noexcept {
        if (fd_ < 0) return;
        const auto saved = errno;
        constexpr uint64_t one = 1;
        // EAGAIN means a wake is already pending. Sampling remains the watchdog.
        while (write(fd_, &one, sizeof(one)) < 0 && errno == EINTR) {}
        errno = saved;
    }

private:
    const int fd_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
};

}  // namespace evcam
