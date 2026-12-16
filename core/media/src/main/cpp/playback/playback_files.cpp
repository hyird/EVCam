#include "playback_files.h"

#include "parallel_batch.h"
#include "recovery_file.h"
#include "staging.h"
#include "storage/media_files.h"
#include "storage/recovery_gate.h"

#include <algorithm>
#include <cerrno>
#include <fcntl.h>
#include <iterator>
#include <string_view>
#include <unistd.h>
#include <utility>

namespace evcam {
namespace {

using View = std::string_view;
using storage::kRecordingDirectory;
using storage::openDirectory;
using storage::readable;
using storage::validName;
constexpr View kStagingExtension = ".recording";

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

void appendFile(std::vector<PlaybackFile>& files, const std::string& root, int fd,
                const char* name, bool photo) {
    struct stat info;
    if (!validName(name, photo) || !readable(fd, name, info)) return;
    PlaybackFile file{std::string(name, View(name).rfind('.')), root + '/' + name,
                      info.st_size, modified(info), {}};
    if (!photo) {
        file.locked = storage::protectedVideo(fd, name);
        const auto sidecar = file.key + ".jpg";
        if (readable(fd, sidecar.c_str(), info)) {
            file.thumbnailPath = root + '/' + sidecar;
            file.thumbnailModified = modified(info);
        }
    }
    files.push_back(std::move(file));
}

template <class Mutate>
bool mutateVideo(const std::vector<std::string>& directories, const std::string& path, Mutate mutate) {
    for (const auto& root : directories) {
        if (!root.ends_with(kRecordingDirectory)) continue;
        const auto* name = childName(root, path);
        if (!name || !validName(name, false)) continue;
        auto dir = openDirectory(root);
        return dir && mutate(dirfd(dir.get()), name);
    }
    return false;
}

}  // namespace

std::vector<PlaybackFile> scanPlayback(const std::vector<std::string>& directories, bool photos,
                                       const std::vector<std::string>* selection) {
    struct Scan {
        const std::string& root;
        std::vector<const char*> names;
        std::vector<PlaybackFile> files;
    };
    std::vector<Scan> scans;
    for (auto it = directories.begin(); it != directories.end(); ++it) {
        if (!photos && !it->ends_with(kRecordingDirectory)) continue;
        if (std::find(directories.begin(), it, *it) != it) continue;
        Scan scan{*it, {}, {}};
        if (selection) {
            for (const auto& path : *selection) {
                if (const auto* name = childName(*it, path)) scan.names.push_back(name);
            }
            // A segment event on internal storage must not open a slow USB directory.
            if (scan.names.empty()) continue;
        }
        scans.push_back(std::move(scan));
    }
    if (scans.empty()) return {};
    parallelBatch(scans.size(), [&](size_t i) {
        auto& scan = scans[i];
        auto dir = openDirectory(scan.root);
        if (!dir) return;
        const int fd = dirfd(dir.get());
        if (selection) {
            scan.files.reserve(scan.names.size());
            for (const auto* name : scan.names) appendFile(scan.files, scan.root, fd, name, photos);
        } else {
            while (const auto* item = readdir(dir.get()))
                appendFile(scan.files, scan.root, fd, item->d_name, photos);
        }
    });
    // Keep the original directory order irrespective of worker completion order.
    size_t total = 0;
    for (const auto& scan : scans) total += scan.files.size();
    std::vector<PlaybackFile> files;
    for (auto& scan : scans) {
        if (scan.files.empty()) continue;
        if (files.empty()) {
            files = std::move(scan.files);
            files.reserve(total);
        } else {
            files.insert(files.end(), std::make_move_iterator(scan.files.begin()),
                         std::make_move_iterator(scan.files.end()));
        }
    }
    return files;
}

bool deletePlaybackVideo(const std::vector<std::string>& directories, const std::string& path) {
    return mutateVideo(directories, path, storage::deleteVideo);
}

bool lockPlaybackVideo(const std::vector<std::string>& directories, const std::string& path, bool locked) {
    return mutateVideo(directories, path, [locked](int fd, const char* name) {
        return storage::setLocked(fd, name, locked);
    });
}

void visitStaging(const std::vector<std::string>& directories, void (*visit)(const StagedVideo&)) {
    for (const auto& root : directories) {
        if (recovery::Pause::active()) return;
        if (!root.ends_with(kRecordingDirectory)) continue;
        auto dir = openDirectory(root);
        if (!dir) continue;
        const int fd = dirfd(dir.get());
        // Publishing mutates this directory. Collect only eligible staging
        // names before visiting so renames cannot disturb an ongoing readdir.
        std::vector<std::string> candidates;
        while (const auto* item = readdir(dir.get())) {
            if (recovery::Pause::active()) return;
            View name(item->d_name);
            if (!name.ends_with(kStagingExtension)) continue;
            name.remove_suffix(kStagingExtension.size());
            if (validName(name, false)) candidates.emplace_back(name);
        }
        for (const auto& target : candidates) {
            if (recovery::Pause::active()) return;
            const auto staging = target + ".recording";
            // 兼容发布在排他创建和重命名之间断电，可能留下空的常规文件。
            struct stat staged, placeholder;
            const bool occupied = fstatat(fd, target.c_str(), &placeholder, AT_SYMLINK_NOFOLLOW) == 0;
            if (occupied) {
                if (!S_ISREG(placeholder.st_mode) || placeholder.st_nlink != 1 || placeholder.st_size != 0) continue;
            } else if (errno != ENOENT) continue;
            storage::StagingClaim claim(root + '/' + target);
            if (!claim || !readable(fd, staging.c_str(), staged)) continue;
            recovery::Descriptor source(openat(fd, staging.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC));
            if (source.fd < 0) continue;
            struct stat opened;
            if (fstat(source.fd, &opened) == 0 && writer::unchanged(staged, opened) && !recovery::Pause::active())
                visit({fd, source.fd, target, staged, root, occupied ? &placeholder : nullptr});
        }
    }
}

}  // namespace evcam
