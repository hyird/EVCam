#pragma once

#include "playback/storage.h"

#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <ctime>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>

namespace evcam::writer {

// Publish within one directory without replacing a previously recorded file.
inline bool install(int dirfd, const char* staging, const char* target) {
    if (renameat2(dirfd, staging, dirfd, target, RENAME_NOREPLACE) == 0) return true;
    if (errno != ENOSYS && errno != EINVAL && errno != EOPNOTSUPP && errno != EPERM)
        return false;
    if (linkat(dirfd, staging, dirfd, target, 0) == 0) {
        unlinkat(dirfd, staging, 0);
        return true;
    }
    if (errno != EPERM && errno != EOPNOTSUPP && errno != EACCES) return false;

    // Emulated storage and FAT can lack both operations. Reserve the destination
    // exclusively, then replace only that reservation. No media is copied.
    const int reservation = openat(dirfd, target, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (reservation < 0) return false;
    const bool installed = renameat(dirfd, staging, dirfd, target) == 0;
    const int error = errno;
    if (!installed) unlinkat(dirfd, target, 0);
    close(reservation);
    errno = error;
    return installed;
}

// The drain thread owns both descriptors. Only lockCurrent() runs concurrently;
// it shares the short path transition with recovery, deletion and publication.
class SegmentFile {
public:
    SegmentFile() = default;
    SegmentFile(const SegmentFile&) = delete;
    SegmentFile& operator=(const SegmentFile&) = delete;
    ~SegmentFile() { discard(); }

    int fd() const { return fd_; }
    int indexFd() const { return indexFd_; }
    const std::string& path() const { return path_; }
    bool locked() const { return locked_.load(); }

    bool checkpoint() const {
        return matches(staging_, identity_) && TEMP_FAILURE_RETRY(fdatasync(fd_)) == 0 &&
               TEMP_FAILURE_RETRY(fdatasync(indexFd_)) == 0;
    }

    bool lockCurrent() {
        std::scoped_lock guard(stagingMutex());
        if (path_.empty() || !matches(active_ ? staging_ : path_, identity_)) return false;
        if (locked_) return true;
        if (!(active_ ? createVideoLock(path_) : setVideoLocked(path_, true))) return false;
        locked_ = true;
        return true;
    }

    bool create(const std::string& directory, int64_t wallMs) {
        const time_t seconds = wallMs / 1000;
        std::tm local{};
        char timestamp[16];
        if (!localtime_r(&seconds, &local) ||
            std::strftime(timestamp, sizeof(timestamp), "%Y%m%d_%H%M%S", &local) != 15) {
            errno = EOVERFLOW;
            return false;
        }
        stem_ = directory;
        if (!stem_.ends_with('/')) stem_ += '/';
        stem_ += timestamp;
        for (int suffix = 0; suffix <= 999; ++suffix) {
            auto candidate = name(suffix);
            auto staging = candidate + ".recording";
            auto index = staging + ".idx";
            std::scoped_lock guard(stagingMutex());
            if (!absent(candidate) || !absent(candidate + ".lock")) {
                if (errno == EEXIST) continue;
                return false;
            }
            constexpr int flags = O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC;
            fd_ = open(staging.c_str(), flags, 0644);
            if (fd_ < 0) {
                if (errno == EEXIST) continue;
                return false;
            }
            struct stat identity{};
            if (fstat(fd_, &identity) == 0) indexFd_ = open(index.c_str(), flags, 0600);
            if (indexFd_ < 0) {
                const int error = errno;
                if (matches(staging, identity)) unlink(staging.c_str());
                close(std::exchange(fd_, -1));
                if (error == EEXIST) continue;
                errno = error;
                return false;
            }
            suffix_ = suffix;
            path_ = std::move(candidate);
            staging_ = std::move(staging);
            index_ = std::move(index);
            identity_ = identity;
            locked_ = false;
            active_ = true;
            activateStaging(path_);
            return true;
        }
        errno = EEXIST;
        return false;
    }

    // Discard only an aborted start. Once writing begins, preserve both files
    // on failure, even if the storage is no longer mounted at the same path.
    void discard() { finish(false); }
    void retain() { finish(true); }

    // The muxer is stopped, flushed and independently validated by the caller.
    bool publish() {
        const bool closed = close(std::exchange(fd_, -1)) == 0;
        int error = errno;
        bool installed = false;
        std::string target;
        {
            std::scoped_lock guard(stagingMutex());
            if (closed) {
                installed = matches(staging_, identity_) && publishExclusive(target);
                error = errno;
            }
            retireStaging(path_);
            active_ = false;
            if (installed) {
                path_ = std::move(target);
                removeIndex();
            } else {
                path_.clear();
            }
        }
        close(std::exchange(indexFd_, -1));
        if (installed) {
            // Persist the rename and index removal where directory sync is
            // supported; some Android emulated storage providers reject it.
            const auto parent = path_.substr(0, path_.rfind('/'));
            const int dir = open(parent.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
            if (dir >= 0) {
                TEMP_FAILURE_RETRY(fsync(dir));
                close(dir);
            }
        } else {
            errno = error;
        }
        return installed;
    }

private:
    static bool matches(const std::string& path, const struct stat& identity) {
        struct stat current{};
        if (lstat(path.c_str(), &current) != 0) return false;
        if (S_ISREG(current.st_mode) && current.st_dev == identity.st_dev &&
            current.st_ino == identity.st_ino) return true;
        errno = ESTALE;
        return false;
    }

    static bool absent(const std::string& path) {
        struct stat entry{};
        if (lstat(path.c_str(), &entry) != 0) return errno == ENOENT;
        errno = EEXIST;
        return false;
    }

    std::string name(int suffix) const {
        if (!suffix) return stem_ + ".mp4";
        char ending[20];
        std::snprintf(ending, sizeof(ending), "_%03d.mp4", suffix);
        return stem_ + ending;
    }

    bool publishExclusive(std::string& target) {
        for (int suffix = suffix_; suffix <= 999; ++suffix) {
            const bool moved = suffix != suffix_;
            target = name(suffix);
            if (!absent(target) || (moved && (!absent(target + ".recording") ||
                                              !absent(target + ".recording.idx"))) ||
                ((moved || !locked_) && !absent(target + ".lock"))) {
                if (errno == EEXIST) continue;
                return false;
            }
            // Reserve protection *before* a new filename becomes visible. A
            // collision may belong to someone else, so leave its marker alone.
            if (moved && locked_ && !createVideoLock(target)) return false;
            if (install(AT_FDCWD, staging_.c_str(), target.c_str())) return true;
            if (errno != EEXIST) return false;
        }
        errno = EEXIST;
        return false;
    }

    void removeIndex() const {
        struct stat info{};
        if (fstat(indexFd_, &info) == 0 && matches(index_, info)) unlink(index_.c_str());
    }

    void finish(bool retain) {
        if (fd_ < 0) return;
        close(std::exchange(fd_, -1));
        {
            std::scoped_lock guard(stagingMutex());
            if (!retain && matches(staging_, identity_) && unlink(staging_.c_str()) == 0)
                removeIndex();
            retireStaging(path_);
            active_ = false;
            path_.clear();
        }
        close(std::exchange(indexFd_, -1));
    }

    int fd_ = -1, indexFd_ = -1, suffix_ = 0;
    struct stat identity_{};
    std::string stem_, staging_, index_, path_;
    std::atomic<bool> locked_{false};
    bool active_ = false;
};

}  // namespace evcam::writer
