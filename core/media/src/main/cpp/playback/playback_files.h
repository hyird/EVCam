#pragma once

#include "storage/storage.h"

#include <cstdint>
#include <string>
#include <vector>

namespace evcam {

struct PlaybackFile {
    std::string key;
    std::string path;
    int64_t length;
    int64_t modified;
    std::string thumbnailPath;
    int64_t thumbnailModified = 0;
    bool locked = false;
};

// A non-null selection revalidates only those index paths against the current roots.
std::vector<PlaybackFile> scanPlayback(const std::vector<std::string>& directories, bool photos,
                                       const std::vector<std::string>* selection = nullptr);
bool deletePlaybackVideo(const std::vector<std::string>& directories, const std::string& path);
bool lockPlaybackVideo(const std::vector<std::string>& directories, const std::string& path, bool locked);

}  // namespace evcam
