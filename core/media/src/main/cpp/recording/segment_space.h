#pragma once

#include "playback/storage.h"

#include <cerrno>
#include <string>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

namespace evcam::writer {

// Directory walks and rolling deletion belong to the storage coroutine. The
// muxer only revalidates current free space; a stale plan is never a permit.
inline bool checkSpace(const std::string& directory, int64_t target, bool allowCleanup,
                       const std::string& protectedPath = {}, CleanupResult* cleanupOut = nullptr) {
    const char* path = directory.c_str();
    struct stat attributes{};
    struct statvfs space{};
    if (stat(path, &attributes) != 0 || access(path, W_OK | X_OK) != 0 || statvfs(path, &space) != 0)
        return false;
    if (!S_ISDIR(attributes.st_mode)) {
        errno = ENOTDIR;
        return false;
    }
    const uint64_t blockSize = space.f_frsize ? space.f_frsize : space.f_bsize;
    if (!blockSize) {
        errno = EIO;
        return false;
    }
    const uint64_t blocks = 1 + (target - 1) / blockSize;
    if (space.f_bavail >= blocks) return true;
    if (allowCleanup && space.f_blocks >= blocks) {
        const auto cleaned = cleanupStorage(directory, target, protectedPath);
        if (cleanupOut) *cleanupOut = cleaned;
        if (cleaned.available >= target) return true;
    }
    errno = ENOSPC;
    return false;
}

}  // namespace evcam::writer
