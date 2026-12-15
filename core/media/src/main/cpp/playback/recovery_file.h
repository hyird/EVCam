#pragma once

#include "storage/staged_video.h"

#include <chrono>
#include <fcntl.h>
#include <unistd.h>

namespace evcam::recovery {

struct Descriptor {
    explicit Descriptor(int fd) : fd(fd) {}
    Descriptor(const Descriptor&) = delete;
    Descriptor& operator=(const Descriptor&) = delete;
    ~Descriptor() { if (fd >= 0) close(fd); }

    const int fd;
};

// Cancellation discards only our own partial remux, never its source or journal.
// A previous process may have died with the same PID and left its output behind.
class RepairFile {
public:
    explicit RepairFile(const StagedVideo& file)
        : file_(file), name_(file.name + ".repair-" + std::to_string(getpid()) + "-" +
                            std::to_string(std::chrono::steady_clock::now().time_since_epoch().count())),
          output_(openat(file.directory, name_.c_str(), O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644)) {}

    ~RepairFile() {
        if (published_ || output_.fd < 0) return;
        struct stat owned{};
        if (fstat(output_.fd, &owned) == 0 && writer::sameFile(file_.directory, name_.c_str(), owned))
            unlinkat(file_.directory, name_.c_str(), 0);
    }

    int fd() const { return output_.fd; }

    writer::Publication publish() {
        const auto result = file_.publish(output_.fd, name_.c_str());
        published_ = static_cast<bool>(result);
        return result;
    }

private:
    const StagedVideo& file_;
    const std::string name_;
    Descriptor output_;
    bool published_ = false;
};

}  // namespace evcam::recovery
