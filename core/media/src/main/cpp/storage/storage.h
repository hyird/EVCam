#pragma once

#include <cstdint>
#include <sys/stat.h>
#include <string>
#include <vector>

namespace evcam {

// Directory timestamps change on every sibling publication; only the file has
// a content revision. Keep the full stat precision across the JNI round trip.
struct PlaybackIdentity {
    int64_t directoryDevice, directoryInode;
    int64_t device, inode, length;
    int64_t modifiedSeconds, modifiedNanos;
    int64_t changedSeconds, changedNanos;

    bool operator==(const PlaybackIdentity&) const = default;
};

enum class PlaybackEditResult { Applied = 0, Stale = 1, Locked = 2, Missing = 3, Io = 4 };

namespace storage {

inline PlaybackIdentity identityOf(const struct stat& directory, const struct stat& file) {
    return {static_cast<int64_t>(directory.st_dev), static_cast<int64_t>(directory.st_ino),
            static_cast<int64_t>(file.st_dev), static_cast<int64_t>(file.st_ino), file.st_size,
            file.st_mtim.tv_sec, file.st_mtim.tv_nsec, file.st_ctim.tv_sec, file.st_ctim.tv_nsec};
}

}  // namespace storage

// Reserve before exclusive creation, retire after close or publication. No
// filesystem operation runs inside the registry lock.
bool activateStaging(const std::string& path);
void retireStaging(const std::string& path);

struct CleanupResult {
    int64_t count = 0, bytes = 0, available = 0;
};

struct CleanupAuthority;
// Only finalized EVCam segments in the authorized directory are eligible.
CleanupResult cleanupStorage(const std::string& directory, const CleanupAuthority& authority,
                             const std::string& protectedPath = {});

// A bounded delta lets the playback index reconcile loop deletion without
// walking every recording after each segment. False means a rescan is needed.
bool takeRemovedVideos(std::vector<std::string>& paths);

}  // namespace evcam
