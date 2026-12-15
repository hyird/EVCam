#include "storage.h"

#include "media_files.h"
#include "recovery_gate.h"
#include "segment_name.h"
#include "staged_video.h"

#include <algorithm>
#include <cerrno>
#include <condition_variable>
#include <fcntl.h>
#include <limits>
#include <mutex>
#include <sys/statvfs.h>
#include <unistd.h>
#include <utility>

namespace evcam {
namespace {

using View = std::string_view;
using storage::absent;
using storage::protectedVideo;
using storage::readable;
using storage::regular;

std::mutex stagingGuard;
std::vector<std::string> activeStaging;
std::mutex mutationGuard;
std::condition_variable mutationEnded;

// Serialize lock/delete/recovery only for the same destination. A slow marker
// fsync on a removed drive must not prevent cleanup on internal storage.
class FileMutation {
public:
    FileMutation(int directory, View name) : name_(name) {
        struct stat info;
        if (fstat(directory, &info) != 0) return;
        device_ = info.st_dev;
        directory_ = info.st_ino;
        std::unique_lock lock(mutationGuard);
        mutationEnded.wait(lock, [this] {
            return std::none_of(active_.begin(), active_.end(), [this](const FileMutation* other) {
                return other->device_ == device_ && other->directory_ == directory_ && other->name_ == name_;
            });
        });
        active_.push_back(this);
        acquired_ = true;
    }
    FileMutation(const FileMutation&) = delete;
    FileMutation& operator=(const FileMutation&) = delete;
    explicit operator bool() const { return acquired_; }
    ~FileMutation() {
        if (!acquired_) return;
        {
            std::lock_guard lock(mutationGuard);
            std::erase(active_, this);
        }
        mutationEnded.notify_all();
    }

private:
    static inline std::vector<const FileMutation*> active_;
    const View name_;
    dev_t device_{};
    ino_t directory_{};
    bool acquired_ = false;
};

constexpr size_t kMaxPendingRemovals = 1024;
std::vector<std::string> pendingRemovals;
bool removalsOverflowed = false;

bool createMarker(int fd, const char* marker, struct stat* created = nullptr) {
    const int file = openat(fd, marker, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644);
    if (file < 0) return false;
    const bool flushed = (!created || fstat(file, created) == 0) && TEMP_FAILURE_RETRY(fsync(file)) == 0;
    const int error = errno;
    if (close(file) != 0 || !flushed) {
        if (!flushed) errno = error;
        return false;
    }
    // Directory fsync is not supported by every emulated/FAT mount.
    TEMP_FAILURE_RETRY(fsync(fd));
    return true;
}

bool changeMarker(int fd, const char* name, bool locked) {
    const auto marker = std::string(name) + ".lock";
    struct stat existing;
    if (regular(fd, marker.c_str(), existing)) {
        if (existing.st_size != 0) return false;
        if (locked) return true;
        if (unlinkat(fd, marker.c_str(), 0) != 0) return false;
    } else {
        if (!absent(fd, marker.c_str())) return false;
        return !locked || createMarker(fd, marker.c_str());
    }
    TEMP_FAILURE_RETRY(fsync(fd));
    return true;
}

int64_t availableBytes(int fd) {
    struct statvfs stats;
    if (fstatvfs(fd, &stats) != 0) return -1;
    const uint64_t blockSize = stats.f_frsize ? stats.f_frsize : stats.f_bsize;
    if (!blockSize) return -1;
    constexpr auto limit = std::numeric_limits<int64_t>::max();
    if (stats.f_bavail > limit / blockSize) return limit;
    return static_cast<int64_t>(stats.f_bavail * blockSize);
}

// Remove sidecars only after unlinking their video, and never follow a link.
int64_t removeVideo(int fd, const char* name, const struct stat& info, View protectedName = {}) {
    if (protectedVideo(fd, name) || unlinkat(fd, name, 0) != 0) return 0;
    int64_t bytes = info.st_size;
    std::string sidecar(name, View(name).rfind('.'));
    sidecar += ".jpg";
    struct stat image;
    if (sidecar != protectedName && regular(fd, sidecar.c_str(), image) &&
        unlinkat(fd, sidecar.c_str(), 0) == 0) bytes += image.st_size;
    return bytes;
}

}  // namespace

bool activateStaging(const std::string& path) {
    std::lock_guard lock(stagingGuard);
    if (std::find(activeStaging.begin(), activeStaging.end(), path) != activeStaging.end()) return false;
    activeStaging.push_back(path);
    return true;
}

void retireStaging(const std::string& path) {
    std::lock_guard lock(stagingGuard);
    std::erase(activeStaging, path);
}

storage::StagingClaim::StagingClaim(std::string path) : path_(std::move(path)) {
    if (!activateStaging(path_)) path_.clear();
}

storage::StagingClaim::~StagingClaim() {
    if (!path_.empty()) retireStaging(path_);
}

writer::Publication StagedVideo::publish(int output, const char* replacement) const {
    if (recovery::Pause::active()) return {"recording-active", ECANCELED};
    const auto staging = name + ".recording";
    struct stat ready;
    if (TEMP_FAILURE_RETRY(fsync(output)) != 0) return {"fsync-output", errno};
    if (recovery::Pause::active()) return {"recording-active", ECANCELED};
    if (fstat(output, &ready) != 0) return {"stat-output", errno};
    if (ready.st_size <= 0) return {"empty-output", EINVAL};
    const auto matches = [&](const char* path, const struct stat& expected) {
        struct stat current;
        if (fstatat(directory, path, &current, AT_SYMLINK_NOFOLLOW) != 0) return false;
        if (S_ISREG(current.st_mode) && current.st_nlink == 1 && writer::unchanged(expected, current)) return true;
        errno = ESTALE;
        return false;
    };
    const auto install = [&](const char* target) -> writer::Publication {
        if (placeholder && !matches(name.c_str(), *placeholder)) return {"stat-placeholder", errno};
        if (!matches(staging.c_str(), original)) return {"stat-staging", errno};
        if (replacement && !matches(replacement, ready)) return {"stat-repair", errno};
        // Once installation starts, finish the transaction even if a writer arrives.
        if (recovery::Pause::active()) return {"recording-active", ECANCELED};
        const auto result = writer::install(directory, replacement ? replacement : staging.c_str(), target, ready);
        if (result) {
            if (replacement && matches(staging.c_str(), original)) unlinkat(directory, staging.c_str(), 0);
            TEMP_FAILURE_RETRY(fsync(directory));
        }
        return result;
    };
    if (!placeholder) {
        FileMutation mutation(directory, name);
        if (!mutation) return {"stat-directory", errno};
        return install(name.c_str());
    }

    // 保留原占位和锁。只取时间戳，避免为已有后缀的录像追加第二个后缀。
    const auto timestamp = name.substr(0, 15);
    for (int suffix = 1; suffix <= storage::kMaxSuffix; ++suffix) {
        if (recovery::Pause::active()) return {"recording-active", ECANCELED};
        const auto target = storage::segmentName(timestamp, suffix);
        storage::StagingClaim claim(root + '/' + target);
        if (!claim) continue;
        FileMutation mutation(directory, target);
        if (!mutation) return {"stat-directory", errno};
        if (!storage::targetAvailable(directory, target.c_str(), true) ||
            !absent(directory, (target.substr(0, target.size() - 4) + ".jpg").c_str())) {
            if (errno == EEXIST) continue;
            return {"stat-target", errno};
        }
        if (!protectedVideo(directory, name.c_str())) return install(target.c_str());

        // 成片可见前先持久化新锁；失败时只撤销本次创建的锁。
        const auto marker = target + ".lock";
        struct stat created{}, current;
        const auto result = createMarker(directory, marker.c_str(), &created)
            ? install(target.c_str()) : writer::Publication{"create-lock", errno};
        if (!result && created.st_nlink == 1 && regular(directory, marker.c_str(), current) &&
            writer::unchanged(created, current))
            unlinkat(directory, marker.c_str(), 0);
        return result;
    }
    return {"select-target", EEXIST};
}

bool storage::deleteVideo(int fd, const char* name) {
    FileMutation mutation(fd, name);
    struct stat info;
    return mutation && readable(fd, name, info) && removeVideo(fd, name, info) > 0;
}

bool storage::setLocked(int fd, const char* name, bool locked) {
    FileMutation mutation(fd, name);
    struct stat info;
    return mutation && readable(fd, name, info) && absent(fd, (std::string(name) + ".recording").c_str()) &&
           changeMarker(fd, name, locked);
}

bool takeRemovedVideos(std::vector<std::string>& paths) {
    std::lock_guard guard(mutationGuard);
    paths.swap(pendingRemovals);
    pendingRemovals.clear();
    return !std::exchange(removalsOverflowed, false);
}

CleanupResult cleanupStorage(const std::string& directory, int64_t reservedBytes,
                             const std::string& protectedPath) {
    CleanupResult result;
    if (!directory.ends_with(storage::kRecordingDirectory)) return result;
    auto dir = storage::openDirectory(directory);
    if (!dir) return result;
    const int fd = dirfd(dir.get());
    result.available = availableBytes(fd);
    if (reservedBytes <= 0 || result.available < 0 || result.available >= reservedBytes) return result;

    const View protectedName = View(protectedPath).substr(protectedPath.rfind('/') + 1);
    std::vector<std::string> names;
    while (true) {
        errno = 0;
        const auto* item = readdir(dir.get());
        if (!item) {
            if (errno) return result;  // No deletion based on a partial directory listing.
            break;
        }
        if (item->d_name != protectedName && storage::validName(item->d_name, false))
            names.emplace_back(item->d_name);
    }
    std::sort(names.begin(), names.end());
    struct stat info;
    if (protectedPath.empty()) {
        // At cold start there is no last-published path yet. Keep the newest
        // actual video, not a zero-byte placeholder or a link sorting after it.
        while (!names.empty()) {
            const bool final = readable(fd, names.back().c_str(), info);
            names.pop_back();
            if (final) break;
        }
    }

    // Never empty the loop library trying to reach an impossible reserve.
    // Count allocated blocks, not apparent sizes of sparse or linked files.
    int64_t needed = reservedBytes - result.available;
    for (const auto& name : names) {
        if (!regular(fd, name.c_str(), info) || info.st_size <= 0 || protectedVideo(fd, name.c_str())) continue;
        needed -= info.st_blocks * 512;
        if (needed <= 0) break;
        const auto sidecar = name.substr(0, name.rfind('.')) + ".jpg";
        if (sidecar != protectedName && regular(fd, sidecar.c_str(), info)) needed -= info.st_blocks * 512;
        if (needed <= 0) break;
    }
    if (needed > 0) return result;
    for (const auto& name : names) {
        result.available = availableBytes(fd);
        if (result.available < 0 || result.available >= reservedBytes) break;
        FileMutation mutation(fd, name);
        if (!mutation || !regular(fd, name.c_str(), info) || info.st_size <= 0) continue;
        const auto removed = removeVideo(fd, name.c_str(), info, protectedName);
        if (removed > 0) {
            ++result.count;
            result.bytes += removed;
            std::lock_guard lock(mutationGuard);
            if (pendingRemovals.size() < kMaxPendingRemovals)
                pendingRemovals.push_back(directory + '/' + name);
            else
                removalsOverflowed = true;
        }
    }
    if (result.count) result.available = availableBytes(fd);
    return result;
}

}  // namespace evcam
