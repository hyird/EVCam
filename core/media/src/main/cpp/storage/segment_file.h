#pragma once

#include "file_publication.h"

#include <cstddef>
#include <cstdint>
#include <string>

namespace evcam::writer {

// The mux thread owns both descriptors. Recovery skips registered staging paths.
class SegmentFile {
public:
    SegmentFile() = default;
    SegmentFile(const SegmentFile&) = delete;
    SegmentFile& operator=(const SegmentFile&) = delete;
    SegmentFile(SegmentFile&& other) noexcept;
    SegmentFile& operator=(SegmentFile&& other) noexcept;
    ~SegmentFile();

    int fd() const { return fd_; }
    int indexFd() const { return indexFd_; }
    const std::string& path() const { return path_; }

    bool create(const std::string& directory, int64_t wallMs, int64_t preallocateBytes = 0);
    bool checkpoint();
    void trimPreallocation();
    void hintWriteback(int64_t minStepBytes = 512 << 10);

    // Discard only an aborted start. Preserve both files after a write failure.
    void discard();
    void retain();

    // The muxer is stopped, flushed and independently validated by the caller.
    Publication publish();

private:
    Publication publishExclusive(int dir, size_t base, std::string& target);
    void removeIndex(int dir, size_t base) const;
    void finish(bool retain);
    bool fullSync() const;

    int fd_ = -1, indexFd_ = -1, suffix_ = 0;
    bool preallocated_ = false;
    off_t flushedEnd_ = 0, hintedEnd_ = 0;
    struct stat identity_{};
    std::string stem_, staging_, index_, path_;
};

}  // namespace evcam::writer
