#pragma once

#include <cstdint>
#include <functional>
#include <sys/stat.h>

namespace evcam {

// A single synchronous preparation owns this grant. The callback consults the
// live owner, not the cancellation state at the time of the space probe.
struct CleanupAuthority {
    dev_t device;
    ino_t inode;
    int64_t target;
    std::function<bool()> active;

    bool matches(const struct stat& directory) const {
        return S_ISDIR(directory.st_mode) && directory.st_dev == device && directory.st_ino == inode;
    }
};

}  // namespace evcam
