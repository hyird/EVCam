#pragma once

#include <sys/stat.h>

namespace evcam::writer {

// 同时保留最终操作和触发兼容路径的原因，不能让清理操作改写故障诊断。
struct Publication {
    const char* operation;
    int error;
    int renameError = 0;
    int linkError = 0;
    explicit operator bool() const { return error == 0; }
};

bool sameFile(int dir, const char* name, const struct stat& opened, nlink_t links = 1, off_t size = -1);
bool unchanged(const struct stat& original, const struct stat& current);
Publication install(int dir, const char* staging, const char* target, const struct stat& source);
bool probePublication(const char* directory);

}  // namespace evcam::writer
