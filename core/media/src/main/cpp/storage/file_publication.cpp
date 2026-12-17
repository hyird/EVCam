#include "file_publication.h"

#include "media_files.h"
#include "segment_name.h"

#include <cerrno>
#include <chrono>
#include <cstdio>
#include <fcntl.h>
#include <unistd.h>

namespace evcam::writer {

DirectorySync syncDirectory(int dir) {
    if (TEMP_FAILURE_RETRY(fsync(dir)) == 0) return DirectorySync::Durable;
    // 部分 Android FUSE 和 FAT 实现不支持目录屏障。文件 fsync 不适用此例外。
    if (errno == EINVAL || errno == EOPNOTSUPP || errno == ENOSYS) return DirectorySync::Unsupported;
    return DirectorySync::Failed;
}

bool unchanged(const struct stat& original, const struct stat& current) {
    return original.st_dev == current.st_dev && original.st_ino == current.st_ino &&
           original.st_size == current.st_size &&
           original.st_mtim.tv_sec == current.st_mtim.tv_sec &&
           original.st_mtim.tv_nsec == current.st_mtim.tv_nsec;
}

bool sameFile(int dir, const char* name, const struct stat& opened,
              nlink_t links, off_t size) {
    struct stat current{};
    if (fstatat(dir, name, &current, AT_SYMLINK_NOFOLLOW) != 0) return false;
    if (S_ISREG(current.st_mode) && current.st_nlink == links && current.st_dev == opened.st_dev &&
        current.st_ino == opened.st_ino && (size < 0 || current.st_size == size)) return true;
    errno = ESTALE;
    return false;
}

bool matches(int dir, const char* name, const struct stat& expected, nlink_t links) {
    struct stat current{};
    if (fstatat(dir, name, &current, AT_SYMLINK_NOFOLLOW) != 0) return false;
    if (S_ISREG(current.st_mode) && current.st_nlink == links && unchanged(expected, current)) return true;
    errno = ESTALE;
    return false;
}

namespace {

Publication place(int dir, const char* staging, const char* target, const struct stat& source) {
    if (!matches(dir, staging, source)) return {"stat-source", errno};
    if (renameat2(dir, staging, dir, target, RENAME_NOREPLACE) == 0) return {"renameat2", 0};
    const int renameError = errno;
    if (renameError != ENOSYS && renameError != EINVAL && renameError != EOPNOTSUPP && renameError != EPERM)
        return {"renameat2", renameError, renameError};
    // 先持久化目标，再清除源名。中断时由同一提交逻辑验证并收敛这对名字。
    if (linkat(dir, staging, dir, target, 0) == 0) return {"linkat", 0, renameError};
    const int linkError = errno;
    if (linkError != ENOSYS && linkError != EPERM && linkError != EOPNOTSUPP && linkError != EACCES)
        return {"linkat", linkError, renameError, linkError};

    // FAT、部分车机 FUSE 同时缺少前两种操作。持有排他创建的占位描述符，
    // 只替换或回滚仍指向它的空文件；从不以普通 rename 直接覆盖未知目标。
    const int reservation = openat(dir, target, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (reservation < 0) return {"openat-reserve", errno, renameError, linkError};
    struct stat reserved{};
    const bool identified = fstat(reservation, &reserved) == 0;
    Publication result{"stat-reserve", 0, renameError, linkError};
    if (!identified) result.error = errno;
    else if (!matches(dir, staging, source)) result = {"stat-source", errno, renameError, linkError};
    else if (!sameFile(dir, target, reserved, 1, 0)) result.error = errno;
    else result = {"renameat", renameat(dir, staging, dir, target) == 0 ? 0 : errno, renameError, linkError};
    if (!result && identified && sameFile(dir, target, reserved, 1, 0)) unlinkat(dir, target, 0);
    close(reservation);
    return result;
}

// 空文件的名字就是完整意图，排他创建即原子写入，不存在半条记录。
// 时间戳、后缀和修复临时名均由本程序生成；不从磁盘反序列化路径或 stat。
void appendIdentity(std::string& path, const struct stat& info) {
    char identity[96];
    std::snprintf(identity, sizeof(identity), ".%llx-%llx-%llx-%llx-%llx",
                  static_cast<unsigned long long>(info.st_dev), static_cast<unsigned long long>(info.st_ino),
                  static_cast<unsigned long long>(info.st_size), static_cast<unsigned long long>(info.st_mtim.tv_sec),
                  static_cast<unsigned long long>(info.st_mtim.tv_nsec));
    path += identity;
}

std::string intentName(const std::string& name, const PendingInstall& pending) {
    std::string result = name;
    result += kIntent;
    result += pending.target;
    result.append(pending.input, name.size());
    appendIdentity(result, pending.ready);
    if (pending.original.st_nlink) appendIdentity(result, pending.original);
    return result;
}

bool removeIntent(int dir, const PendingInstall& pending) {
    return matches(dir, pending.intent.c_str(), pending.evidence) && unlinkat(dir, pending.intent.c_str(), 0) == 0;
}

bool createIntent(int dir, const std::string& name, PendingInstall& pending) {
    pending.intent = intentName(name, pending);
    const int fd = openat(dir, pending.intent.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) {
        if (errno == EEXIST) errno = EALREADY;  // 不是目标冲突，禁止改用另一个后缀。
        return false;
    }
    const int error = fstat(fd, &pending.evidence) == 0 ? 0 : errno;
    if (close(fd) == 0 && !error) return true;
    const int reason = error ? error : errno;
    if (!error) removeIntent(dir, pending);
    errno = reason;
    return false;
}

bool repairSuffix(std::string_view suffix) {
    if (suffix == ".repair") return true;
    if (!suffix.starts_with(".repair-")) return false;
    suffix.remove_prefix(8);
    const auto split = suffix.find('-');
    return split > 0 && split != suffix.npos && split + 1 < suffix.size() &&
           suffix.substr(0, split).find_first_not_of("0123456789") == suffix.npos &&
           suffix.substr(split + 1).find_first_not_of("0123456789") == suffix.npos;
}

bool installedNames(int dir, const PendingInstall& pending, nlink_t links) {
    if (links != 1 && links != 2) {
        errno = ESTALE;
        return false;
    }
    return matches(dir, pending.target.c_str(), pending.ready, links) &&
           (links == 2 ? matches(dir, pending.input.c_str(), pending.ready, 2)
                       : storage::absent(dir, pending.input.c_str()));
}

}  // namespace

PendingState reopen(int dir, const std::string& name, const std::string& intent, PendingInstall& pending) {
    using enum PendingState;
    const std::string_view tail = std::string_view(intent).substr(name.size() + kIntent.size());
    const auto extension = tail.find(".mp4.");
    if (extension == tail.npos) return Deferred;
    const auto target = tail.substr(0, extension + 4);
    if (!storage::validName(target, false) || !target.starts_with(std::string_view(name).substr(0, 15))) return Deferred;
    const auto boundary = tail.find('.', target.size() + 1);
    if (boundary == tail.npos) return Deferred;
    const auto suffix = tail.substr(target.size(), boundary - target.size());
    const bool repair = suffix != ".recording";
    if (repair && !repairSuffix(suffix)) return Deferred;
    if (!storage::regular(dir, intent.c_str(), pending.evidence) || pending.evidence.st_size != 0) return Deferred;
    pending.target = target;
    pending.input = name;
    pending.input += suffix;
    pending.intent = intent;
    const bool exists = fstatat(dir, pending.target.c_str(), &pending.ready, AT_SYMLINK_NOFOLLOW) == 0;
    if (!exists && errno != ENOENT) return Deferred;
    const bool placed = exists && pending.ready.st_size != 0;
    if (exists && (!S_ISREG(pending.ready.st_mode) || (!placed && pending.ready.st_nlink != 1))) return Deferred;
    if (!placed && !storage::readable(dir, pending.input.c_str(), pending.ready)) return Deferred;
    if (repair) {
        struct stat original{};
        if (fstatat(dir, (name + ".recording").c_str(), &original, AT_SYMLINK_NOFOLLOW) == 0) {
            if (!S_ISREG(original.st_mode) || original.st_nlink != 1) return Deferred;
            pending.original = original;
        } else if (errno != ENOENT || !placed) return Deferred;
    }
    const auto expected = intentName(name, pending);
    if (repair && !pending.original.st_nlink) {
        // 原片已退休，清理屏障或意图删除前中断。此时只认成片身份，不再删除原片。
        if (!intent.starts_with(expected + '.')) return Deferred;
    } else if (intent != expected) return Deferred;

    if (!placed) {
        // 在占位或安装之前中断，回到原片验证，不把临时输出当作已完成录像。
        if (!removeIntent(dir, pending)) return Deferred;
        if (repair && matches(dir, pending.input.c_str(), pending.ready)) unlinkat(dir, pending.input.c_str(), 0);
        return RetrySource;
    }
    return installedNames(dir, pending, pending.ready.st_nlink) ? VerifyTarget : Deferred;
}

Publication finishInstall(int dir, const std::string& name, PendingInstall& pending, const struct stat* journal) {
    Publication result{"commit", 0, 0, 0, Commit::Installed};
    const auto fail = [&](const char* op) {
        return Publication{op, errno, 0, 0, Commit::Installed};
    };
    if (!pending.intent.empty() && !matches(dir, pending.intent.c_str(), pending.evidence))
        return fail("stat-intent");
    struct stat current{};
    if (fstatat(dir, pending.target.c_str(), &current, AT_SYMLINK_NOFOLLOW) != 0 ||
        !installedNames(dir, pending, current.st_nlink)) return fail("stat-installed");
    // 旧版本的双链接没有意图。补齐后再移除源名，第二道屏障失败也仍可重试。
    if (pending.intent.empty() && !createIntent(dir, name, pending)) return fail("create-intent");
    auto sync = syncDirectory(dir);
    if (sync == DirectorySync::Failed) return fail("fsync-install");
    if (current.st_nlink == 2) {
        if (!installedNames(dir, pending, 2) || unlinkat(dir, pending.input.c_str(), 0) != 0)
            return fail("unlinkat-source");
        sync = syncDirectory(dir);
        if (sync == DirectorySync::Failed) return fail("fsync-unlink");
    }
    if (!installedNames(dir, pending, 1)) return fail("stat-committed");
    if (pending.original.st_nlink) {
        const auto staging = name + ".recording";
        if (!matches(dir, staging.c_str(), pending.original) || unlinkat(dir, staging.c_str(), 0) != 0)
            return fail("unlinkat-original");
        // 先确认原片不会复现，再允许删除意图；否则占位改名会在下次恢复时产生副本。
        sync = syncDirectory(dir);
        if (sync == DirectorySync::Failed) return fail("fsync-retire");
    }
    // 只有原片名已退休、索引仍是调用方写入或识别过的那一个，才允许删除。
    if (journal) {
        const auto staging = name + ".recording";
        const auto index = staging + ".idx";
        if (storage::absent(dir, staging.c_str()) && matches(dir, index.c_str(), *journal) &&
            unlinkat(dir, index.c_str(), 0) != 0) return fail("unlinkat-index");
    }
    if (!removeIntent(dir, pending)) return fail("unlinkat-intent");
    result.commit = sync == DirectorySync::Durable ? Commit::Durable : Commit::BestEffort;
    return result;
}

Publication install(int dir, const std::string& name, const char* target, const struct stat& ready,
                    const struct stat* journal, const char* replacement, const struct stat* original) {
    if (replacement && (!std::string_view(replacement).starts_with(name) ||
                        !repairSuffix(std::string_view(replacement).substr(name.size()))))
        return {"repair-name", EINVAL};
    PendingInstall pending;
    pending.target = target;
    pending.input = replacement ? replacement : name + ".recording";
    pending.ready = ready;
    if (original) pending.original = *original;
    if (!createIntent(dir, name, pending)) return {"create-intent", errno};
    Publication result{"fsync-intent", 0};
    if (syncDirectory(dir) == DirectorySync::Failed) result.error = errno;
    else if (original && !matches(dir, (name + ".recording").c_str(), *original)) result = {"stat-original", errno};
    else {
        result = place(dir, pending.input.c_str(), target, ready);
        // 后端可能已经完成元数据操作却在返回时报告 I/O 错误。此时不能撤销目标锁。
        if (!result && result.error == EIO && (matches(dir, target, ready) || matches(dir, target, ready, 2)))
            result.commit = Commit::Installed;
    }
    if (!result) {
        if (!result.installed()) removeIntent(dir, pending);
        return result;
    }
    auto committed = finishInstall(dir, name, pending, journal);
    if (committed) committed.operation = result.operation;
    committed.renameError = result.renameError;
    committed.linkError = result.linkError;
    return committed;
}

bool probePublication(const char* directory) {
    const int saved = errno;
    const int dir = open(directory, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dir < 0) return false;
    char staging[64], target[64];
    const auto nonce = static_cast<unsigned long long>(std::chrono::steady_clock::now().time_since_epoch().count());
    std::snprintf(staging, sizeof(staging), ".evcam-%d-%llx.tmp", getpid(), nonce);
    std::snprintf(target, sizeof(target), ".evcam-%d-%llx.ok", getpid(), nonce);
    const int file = openat(dir, staging, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    int error = file < 0 ? errno : 0;
    if (file >= 0) {
        struct stat info{};
        const auto count = TEMP_FAILURE_RETRY(write(file, "1", 1));
        if (count != 1) error = count < 0 ? errno : EIO;
        else if (TEMP_FAILURE_RETRY(fsync(file)) != 0) error = errno;
        if (fstat(file, &info) == 0) {
            if (!error) error = place(dir, staging, target, info).error;
            if (!error && matches(dir, staging, info, 2) && matches(dir, target, info, 2) &&
                unlinkat(dir, staging, 0) != 0) error = errno;
            const char* owned = error ? staging : target;
            if ((!matches(dir, owned, info) || unlinkat(dir, owned, 0) != 0) && !error) error = errno;
            if (!error && syncDirectory(dir) == DirectorySync::Failed) error = errno;
        } else if (!error) error = errno;
        if (close(file) != 0 && !error) error = errno;
    }
    close(dir);
    errno = error ? error : saved;
    return error == 0;
}

}  // namespace evcam::writer
