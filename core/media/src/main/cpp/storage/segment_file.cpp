#include "segment_file.h"

#include "segment_name.h"
#include "staged_video.h"

#include <cerrno>
#include <ctime>
#include <fcntl.h>
#include <optional>
#include <unistd.h>
#include <utility>

namespace evcam::writer {
namespace {

bool timestampAt(int64_t wallMs, char (&timestamp)[16]) {
    const time_t seconds = wallMs / 1000;
    std::tm local{};
    if (localtime_r(&seconds, &local) &&
        std::strftime(timestamp, sizeof(timestamp), "%Y%m%d_%H%M%S", &local) == 15) return true;
    errno = EOVERFLOW;
    return false;
}

bool currentDirectory(int fd, const std::string& path) {
    struct stat held{}, live{};
    if (fstat(fd, &held) != 0 || lstat(path.c_str(), &live) != 0) return false;
    if (S_ISDIR(live.st_mode) && held.st_dev == live.st_dev && held.st_ino == live.st_ino) return true;
    errno = ESTALE;
    return false;
}

}  // namespace

SegmentFile::SegmentFile(SegmentFile&& other) noexcept {
    *this = std::move(other);
}

SegmentFile& SegmentFile::operator=(SegmentFile&& other) noexcept {
    if (this != &other) {
        discard();
        directoryFd_ = std::exchange(other.directoryFd_, -1);
        fd_ = std::exchange(other.fd_, -1);
        indexFd_ = std::exchange(other.indexFd_, -1);
        suffix_ = std::exchange(other.suffix_, 0);
        preallocated_ = std::exchange(other.preallocated_, false);
        flushedEnd_ = std::exchange(other.flushedEnd_, 0);
        hintedEnd_ = std::exchange(other.hintedEnd_, 0);
        identity_ = other.identity_;
        published_ = std::exchange(other.published_, std::nullopt);
        stem_ = std::move(other.stem_);
        staging_ = std::move(other.staging_);
        index_ = std::move(other.index_);
        path_ = std::move(other.path_);
    }
    return *this;
}

SegmentFile::~SegmentFile() { discard(); }

bool SegmentFile::create(const std::string& directory, int64_t wallMs, int64_t preallocateBytes) {
    published_.reset();
    char timestamp[16];
    if (!timestampAt(wallMs, timestamp)) return false;
    stem_ = directory;
    if (!stem_.ends_with('/')) stem_ += '/';
    const auto base = stem_.size();
    stem_ += timestamp;
    // A remount between the two exclusive opens must not split the pair.
    directoryFd_ = open(directory.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (directoryFd_ < 0) return false;
    const auto fail = [this](int error) {
        close(std::exchange(directoryFd_, -1));
        errno = error;
        return false;
    };
    for (int suffix = 0; suffix <= storage::kMaxSuffix; ++suffix) {
        auto candidate = storage::segmentName(stem_, suffix);
        if (!storage::targetAvailable(directoryFd_, candidate.c_str() + base, false)) {
            if (errno == EEXIST) continue;
            return fail(errno);
        }
        auto staging = candidate + ".recording";
        auto index = staging + ".idx";
        if (!activateStaging(candidate)) continue;
        constexpr int flags = O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC;
        fd_ = openat(directoryFd_, staging.c_str() + base, flags, 0644);
        if (fd_ < 0) {
            const int error = errno;
            retireStaging(candidate);
            if (error == EEXIST) continue;
            return fail(error);
        }
        struct stat identity{};
        if (fstat(fd_, &identity) == 0)
            indexFd_ = openat(directoryFd_, index.c_str() + base, flags, 0600);
        if (indexFd_ < 0) {
            const int error = errno;
            const char* name = staging.c_str() + base;
            if (sameFile(directoryFd_, name, identity, 1, 0)) unlinkat(directoryFd_, name, 0);
            close(std::exchange(fd_, -1));
            retireStaging(candidate);
            if (error == EEXIST) continue;
            return fail(error);
        }
        preallocated_ = false;
        if (preallocateBytes > 0) preallocate(preallocateBytes);
        suffix_ = suffix;
        flushedEnd_ = hintedEnd_ = 0;
        path_ = std::move(candidate);
        staging_ = std::move(staging);
        index_ = std::move(index);
        identity_ = identity;
        return true;
    }
    return fail(EEXIST);
}

bool SegmentFile::reusable(const std::string& directory, int64_t wallMs) const {
    if (fd_ < 0) return false;
    char timestamp[16];
    const auto base = path_.rfind('/') + 1;
    if (!timestampAt(wallMs, timestamp) || stem_.compare(base, 15, timestamp) != 0 ||
        base != directory.size() + !directory.ends_with('/') || !stem_.starts_with(directory) ||
        !currentDirectory(directoryFd_, directory)) return false;
    struct stat index{};
    return sameFile(directoryFd_, staging_.c_str() + base, identity_, 1, 0) &&
           fstat(indexFd_, &index) == 0 && sameFile(directoryFd_, index_.c_str() + base, index, 1, 0);
}

void SegmentFile::preallocate(int64_t bytes) {
#if defined(__linux__) || defined(__ANDROID__)
    preallocated_ = TEMP_FAILURE_RETRY(fallocate(fd_, FALLOC_FL_KEEP_SIZE, 0, static_cast<off_t>(bytes))) == 0;
#else
    (void)bytes;
#endif
}

// Wait only for the previous window while starting asynchronous writeback on
// new dirty pages, avoiding multi-hundred-ms full-file stalls on USB flash.
bool SegmentFile::checkpoint() {
    if (!sameFile(AT_FDCWD, staging_.c_str(), identity_)) return false;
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

// Release unused unwritten extents reserved with FALLOC_FL_KEEP_SIZE before final fsync.
void SegmentFile::trimPreallocation() {
    if (!preallocated_ || fd_ < 0) return;
    struct stat current{};
    if (fstat(fd_, &current) == 0 && current.st_size > 0) {
        (void)TEMP_FAILURE_RETRY(ftruncate(fd_, current.st_size));
    }
    preallocated_ = false;
}

void SegmentFile::hintWriteback(int64_t minStepBytes) {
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

void SegmentFile::discard() { finish(false); }
void SegmentFile::discardUnused() { finish(false, true); }
void SegmentFile::retain() { finish(true); }

Publication SegmentFile::publish() {
    const auto base = path_.rfind('/') + 1;
    const auto parent = path_.substr(0, base - 1);
    std::string target;
    Publication result{"stat-source", 0};
    if (fstat(fd_, &identity_) != 0) result.error = errno;
    else if (identity_.st_size <= 0) result = {"empty-source", EINVAL};
    if (close(std::exchange(fd_, -1)) != 0 && result) result = {"close-source", errno};
    // 拔盘或换盘时，检查、占位和改名必须落在同一个目录实例。
    if (result && !currentDirectory(directoryFd_, parent)) result = {"stat-directory", errno};
    if (result) result = publishExclusive(directoryFd_, base, target);
    if (result) {
        // Capture ctime after installation and link cleanup, through the very
        // directory we committed to. A lost identity only drops the cover.
        struct stat directory{}, installed{};
        if (fstat(directoryFd_, &directory) == 0 &&
            fstatat(directoryFd_, target.c_str() + base, &installed, AT_SYMLINK_NOFOLLOW) == 0 &&
            S_ISREG(installed.st_mode) && installed.st_nlink == 1 && unchanged(identity_, installed)) {
            published_ = storage::identityOf(directory, installed);
        }
    }
    close(std::exchange(directoryFd_, -1));
    retireStaging(path_);
    if (result.installed()) path_ = std::move(target);
    else path_.clear();
    close(std::exchange(indexFd_, -1));
    if (!result) errno = result.error;
    return result;
}

Publication SegmentFile::publishExclusive(int dir, size_t base, std::string& target) {
    struct stat journal{};
    if (TEMP_FAILURE_RETRY(fsync(indexFd_)) != 0) return {"fsync-index", errno};
    if (fstat(indexFd_, &journal) != 0) return {"stat-index", errno};
    const auto name = path_.substr(base);
    for (int suffix = suffix_; suffix <= storage::kMaxSuffix; ++suffix) {
        const bool moved = suffix != suffix_;
        target = storage::segmentName(stem_, suffix);
        std::optional<storage::StagingClaim> redirected;
        if (moved && !redirected.emplace(target)) continue;
        if (!storage::targetAvailable(dir, target.c_str() + base, moved)) {
            if (errno == EEXIST) continue;
            return {"stat-target", errno};
        }
        const auto result = install(dir, name, target.c_str() + base, identity_, &journal);
        if (result.installed() || result.error != EEXIST) return result;
    }
    return {"select-target", EEXIST};
}

void SegmentFile::removeIndex(int dir, size_t base, bool emptyOnly) const {
    const char* name = index_.c_str() + base;
    struct stat info{};
    if (fstat(indexFd_, &info) == 0 && sameFile(dir, name, info, 1, emptyOnly ? 0 : info.st_size))
        unlinkat(dir, name, 0);
}

void SegmentFile::finish(bool retain, bool emptyOnly) {
    if (directoryFd_ < 0) return;
    if (fd_ >= 0) {
        if (!retain) {
            const auto base = path_.rfind('/') + 1;
            const char* name = staging_.c_str() + base;
            if (sameFile(directoryFd_, name, identity_, 1, emptyOnly ? 0 : -1)) unlinkat(directoryFd_, name, 0);
            removeIndex(directoryFd_, base, emptyOnly);
        }
        close(std::exchange(fd_, -1));
    }
    if (indexFd_ >= 0) {
        close(std::exchange(indexFd_, -1));
        retireStaging(path_);
        path_.clear();
    }
    close(std::exchange(directoryFd_, -1));
}

bool SegmentFile::fullSync() const {
    return TEMP_FAILURE_RETRY(fdatasync(fd_)) == 0 && TEMP_FAILURE_RETRY(fdatasync(indexFd_)) == 0;
}

}  // namespace evcam::writer
