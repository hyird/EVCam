#include "file_publication.h"

#include <cerrno>
#include <chrono>
#include <cstdio>
#include <fcntl.h>
#include <unistd.h>

namespace evcam::writer {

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

Publication install(int dir, const char* staging, const char* target, const struct stat& source) {
    if (!sameFile(dir, staging, source)) return {"stat-source", errno};
    if (renameat2(dir, staging, dir, target, RENAME_NOREPLACE) == 0) return {"renameat2", 0};
    const int renameError = errno;
    if (renameError != ENOSYS && renameError != EINVAL && renameError != EOPNOTSUPP && renameError != EPERM)
        return {"renameat2", renameError, renameError};
    if (linkat(dir, staging, dir, target, 0) == 0) {
        // 两个名字并存时回放会拒绝这个文件。撤销失败的发布时不能误删别人的目标。
        if (sameFile(dir, staging, source, 2) && unlinkat(dir, staging, 0) == 0)
            return {"linkat", 0, renameError};
        const int error = errno;
        if (sameFile(dir, target, source, 2)) unlinkat(dir, target, 0);
        return {"unlinkat-source", error, renameError};
    }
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
    else if (!sameFile(dir, staging, source)) result = {"stat-source", errno, renameError, linkError};
    else if (!sameFile(dir, target, reserved, 1, 0)) result.error = errno;
    else result = {"renameat", renameat(dir, staging, dir, target) == 0 ? 0 : errno, renameError, linkError};
    if (!result && identified && sameFile(dir, target, reserved, 1, 0)) unlinkat(dir, target, 0);
    close(reservation);
    return result;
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
            if (!error) error = install(dir, staging, target, info).error;
            const char* owned = error ? staging : target;
            if ((!sameFile(dir, owned, info, 1, info.st_size) || unlinkat(dir, owned, 0) != 0) && !error)
                error = errno;
        } else if (!error) error = errno;
        if (close(file) != 0 && !error) error = errno;
    }
    close(dir);
    errno = error ? error : saved;
    return error == 0;
}

}  // namespace evcam::writer
