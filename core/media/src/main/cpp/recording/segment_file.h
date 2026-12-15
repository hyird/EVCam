#pragma once

#include "playback/storage.h"

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <ctime>
#include <fcntl.h>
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

// The drain thread owns both descriptors. Recovery skips registered staging paths.
class SegmentFile {
public:
    SegmentFile() = default;
    SegmentFile(const SegmentFile&) = delete;
    SegmentFile& operator=(const SegmentFile&) = delete;
    SegmentFile(SegmentFile&& other) noexcept
        : fd_(std::exchange(other.fd_, -1)),
          indexFd_(std::exchange(other.indexFd_, -1)),
          suffix_(std::exchange(other.suffix_, 0)),
          preallocated_(std::exchange(other.preallocated_, false)),
          flushedEnd_(std::exchange(other.flushedEnd_, 0)),
          hintedEnd_(std::exchange(other.hintedEnd_, 0)),
          identity_(other.identity_),
          stem_(std::move(other.stem_)),
          staging_(std::move(other.staging_)),
          index_(std::move(other.index_)),
          path_(std::move(other.path_)) {}
    SegmentFile& operator=(SegmentFile&& other) noexcept {
        if (this != &other) {
            discard();
            fd_ = std::exchange(other.fd_, -1);
            indexFd_ = std::exchange(other.indexFd_, -1);
            suffix_ = std::exchange(other.suffix_, 0);
            preallocated_ = std::exchange(other.preallocated_, false);
            flushedEnd_ = std::exchange(other.flushedEnd_, 0);
            hintedEnd_ = std::exchange(other.hintedEnd_, 0);
            identity_ = other.identity_;
            stem_ = std::move(other.stem_);
            staging_ = std::move(other.staging_);
            index_ = std::move(other.index_);
            path_ = std::move(other.path_);
        }
        return *this;
    }
    ~SegmentFile() { discard(); }

    int fd() const { return fd_; }
    int indexFd() const { return indexFd_; }
    const std::string& path() const { return path_; }

    // Wait only for the previous window while starting asynchronous writeback on
    // new dirty pages, avoiding multi-hundred-ms full-file stalls on USB flash.
    bool checkpoint() {
        if (!matches(staging_, identity_)) return false;
#if defined(__linux__) || defined(__ANDROID__)
        struct stat current{};
        if (fstat(fd_, &current) != 0) return false;
        const off_t end = current.st_size;
        if (flushedEnd_ > 0 &&
            TEMP_FAILURE_RETRY(sync_file_range(fd_, 0, flushedEnd_, SYNC_FILE_RANGE_WAIT_BEFORE |
                                               SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER)) != 0) {
            if (errno != ENOSYS && errno != EINVAL && errno != EOPNOTSUPP) return false;
            return fullSync();
        }
        if (end > flushedEnd_ &&
            TEMP_FAILURE_RETRY(sync_file_range(fd_, flushedEnd_, end - flushedEnd_, SYNC_FILE_RANGE_WRITE)) != 0) {
            if (errno != ENOSYS && errno != EINVAL && errno != EOPNOTSUPP) return false;
            return fullSync();
        }
        flushedEnd_ = hintedEnd_ = end;
        if (TEMP_FAILURE_RETRY(sync_file_range(indexFd_, 0, 0, SYNC_FILE_RANGE_WRITE)) != 0 &&
            errno != ENOSYS && errno != EINVAL && errno != EOPNOTSUPP) {
            return false;
        }
        return true;
#else
        return fullSync();
#endif
    }

    bool create(const std::string& directory, int64_t wallMs, int64_t preallocateBytes = 0) {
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
            if (!absent(candidate) || !absent(candidate + ".lock")) {
                if (errno == EEXIST) continue;
                return false;
            }
            if (!activateStaging(candidate)) continue;
            constexpr int flags = O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC;
            fd_ = open(staging.c_str(), flags, 0644);
            if (fd_ < 0) {
                const int error = errno;
                retireStaging(candidate);
                if (error == EEXIST) continue;
                errno = error;
                return false;
            }
            struct stat identity{};
            if (fstat(fd_, &identity) == 0) indexFd_ = open(index.c_str(), flags, 0600);
            if (indexFd_ < 0) {
                const int error = errno;
                if (matches(staging, identity)) unlink(staging.c_str());
                close(std::exchange(fd_, -1));
                retireStaging(candidate);
                if (error == EEXIST) continue;
                errno = error;
                return false;
            }
            preallocated_ = false;
#if defined(__linux__) || defined(__ANDROID__)
            if (preallocateBytes > 0 &&
                TEMP_FAILURE_RETRY(fallocate(fd_, FALLOC_FL_KEEP_SIZE, 0,
                                             static_cast<off_t>(preallocateBytes))) == 0) {
                preallocated_ = true;
            }
#else
            (void)preallocateBytes;
#endif
            suffix_ = suffix;
            flushedEnd_ = hintedEnd_ = 0;
            path_ = std::move(candidate);
            staging_ = std::move(staging);
            index_ = std::move(index);
            identity_ = identity;
            return true;
        }
        errno = EEXIST;
        return false;
    }

    // Release unused unwritten extents reserved with FALLOC_FL_KEEP_SIZE before final fsync.
    void trimPreallocation() {
        if (!preallocated_ || fd_ < 0) return;
        struct stat current{};
        if (fstat(fd_, &current) == 0 && current.st_size > 0) {
            (void)TEMP_FAILURE_RETRY(ftruncate(fd_, current.st_size));
        }
        preallocated_ = false;
    }

    void hintWriteback(int64_t minStepBytes = 512 << 10) {
#if defined(__linux__) || defined(__ANDROID__)
        struct stat current{};
        if (fd_ < 0 || fstat(fd_, &current) != 0 || current.st_size - hintedEnd_ < minStepBytes) return;
        if (TEMP_FAILURE_RETRY(sync_file_range(fd_, hintedEnd_, current.st_size - hintedEnd_,
                                               SYNC_FILE_RANGE_WRITE)) == 0) {
            hintedEnd_ = current.st_size;
        }
#else
        (void)minStepBytes;
#endif
    }

    // Discard only an aborted start. Once writing begins, preserve both files
    // on failure, even if the storage is no longer mounted at the same path.
    void discard() { finish(false); }
    void retain() { finish(true); }

    // The muxer is stopped, flushed and independently validated by the caller.
    bool publish() {
        const bool closed = close(std::exchange(fd_, -1)) == 0;
        int error = errno;
        std::string target;
        const bool installed = closed && matches(staging_, identity_) && publishExclusive(target);
        if (closed) error = errno;
        if (installed) removeIndex();
        retireStaging(path_);
        if (installed) path_ = std::move(target);
        else path_.clear();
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
            if (!absent(target) || !absent(target + ".lock") ||
                (moved && (!absent(target + ".recording") || !absent(target + ".recording.idx")))) {
                if (errno == EEXIST) continue;
                return false;
            }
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
        if (!retain && matches(staging_, identity_) && unlink(staging_.c_str()) == 0)
            removeIndex();
        retireStaging(path_);
        path_.clear();
        close(std::exchange(indexFd_, -1));
    }

    bool fullSync() const {
        return TEMP_FAILURE_RETRY(fdatasync(fd_)) == 0 && TEMP_FAILURE_RETRY(fdatasync(indexFd_)) == 0;
    }

    int fd_ = -1, indexFd_ = -1, suffix_ = 0;
    bool preallocated_ = false;
    off_t flushedEnd_ = 0, hintedEnd_ = 0;
    struct stat identity_{};
    std::string stem_, staging_, index_, path_;
};

}  // namespace evcam::writer
