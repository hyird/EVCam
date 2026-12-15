#include "media_files.h"
#include "segment_name.h"

#include <cerrno>
#include <cstdio>
#include <fcntl.h>
#include <unistd.h>

namespace evcam::storage {
namespace {

using View = std::string_view;

int decimal(View text) {
    int value = 0;
    for (const char ch : text) {
        if (ch < '0' || ch > '9') return -1;
        value = value * 10 + (ch - '0');
    }
    return value;
}

}  // namespace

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

std::string segmentName(const std::string& stem, int suffix) {
    if (!suffix) return stem + ".mp4";
    char ending[20];
    std::snprintf(ending, sizeof(ending), "_%03d.mp4", suffix);
    return stem + ending;
}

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

bool targetAvailable(int directory, const char* name, bool redirected) {
    if (!absent(directory, name) || protectedVideo(directory, name)) return false;
    if (!redirected) return true;
    auto staging = std::string(name) + ".recording";
    if (!absent(directory, staging.c_str())) return false;
    staging += ".idx";
    return absent(directory, staging.c_str());
}

}  // namespace evcam::storage
