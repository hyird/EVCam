#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace evcam {

// Reserve before exclusive creation, retire after close or publication. No
// filesystem operation runs inside the registry lock.
bool activateStaging(const std::string& path);
void retireStaging(const std::string& path);

struct CleanupResult {
    int64_t count = 0, bytes = 0, available = 0;
};

// Only finalized EVCam segments in the recording directory are eligible.
CleanupResult cleanupStorage(const std::string& directory, int64_t reservedBytes,
                             const std::string& protectedPath = {});

// A bounded delta lets the playback index reconcile loop deletion without
// walking every recording after each segment. False means a rescan is needed.
bool takeRemovedVideos(std::vector<std::string>& paths);

}  // namespace evcam
