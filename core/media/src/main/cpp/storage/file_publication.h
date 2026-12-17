#pragma once

#include <string>
#include <string_view>
#include <sys/stat.h>

namespace evcam::writer {

enum class DirectorySync { Failed, Durable, Unsupported };
DirectorySync syncDirectory(int dir);

// 安装后即使持久化失败也不能撤销保护标记、另选后缀或丢弃恢复依据。
enum class Commit { NotInstalled, Installed, Durable, BestEffort };
struct Publication {
    const char* operation;
    int error;
    int renameError = 0;
    int linkError = 0;
    Commit commit = Commit::NotInstalled;
    bool installed() const { return commit != Commit::NotInstalled; }
    explicit operator bool() const { return error == 0; }
};

bool sameFile(int dir, const char* name, const struct stat& opened, nlink_t links = 1, off_t size = -1);
bool unchanged(const struct stat& original, const struct stat& current);
bool matches(int dir, const char* name, const struct stat& expected, nlink_t links = 1);

// 原名负责登记、原片和索引；实际目标可能因冲突而改用后缀。
inline constexpr std::string_view kIntent = ".publish.";
struct PendingInstall {
    std::string target, input, intent;
    struct stat ready{}, original{}, evidence{};
};

enum class PendingState { RetrySource, VerifyTarget, Deferred };
PendingState reopen(int dir, const std::string& name, const std::string& intent, PendingInstall& pending);
Publication finishInstall(int dir, const std::string& name, PendingInstall& pending, const struct stat* journal);
Publication install(int dir, const std::string& name, const char* target, const struct stat& ready,
                    const struct stat* journal, const char* replacement = nullptr, const struct stat* original = nullptr);
bool probePublication(const char* directory);

}  // namespace evcam::writer
