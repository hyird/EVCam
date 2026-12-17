#include "storage.h"

#include "cleanup_authority.h"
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
    struct stat opened{};
    const bool identified = fstat(file, &opened) == 0;
    if (identified && created) *created = opened;
    const bool flushed = identified && TEMP_FAILURE_RETRY(fsync(file)) == 0;
    const int error = errno;
    if (close(file) != 0 || !flushed) {
        if (!flushed) errno = error;
        return false;
    }
    return writer::syncDirectory(fd) != writer::DirectorySync::Failed && writer::matches(fd, marker, opened);
}

bool changeMarker(int fd, const char* name, bool locked) {
    const auto marker = std::string(name) + ".lock";
    struct stat existing{};
    if (fstatat(fd, marker.c_str(), &existing, AT_SYMLINK_NOFOLLOW) != 0) {
        if (errno != ENOENT) return false;
        if (locked) return createMarker(fd, marker.c_str());
        return writer::syncDirectory(fd) != writer::DirectorySync::Failed && absent(fd, marker.c_str());
    }
    if (!S_ISREG(existing.st_mode) || existing.st_nlink != 1 || existing.st_size != 0) {
        errno = EEXIST;
        return false;
    }
    if (locked) {
        // 上次创建可能在文件或目录屏障处失败，不能仅凭名字存在就确认成功。
        const int file = openat(fd, marker.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
        if (file < 0) return false;
        struct stat opened{};
        int error = 0;
        if (fstat(file, &opened) != 0) error = errno;
        else if (!writer::unchanged(existing, opened) || opened.st_nlink != 1) error = ESTALE;
        else if (TEMP_FAILURE_RETRY(fsync(file)) != 0) error = errno;
        if (close(file) != 0 && !error) error = errno;
        if (error) {
            errno = error;
            return false;
        }
        return writer::syncDirectory(fd) != writer::DirectorySync::Failed &&
               writer::matches(fd, marker.c_str(), existing);
    }
    if (!writer::matches(fd, marker.c_str(), existing) || unlinkat(fd, marker.c_str(), 0) != 0) return false;
    if (writer::syncDirectory(fd) != writer::DirectorySync::Failed) return absent(fd, marker.c_str());
    // 未确认的解锁不能把录像交给循环清理。只尝试排他恢复，不替换新标记。
    const int error = errno;
    createMarker(fd, marker.c_str());
    errno = error;
    return false;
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
int64_t removeVideo(int fd, const char* name, const struct stat& info, View protectedName = {},
                    const CleanupAuthority* authority = nullptr) {
    std::string sidecar(name, View(name).rfind('.'));
    sidecar += ".jpg";
    if (protectedVideo(fd, name)) return 0;
    // Admission is the last step after all potentially blocking checks. Once
    // committed, finish the same video's sidecar and index even on cancellation.
    if (authority && !authority->active()) return 0;
    if (unlinkat(fd, name, 0) != 0) return 0;
    int64_t bytes = info.st_size;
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
    if (pending) {
        if (replacement || !writer::unchanged(ready, pending->ready)) return {"stat-installed", ESTALE};
        FileMutation mutation(directory, pending->target);
        if (!mutation) return {"stat-directory", errno};
        if (recovery::Pause::active()) return {"recording-active", ECANCELED};
        return writer::finishInstall(directory, name, *pending, journal);
    }
    const auto install = [&](const char* target) -> writer::Publication {
        if (placeholder && !writer::matches(directory, name.c_str(), *placeholder)) return {"stat-placeholder", errno};
        if (!writer::matches(directory, staging.c_str(), original)) return {"stat-staging", errno};
        if (!replacement && !writer::unchanged(original, ready)) return {"stat-output", ESTALE};
        // Once installation starts, finish the transaction even if a writer arrives.
        if (recovery::Pause::active()) return {"recording-active", ECANCELED};
        return writer::install(directory, name, target, ready, journal, replacement, replacement ? &original : nullptr);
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
        if (!result.installed() && created.st_nlink == 1 && regular(directory, marker.c_str(), current) &&
            writer::unchanged(created, current))
            unlinkat(directory, marker.c_str(), 0);
        return result;
    }
    return {"select-target", EEXIST};
}

namespace {

using EditResult = PlaybackEditResult;

EditResult lookupFailure(int error) {
    if (error == ENOENT) return EditResult::Missing;
    if (error == ESTALE || error == ENOTDIR || error == ELOOP) return EditResult::Stale;
    return EditResult::Io;
}

template<class Apply>
EditResult mutateScannedVideo(const std::string& root, const char* name,
                              const PlaybackIdentity& expected, Apply apply) {
    auto dir = storage::openDirectory(root);
    if (!dir) return lookupFailure(errno);
    const int fd = dirfd(dir.get());
    FileMutation mutation(fd, name);
    if (!mutation) return lookupFailure(errno);

    // A mount may have changed while waiting for cleanup or publication.
    // Validate both the locked directory descriptor and the live root name.
    struct stat directory, current, file;
    if (fstat(fd, &directory) != 0) return lookupFailure(errno);
    if (static_cast<int64_t>(directory.st_dev) != expected.directoryDevice ||
        static_cast<int64_t>(directory.st_ino) != expected.directoryInode) return EditResult::Stale;
    auto live = storage::openDirectory(root);
    if (!live || fstat(dirfd(live.get()), &current) != 0) return lookupFailure(errno);
    if (current.st_dev != directory.st_dev || current.st_ino != directory.st_ino) return EditResult::Stale;
    if (fstatat(fd, name, &file, AT_SYMLINK_NOFOLLOW) != 0) return lookupFailure(errno);
    if (!S_ISREG(file.st_mode) || file.st_nlink != 1 || file.st_size <= 0 ||
        storage::identityOf(directory, file) != expected) return EditResult::Stale;
    if (faccessat(fd, name, R_OK, 0) != 0) return lookupFailure(errno);
    if (!absent(fd, (std::string(name) + ".recording").c_str()))
        return errno == EEXIST ? EditResult::Stale : lookupFailure(errno);
    return apply(fd, file);
}

}  // namespace

PlaybackEditResult storage::deleteVideo(const std::string& root, const char* name,
                                        const PlaybackIdentity& expected) {
    return mutateScannedVideo(root, name, expected, [name](int fd, const struct stat& file) {
        if (removeVideo(fd, name, file) > 0) return EditResult::Applied;
        return errno == EEXIST ? EditResult::Locked : lookupFailure(errno);
    });
}

PlaybackEditResult storage::setLocked(const std::string& root, const char* name,
                                      const PlaybackIdentity& expected, bool locked) {
    return mutateScannedVideo(root, name, expected, [name, locked](int fd, const struct stat&) {
        return changeMarker(fd, name, locked) ? EditResult::Applied : EditResult::Io;
    });
}

bool takeRemovedVideos(std::vector<std::string>& paths) {
    std::lock_guard guard(mutationGuard);
    paths.swap(pendingRemovals);
    pendingRemovals.clear();
    return !std::exchange(removalsOverflowed, false);
}

CleanupResult cleanupStorage(const std::string& directory, const CleanupAuthority& authority,
                             const std::string& protectedPath) {
    CleanupResult result;
    if (!directory.ends_with(storage::kRecordingDirectory) || !authority.active()) return result;
    auto dir = storage::openDirectory(directory);
    if (!dir) return result;
    const int fd = dirfd(dir.get());
    struct stat opened;
    if (fstat(fd, &opened) != 0 || !authority.matches(opened)) return result;

    // Empty names cannot be files. This reserves the budget for (device, inode)
    // across aliases, without holding the registry mutex during I/O or callbacks.
    FileMutation budget(fd, {});
    if (!budget || !authority.active()) return result;
    result.available = availableBytes(fd);
    if (result.available < 0 || result.available >= authority.target) return result;

    // Yield a cancelled budget during long walks without crossing JNI for
    // every directory entry. This does not replace admission at unlink.
    constexpr unsigned batch = 64;
    unsigned remaining = batch;
    const auto continueWalk = [&] {
        if (--remaining) return true;
        remaining = batch;
        return authority.active();
    };
    const View protectedName = View(protectedPath).substr(protectedPath.rfind('/') + 1);
    std::vector<std::string> names;
    while (true) {
        if (!continueWalk()) return result;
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
            if (!continueWalk()) return result;
            const bool final = readable(fd, names.back().c_str(), info);
            names.pop_back();
            if (final) break;
        }
    }

    // Plan a bounded prefix, using allocated blocks rather than apparent sizes.
    // If space is impossible to reclaim, don't sacrifice any video. If space is
    // slow to become visible (e.g. a playback fd remains open), never go past it.
    struct Candidate {
        const std::string& name;
        struct stat snapshot;
    };
    std::vector<Candidate> plan;
    int64_t needed = authority.target - result.available;
    for (const auto& name : names) {
        if (!continueWalk()) return result;
        if (!regular(fd, name.c_str(), info) || info.st_size <= 0 || protectedVideo(fd, name.c_str())) continue;
        plan.push_back({name, info});
        needed -= info.st_blocks * 512;
        if (needed <= 0) break;
        const auto sidecar = name.substr(0, name.rfind('.')) + ".jpg";
        if (sidecar != protectedName && regular(fd, sidecar.c_str(), info)) needed -= info.st_blocks * 512;
        if (needed <= 0) break;
    }
    if (needed > 0) return result;

    for (const auto& [name, snapshot] : plan) {
        if (!authority.active()) break;
        FileMutation mutation(fd, name);
        if (!mutation) break;
        result.available = availableBytes(fd);
        if (result.available < 0 || result.available >= authority.target) break;
        struct stat current;
        if (lstat(directory.c_str(), &current) != 0 || !authority.matches(current) ||
            !regular(fd, name.c_str(), info) || !writer::unchanged(snapshot, info)) break;
        auto path = directory + '/' + name;
        const auto removed = removeVideo(fd, name.c_str(), info, protectedName, &authority);
        if (removed <= 0) break;
        ++result.count;
        result.bytes += removed;
        std::lock_guard lock(mutationGuard);
        if (pendingRemovals.size() < kMaxPendingRemovals)
            pendingRemovals.push_back(std::move(path));
        else
            removalsOverflowed = true;
    }
    if (result.count) result.available = availableBytes(fd);
    return result;
}

}  // namespace evcam
