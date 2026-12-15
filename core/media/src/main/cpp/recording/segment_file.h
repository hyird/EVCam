#pragma once

#include "playback/storage.h"

#include <cerrno>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <ctime>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>

namespace evcam::writer {

// 同时保留最终操作和触发兼容路径的原因，不能让清理操作改写故障诊断。
struct Publication {
    const char* operation;
    int error;
    int renameError = 0;
    int linkError = 0;
    explicit operator bool() const { return error == 0; }
};

inline bool sameFile(int dir, const char* name, const struct stat& opened,
                     nlink_t links = 1, off_t size = -1) {
    struct stat current{};
    if (fstatat(dir, name, &current, AT_SYMLINK_NOFOLLOW) != 0) return false;
    if (S_ISREG(current.st_mode) && current.st_nlink == links && current.st_dev == opened.st_dev &&
        current.st_ino == opened.st_ino && (size < 0 || current.st_size == size)) return true;
    errno = ESTALE;
    return false;
}

inline Publication install(int dir, const char* staging, const char* target, const struct stat& source) {
    if (!sameFile(dir, staging, source)) return {"stat-source", errno};
    if (renameat2(dir, staging, dir, target, RENAME_NOREPLACE) == 0) return {"renameat2", 0};
    const int renameError = errno;
    if (renameError != ENOSYS && renameError != EINVAL && renameError != EOPNOTSUPP && renameError != EPERM)
        return {"renameat2", renameError, renameError};
    if (linkat(dir, staging, dir, target, 0) == 0) {
        // 两个名字并存时回放会拒绝这个文件。撤销失败的发布时不能误删别人的目标。
        if (sameFile(dir, staging, source, 2) && unlinkat(dir, staging, 0) == 0)
            return {"linkat", 0, renameError};
        const int error = errno;
        if (sameFile(dir, target, source, 2)) unlinkat(dir, target, 0);
        return {"unlinkat-source", error, renameError};
    }
    const int linkError = errno;
    if (linkError != ENOSYS && linkError != EPERM && linkError != EOPNOTSUPP && linkError != EACCES)
        return {"linkat", linkError, renameError, linkError};

    // FAT、部分车机 FUSE 同时缺少前两种操作。持有排他创建的占位描述符，
    // 只替换或回滚仍指向它的空文件；从不以普通 rename 直接覆盖未知目标。
    const int reservation = openat(dir, target, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (reservation < 0) return {"openat-reserve", errno, renameError, linkError};
    struct stat reserved{};
    const bool identified = fstat(reservation, &reserved) == 0;
    Publication result{"stat-reserve", 0, renameError, linkError};
    if (!identified) result.error = errno;
    else if (!sameFile(dir, staging, source)) result = {"stat-source", errno, renameError, linkError};
    else if (!sameFile(dir, target, reserved, 1, 0)) result.error = errno;
    else result = {"renameat", renameat(dir, staging, dir, target) == 0 ? 0 : errno, renameError, linkError};
    if (!result && identified && sameFile(dir, target, reserved, 1, 0)) unlinkat(dir, target, 0);
    close(reservation);
    return result;
}

inline bool probePublication(const char* directory) {
    const int saved = errno;
    const int dir = open(directory, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dir < 0) return false;
    char staging[64], target[64];
    const auto nonce = static_cast<unsigned long long>(std::chrono::steady_clock::now().time_since_epoch().count());
    std::snprintf(staging, sizeof(staging), ".evcam-%d-%llx.tmp", getpid(), nonce);
    std::snprintf(target, sizeof(target), ".evcam-%d-%llx.ok", getpid(), nonce);
    const int file = openat(dir, staging, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    int error = file < 0 ? errno : 0;
    if (file >= 0) {
        struct stat info{};
        const auto count = TEMP_FAILURE_RETRY(write(file, "1", 1));
        if (count != 1) error = count < 0 ? errno : EIO;
        else if (TEMP_FAILURE_RETRY(fsync(file)) != 0) error = errno;
        if (fstat(file, &info) == 0) {
            if (!error) error = install(dir, staging, target, info).error;
            const char* owned = error ? staging : target;
            if ((!sameFile(dir, owned, info, 1, info.st_size) || unlinkat(dir, owned, 0) != 0) && !error)
                error = errno;
        } else if (!error) error = errno;
        if (close(file) != 0 && !error) error = errno;
    }
    close(dir);
    errno = error ? error : saved;
    return error == 0;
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
    Publication publish() {
        const auto base = path_.rfind('/') + 1;
        const auto parent = path_.substr(0, base - 1);
        std::string target;
        Publication result{"close-source", 0};
        if (close(std::exchange(fd_, -1)) != 0) result.error = errno;
        else {
            // 拔盘或换盘时，检查、占位和改名必须落在同一个目录实例。
            const int dir = open(parent.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
            if (dir < 0) result = {"open-directory", errno};
            else {
                result = publishExclusive(dir, base, target);
                if (result) {
                    removeIndex(dir, base);
                    TEMP_FAILURE_RETRY(fsync(dir));
                }
                close(dir);
            }
        }
        retireStaging(path_);
        if (result) path_ = std::move(target);
        else path_.clear();
        close(std::exchange(indexFd_, -1));
        if (!result) errno = result.error;
        return result;
    }

private:
    static bool matches(const std::string& path, const struct stat& identity) {
        return sameFile(AT_FDCWD, path.c_str(), identity);
    }

    static bool absent(const std::string& path, int dir = AT_FDCWD, size_t base = 0) {
        struct stat entry{};
        if (fstatat(dir, path.c_str() + base, &entry, AT_SYMLINK_NOFOLLOW) != 0) return errno == ENOENT;
        errno = EEXIST;
        return false;
    }

    std::string name(int suffix) const {
        if (!suffix) return stem_ + ".mp4";
        char ending[20];
        std::snprintf(ending, sizeof(ending), "_%03d.mp4", suffix);
        return stem_ + ending;
    }

    Publication publishExclusive(int dir, size_t base, std::string& target) {
        for (int suffix = suffix_; suffix <= 999; ++suffix) {
            const bool moved = suffix != suffix_;
            target = name(suffix);
            if (!absent(target, dir, base) || !absent(target + ".lock", dir, base) ||
                (moved && (!absent(target + ".recording", dir, base) ||
                           !absent(target + ".recording.idx", dir, base)))) {
                if (errno == EEXIST) continue;
                return {"stat-target", errno};
            }
            const auto result = install(dir, staging_.c_str() + base, target.c_str() + base, identity_);
            if (result.error != EEXIST) return result;
        }
        return {"select-target", EEXIST};
    }

    void removeIndex(int dir = AT_FDCWD, size_t base = 0) const {
        const char* name = index_.c_str() + base;
        struct stat info{};
        if (fstat(indexFd_, &info) == 0 && sameFile(dir, name, info, 1, info.st_size)) unlinkat(dir, name, 0);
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
