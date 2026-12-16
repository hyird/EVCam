#pragma once

#include <unistd.h>

#include <array>
#include <cstddef>
#include <utility>

namespace evcam {

// One writer per GPU command stream. A later fence on that same context
// covers all earlier reads, even across swaps and encoder surface switches.
class ReleaseFence {
public:
    ReleaseFence() = default;
    ReleaseFence(const ReleaseFence&) = delete;
    ReleaseFence& operator=(const ReleaseFence&) = delete;
    ~ReleaseFence() { reset(); }

    int get() const { return fd_; }
    int take() { return std::exchange(fd_, -1); }
    void reset(int fd = -1) {
        if (fd_ >= 0) close(fd_);
        fd_ = fd;
    }

private:
    int fd_ = -1;
};

// Every image needs its own fd. Publish the batch only after all exports
// succeed: a failed draw must keep every reference until a safe CPU wait.
template<std::size_t N, class Export>
bool publishReadFences(const std::array<ReleaseFence*, N>& targets, Export exportFd) {
    std::array<ReleaseFence, N> pending;
    for (std::size_t i = 0; i < N; ++i) {
        if (!targets[i]) continue;
        const int fd = exportFd();
        if (fd < 0) return false;
        pending[i].reset(fd);
    }
    for (std::size_t i = 0; i < N; ++i) {
        if (targets[i]) targets[i]->reset(pending[i].take());
    }
    return true;
}

}  // namespace evcam
