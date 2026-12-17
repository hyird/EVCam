#pragma once

#include "storage.h"

#include <dirent.h>
#include <memory>
#include <string>
#include <string_view>
#include <sys/stat.h>

namespace evcam::storage {

inline constexpr std::string_view kRecordingDirectory = "/EVCam_Video/recordings";

struct CloseDirectory {
    void operator()(DIR* dir) const { closedir(dir); }
};
using Directory = std::unique_ptr<DIR, CloseDirectory>;

Directory openDirectory(const std::string& path);
bool validName(std::string_view name, bool photo);
bool regular(int fd, const char* name, struct stat& info);
bool readable(int fd, const char* name, struct stat& info);
bool protectedVideo(int fd, const char* name);

// Mutations revalidate the file under the same per-directory, per-name lock as cleanup.
PlaybackEditResult deleteVideo(const std::string& root, const char* name, const PlaybackIdentity& expected);
PlaybackEditResult setLocked(const std::string& root, const char* name, const PlaybackIdentity& expected, bool locked);

}  // namespace evcam::storage
