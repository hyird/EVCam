#pragma once

#include <cstdint>
#include <mutex>
#include <string>

namespace evcam {

// The writer registers the final path while holding stagingMutex across exclusive
// creation. Recovery never holds this lock during extraction or remuxing.
std::mutex& stagingMutex();
void activateStaging(const std::string& path);
void retireStaging(const std::string& path);

struct CleanupResult {
    int64_t count = 0, bytes = 0, available = 0;
};

// Only finalized EVCam segments in the recording directory are eligible.
CleanupResult cleanupStorage(const std::string& directory, int64_t reservedBytes,
                             const std::string& protectedPath = {});

}  // namespace evcam
