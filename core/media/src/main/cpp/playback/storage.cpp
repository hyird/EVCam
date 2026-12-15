#include "storage.h"
#include "playback_files.h"
#include "staging.h"
#include "recording/segment_file.h"

#include <algorithm>
#include <cerrno>
#include <condition_variable>
#include <cstdio>
#include <dirent.h>
#include <fcntl.h>
#include <limits>
#include <memory>
#include <mutex>
#include <string_view>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>
#include <utility>

namespace evcam {
namespace {

using View = std::string_view;
constexpr View kRecordingDirectory = "/EVCam_Video/recordings";
constexpr View kStagingExtension = ".recording";

std::mutex stagingGuard;
std::vector<std::string> activeStaging;
std::mutex mutationGuard;
std::condition_variable mutationEnded;

// 和录制端共用路径登记，验证期间保护原名，改名发布期间保护候选名。
class StagingClaim {
public:
    explicit StagingClaim(std::string path) : path_(std::move(path)) {
        if (!activateStaging(path_)) path_.clear();
    }
    StagingClaim(const StagingClaim&) = delete;
    StagingClaim& operator=(const StagingClaim&) = delete;
    explicit operator bool() const { return !path_.empty(); }
    ~StagingClaim() {
        if (!path_.empty()) retireStaging(path_);
    }

private:
    std::string path_;
};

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

int decimal(View text) {
    int value = 0;
    for (const char ch : text) {
        if (ch < '0' || ch > '9') return -1;
        value = value * 10 + (ch - '0');
    }
    return value;
}

// Both playback and cleanup recognize only the writer's complete timestamp.
bool validName(View name, bool photo) {
    const View extension = photo ? ".jpg" : ".mp4";
    if (!name.ends_with(extension)) return false;
    auto stem = name.substr(0, name.size() - extension.size());
    if (stem.size() < 15 || stem[8] != '_') return false;
    const int year = decimal(stem.substr(0, 4));
    const int month = decimal(stem.substr(4, 2));
    const int day = decimal(stem.substr(6, 2));
    const int hour = decimal(stem.substr(9, 2));
    const int minute = decimal(stem.substr(11, 2));
    if (year < 1 || month < 1 || month > 12 || hour < 0 || hour > 23 || minute < 0 || minute > 59)
        return false;
    constexpr int days[] = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    const bool leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0);
    if (day < 1 || day > days[month - 1] + (month == 2 && leap)) return false;
    const int seconds = decimal(stem.substr(13, 2));
    if (seconds < 0 || seconds > 59) return false;
    stem.remove_prefix(15);
    if (photo) {
        constexpr View marker = "_snapshot";
        if (!stem.starts_with(marker)) return false;
        stem.remove_prefix(marker.size());
    }
    return stem.empty() || (stem.size() == 4 && stem.front() == '_' && decimal(stem.substr(1)) > 0);
}

struct CloseDirectory {
    void operator()(DIR* dir) const { closedir(dir); }
};
using Directory = std::unique_ptr<DIR, CloseDirectory>;

Directory openDirectory(const std::string& path) {
    constexpr int flags = O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC;
    int fd;
    if (path.ends_with(kRecordingDirectory)) {
        // Neither the old root nor its new child may redirect deletion via a symlink.
        const int parent = open(path.substr(0, path.rfind('/')).c_str(), flags);
        if (parent < 0) return {};
        fd = openat(parent, "recordings", flags);
        close(parent);
    } else {
        fd = open(path.c_str(), flags);
    }
    DIR* dir = fd < 0 ? nullptr : fdopendir(fd);
    if (!dir && fd >= 0) close(fd);
    return Directory(dir);
}

bool regular(int fd, const char* name, struct stat& info) {
    return fstatat(fd, name, &info, AT_SYMLINK_NOFOLLOW) == 0 && S_ISREG(info.st_mode) &&
           info.st_nlink == 1;
}

bool readable(int fd, const char* name, struct stat& info) {
    return regular(fd, name, info) && info.st_size > 0 && faccessat(fd, name, R_OK, 0) == 0;
}

int64_t modified(const struct stat& info) {
    return static_cast<int64_t>(info.st_mtim.tv_sec) * 1000 + info.st_mtim.tv_nsec / 1000000;
}

// Match a direct child exactly. In particular, do not resolve an untrusted index
// or UI path through '..', nested directories or alternate spellings of the root.
const char* childName(const std::string& root, const std::string& path) {
    if (path.rfind('/') != root.size() || path.compare(0, root.size(), root) != 0 ||
        path.find('\0') != std::string::npos) return nullptr;
    return path.c_str() + root.size() + 1;
}

bool absent(int fd, const char* name) {
    struct stat info;
    if (fstatat(fd, name, &info, AT_SYMLINK_NOFOLLOW) != 0) return errno == ENOENT;
    errno = EEXIST;
    return false;
}

// An inaccessible marker, a symlink or an unrelated file at this name must
// never cause a protected video to be erased. Only our empty marker is mutable.
bool protectedVideo(int fd, const char* name) {
    return !absent(fd, (std::string(name) + ".lock").c_str());
}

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

void appendFile(std::vector<PlaybackFile>& files, const std::string& root, int fd,
                const char* name, bool photo) {
    struct stat info;
    if (!validName(name, photo) || !readable(fd, name, info)) return;
    PlaybackFile file{std::string(name, View(name).rfind('.')), root + '/' + name,
                      info.st_size, modified(info), {}};
    if (!photo) {
        file.locked = protectedVideo(fd, name);
        const auto sidecar = file.key + ".jpg";
        if (readable(fd, sidecar.c_str(), info)) {
            file.thumbnailPath = root + '/' + sidecar;
            file.thumbnailModified = modified(info);
        }
    }
    files.push_back(std::move(file));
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

bool unchanged(const struct stat& original, const struct stat& current) {
    return original.st_dev == current.st_dev && original.st_ino == current.st_ino &&
           original.st_size == current.st_size &&
           original.st_mtim.tv_sec == current.st_mtim.tv_sec &&
           original.st_mtim.tv_nsec == current.st_mtim.tv_nsec;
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

void visitStaging(const std::vector<std::string>& directories, void (*visit)(const StagedVideo&)) {
    for (const auto& root : directories) {
        if (!root.ends_with(kRecordingDirectory)) continue;
        auto dir = openDirectory(root);
        if (!dir) continue;
        const int fd = dirfd(dir.get());
        // Publishing mutates this directory. Collect only eligible staging
        // names before visiting so renames cannot disturb an ongoing readdir.
        std::vector<std::string> candidates;
        while (const auto* item = readdir(dir.get())) {
            View name(item->d_name);
            if (!name.ends_with(kStagingExtension)) continue;
            name.remove_suffix(kStagingExtension.size());
            if (validName(name, false)) candidates.emplace_back(name);
        }
        for (const auto& target : candidates) {
            const auto staging = target + ".recording";
            // 兼容发布在排他创建和重命名之间断电，可能留下空的常规文件。
            struct stat staged, placeholder;
            const bool occupied = !absent(fd, target.c_str());
            if (occupied && (!regular(fd, target.c_str(), placeholder) || placeholder.st_size != 0)) continue;
            StagingClaim claim(root + '/' + target);
            if (!claim || !readable(fd, staging.c_str(), staged)) continue;
            const int source = openat(fd, staging.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
            if (source < 0) continue;
            struct stat opened;
            if (fstat(source, &opened) == 0 && unchanged(staged, opened))
                visit({fd, source, target, staged, root, occupied ? &placeholder : nullptr});
            close(source);
        }
    }
}

writer::Publication StagedVideo::publish(int output, const char* replacement) const {
    const auto staging = name + ".recording";
    struct stat ready;
    if (TEMP_FAILURE_RETRY(fsync(output)) != 0) return {"fsync-output", errno};
    if (fstat(output, &ready) != 0) return {"stat-output", errno};
    if (ready.st_size <= 0) return {"empty-output", EINVAL};
    const auto matches = [&](const char* path, const struct stat& expected) {
        struct stat current;
        if (fstatat(directory, path, &current, AT_SYMLINK_NOFOLLOW) != 0) return false;
        if (S_ISREG(current.st_mode) && current.st_nlink == 1 && unchanged(expected, current)) return true;
        errno = ESTALE;
        return false;
    };
    const auto install = [&](const char* target) -> writer::Publication {
        if (placeholder && !matches(name.c_str(), *placeholder)) return {"stat-placeholder", errno};
        if (!matches(staging.c_str(), original)) return {"stat-staging", errno};
        if (replacement && !matches(replacement, ready)) return {"stat-repair", errno};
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
    for (int suffix = 1; suffix <= 999; ++suffix) {
        char ending[16];
        std::snprintf(ending, sizeof(ending), "_%03d.mp4", suffix);
        const auto target = timestamp + ending;
        StagingClaim claim(root + '/' + target);
        if (!claim) continue;
        FileMutation mutation(directory, target);
        if (!mutation) return {"stat-directory", errno};
        const auto marker = target + ".lock";
        if (!absent(directory, target.c_str()) || !absent(directory, marker.c_str()) ||
            !absent(directory, (target + ".recording").c_str()) ||
            !absent(directory, (target + ".recording.idx").c_str()) ||
            !absent(directory, (target.substr(0, target.size() - 4) + ".jpg").c_str())) {
            if (errno == EEXIST) continue;
            return {"stat-target", errno};
        }
        if (!protectedVideo(directory, name.c_str())) return install(target.c_str());

        // 成片可见前先持久化新锁；失败时只撤销本次创建的锁。
        struct stat created{}, current;
        const auto result = createMarker(directory, marker.c_str(), &created)
            ? install(target.c_str()) : writer::Publication{"create-lock", errno};
        if (!result && created.st_nlink == 1 && regular(directory, marker.c_str(), current) && unchanged(created, current))
            unlinkat(directory, marker.c_str(), 0);
        return result;
    }
    return {"select-target", EEXIST};
}

std::vector<PlaybackFile> scanPlayback(const std::vector<std::string>& directories, bool photos,
                                       const std::vector<std::string>* selection) {
    std::vector<PlaybackFile> files;
    for (auto it = directories.begin(); it != directories.end(); ++it) {
        if (!photos && !it->ends_with(kRecordingDirectory)) continue;
        if (std::find(directories.begin(), it, *it) != it) continue;
        auto dir = openDirectory(*it);
        if (!dir) continue;
        const int fd = dirfd(dir.get());
        if (selection) {
            for (const auto& path : *selection) {
                if (const auto* name = childName(*it, path)) appendFile(files, *it, fd, name, photos);
            }
        } else {
            while (const auto* item = readdir(dir.get())) appendFile(files, *it, fd, item->d_name, photos);
        }
    }
    return files;
}

bool deletePlaybackVideo(const std::vector<std::string>& directories, const std::string& path) {
    for (const auto& root : directories) {
        if (!root.ends_with(kRecordingDirectory)) continue;
        const auto* name = childName(root, path);
        if (!name || !validName(name, false)) continue;
        auto dir = openDirectory(root);
        if (!dir) return false;
        const int fd = dirfd(dir.get());
        FileMutation mutation(fd, name);
        struct stat info;
        return mutation && readable(fd, name, info) && removeVideo(fd, name, info) > 0;
    }
    return false;
}

bool lockPlaybackVideo(const std::vector<std::string>& directories, const std::string& path, bool locked) {
    for (const auto& root : directories) {
        if (!root.ends_with(kRecordingDirectory)) continue;
        const auto* name = childName(root, path);
        if (!name || !validName(name, false)) continue;
        auto dir = openDirectory(root);
        if (!dir) return false;
        const int fd = dirfd(dir.get());
        FileMutation mutation(fd, name);
        struct stat info;
        return mutation && readable(fd, name, info) && absent(fd, (std::string(name) + ".recording").c_str()) &&
               changeMarker(fd, name, locked);
    }
    return false;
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
    if (!directory.ends_with(kRecordingDirectory)) return result;
    auto dir = openDirectory(directory);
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
        if (item->d_name != protectedName && validName(item->d_name, false))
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
