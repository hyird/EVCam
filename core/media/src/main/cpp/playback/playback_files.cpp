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
                const struct stat& directory, const char* name, bool photo) {
    struct stat info;
    if (!validName(name, photo) || !readable(fd, name, info)) return;
    PlaybackFile file{std::string(name, View(name).rfind('.')), root + '/' + name,
                      storage::identityOf(directory, info), {}};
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
PlaybackEditResult mutateVideo(const std::vector<std::string>& directories, const std::string& path,
                               Mutate mutate) {
    for (const auto& root : directories) {
        if (!root.ends_with(kRecordingDirectory)) continue;
        const auto* name = childName(root, path);
        if (!name || !validName(name, false)) continue;
        return mutate(root, name);
    }
    return PlaybackEditResult::Stale;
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
        struct stat directory;
        if (fstat(fd, &directory) != 0) return;
        if (selection) {
            scan.files.reserve(scan.names.size());
            for (const auto* name : scan.names) appendFile(scan.files, scan.root, fd, directory, name, photos);
        } else {
            while (const auto* item = readdir(dir.get()))
                appendFile(scan.files, scan.root, fd, directory, item->d_name, photos);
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

PlaybackEditResult deletePlaybackVideo(const std::vector<std::string>& directories, const std::string& path,
                                       const PlaybackIdentity& expected) {
    return mutateVideo(directories, path, [&](const std::string& root, const char* name) {
        return storage::deleteVideo(root, name, expected);
    });
}

PlaybackEditResult lockPlaybackVideo(const std::vector<std::string>& directories, const std::string& path,
                                     const PlaybackIdentity& expected, bool locked) {
    return mutateVideo(directories, path, [&](const std::string& root, const char* name) {
        return storage::setLocked(root, name, expected, locked);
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
        for (;;) {
            if (recovery::Pause::active()) return;
            errno = 0;
            const auto* item = readdir(dir.get());
            if (!item) break;
            const View path(item->d_name);
            const auto end = path.find(".mp4.");
            if (end == View::npos || !validName(path.substr(0, end + 4), false)) continue;
            const auto suffix = path.substr(end + 4);
            if (suffix == kStagingExtension || suffix.starts_with(writer::kIntent)) candidates.emplace_back(path);
        }
        // 不完整的目录快照可能遗漏已安装的后缀目标，不能据此再次发布原片。
        if (errno) continue;
        std::sort(candidates.begin(), candidates.end());
        for (size_t i = 0; i < candidates.size();) {
            if (recovery::Pause::active()) return;
            const auto& first = candidates[i++];
            const auto name = first.substr(0, first.find(".mp4.") + 4);
            const auto staging = name + ".recording";
            // 同一原名的 .publish.* 排在 .recording 前。只处理一次；冲突意图不猜测。
            const auto begin = i;
            while (i < candidates.size() && candidates[i].starts_with(name)) ++i;
            if (i > begin && (i != begin + 1 || candidates[begin] != staging)) continue;
            storage::StagingClaim claim(root + '/' + name);
            if (!claim) continue;
            writer::PendingInstall pending;
            bool installed = false;
            if (first != staging) {
                const auto state = writer::reopen(fd, name, first, pending);
                if (state == writer::PendingState::Deferred) continue;
                installed = state == writer::PendingState::VerifyTarget;
            }
            struct stat staged{}, placeholder{};
            bool occupied = false;
            if (!installed) {
                occupied = fstatat(fd, name.c_str(), &placeholder, AT_SYMLINK_NOFOLLOW) == 0;
                if (occupied) {
                    if (!S_ISREG(placeholder.st_mode)) continue;
                    if (placeholder.st_nlink == 2 && placeholder.st_size > 0 &&
                        writer::matches(fd, staging.c_str(), placeholder, 2)) {
                        // 旧版本 linkat 留下的唯一可证明配对：同目录、同原名、无第三条链接。
                        pending = {name, staging, {}, placeholder};
                        installed = true;
                    } else if (placeholder.st_nlink != 1 || placeholder.st_size != 0) continue;
                } else if (errno != ENOENT) continue;
                if (!installed && !readable(fd, staging.c_str(), staged)) continue;
                if (occupied && !installed && first == staging) {
                    // 仅空占位允许改用后缀。目录快照到取得原名之间，另一恢复者
                    // 可能已安装重封装输出却未清除原片；此时不能再分配新后缀。
                    auto prefix = name;
                    prefix += writer::kIntent;
                    rewinddir(dir.get());
                    bool clear = false;
                    for (;;) {
                        if (recovery::Pause::active()) return;
                        errno = 0;
                        const auto* item = readdir(dir.get());
                        if (!item) {
                            clear = errno == 0;
                            break;
                        }
                        if (View(item->d_name).starts_with(prefix)) break;
                    }
                    if (!clear) continue;
                }
            }
            if (installed) staged = pending.ready;
            const auto& input = installed ? pending.target : staging;
            recovery::Descriptor source(openat(fd, input.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC));
            if (source.fd < 0) continue;
            struct stat opened{};
            if (fstat(source.fd, &opened) == 0 && writer::unchanged(staged, opened) &&
                staged.st_nlink == opened.st_nlink && !recovery::Pause::active())
                visit({fd, source.fd, name, staged, root, occupied && !installed ? &placeholder : nullptr,
                       installed ? &pending : nullptr});
        }
    }
}

}  // namespace evcam
