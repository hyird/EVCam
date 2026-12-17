#pragma once

#include "storage/cleanup_authority.h"
#include "storage/storage.h"

#include <cerrno>
#include <string>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>
#include <utility>

namespace evcam::writer {

struct SpaceProbe {
    enum Status { Failed, Ready, Shortfall } status = Failed;
    dev_t device{};
    ino_t inode{};
};

// A read-only observation. Only a shortfall on a large enough volume can
// become a reclamation request; an I/O error is never permission to delete.
inline SpaceProbe probeSpace(const std::string& directory, int64_t target) {
    const char* path = directory.c_str();
    struct stat attributes{};
    struct statvfs space{};
    if (stat(path, &attributes) != 0 || access(path, W_OK | X_OK) != 0 || statvfs(path, &space) != 0)
        return {};
    if (!S_ISDIR(attributes.st_mode)) {
        errno = ENOTDIR;
        return {};
    }
    const uint64_t blockSize = space.f_frsize ? space.f_frsize : space.f_bsize;
    if (!blockSize) {
        errno = EIO;
        return {};
    }
    const uint64_t blocks = target > 0 ? 1 + (target - 1) / blockSize : 0;
    if (space.f_bavail >= blocks) return {SpaceProbe::Ready};
    errno = ENOSPC;
    if (space.f_blocks < blocks) return {};
    return {SpaceProbe::Shortfall, attributes.st_dev, attributes.st_ino};
}

// The muxer and speculative segment worker have no deletion capability.
inline bool checkSpace(const std::string& directory, int64_t target) {
    return probeSpace(directory, target).status == SpaceProbe::Ready;
}

inline bool prepareSpace(const std::string& directory, int64_t target, int64_t reserved,
                         const std::string& protectedPath, std::function<bool()> active, CleanupResult& cleanup) {
    const auto probe = probeSpace(directory, target);
    if (probe.status != SpaceProbe::Shortfall) return probe.status == SpaceProbe::Ready;
    // target includes the next segment even when loop recording is disabled.
    if (reserved <= 0 || !active) return false;
    const CleanupAuthority authority{probe.device, probe.inode, target, std::move(active)};
    cleanup = cleanupStorage(directory, authority, protectedPath);
    if (cleanup.available >= target) return true;
    errno = ENOSPC;
    return false;
}

}  // namespace evcam::writer
