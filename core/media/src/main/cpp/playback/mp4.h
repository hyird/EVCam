#pragma once

#include <cerrno>
#include <cstdint>
#include <initializer_list>
#include <string_view>
#include <unistd.h>

namespace evcam::mp4 {

inline bool readAt(int fd, void* destination, size_t size, off_t offset) {
    auto* next = static_cast<uint8_t*>(destination);
    while (size) {
        const auto count = TEMP_FAILURE_RETRY(pread(fd, next, size, offset));
        if (count <= 0) return false;
        next += count;
        offset += count;
        size -= count;
    }
    return true;
}

struct Layout {
    off_t payload = 0;
    off_t end = 0;
    off_t readable = 0;
    uint32_t samples = 0;
    bool complete = false;
};

namespace detail {

inline uint32_t word(const uint8_t* data) {
    return (uint32_t{data[0]} << 24) | (uint32_t{data[1]} << 16) | (uint32_t{data[2]} << 8) | data[3];
}

struct Box {
    uint8_t header[16];
    off_t payload;
    off_t end;
    bool truncated;

    std::string_view type() const { return {reinterpret_cast<const char*>(header + 4), 4}; }

    bool read(int fd, off_t start, off_t limit) {
        if (limit - start < 8 || !readAt(fd, header, 8, start)) return false;
        uint64_t size = word(header);
        payload = start + 8;
        if (size == 1) {
            if (limit - payload < 8 || !readAt(fd, header + 8, 8, payload)) return false;
            size = (uint64_t{word(header + 8)} << 32) | word(header + 12);
            payload += 8;
        }
        // Android leaves the extended mdat size at zero until muxer.stop().
        truncated = !size || size > static_cast<uint64_t>(limit - start);
        if (truncated && type() != "mdat") return false;
        end = truncated ? limit : start + static_cast<off_t>(size);
        return end >= payload;
    }
};

// MediaExtractor reports the same end condition for a truncated sample and
// clean EOS. Read the single video track's declared sample count independently.
inline uint32_t sampleCount(int fd, off_t start, off_t end) {
    for (const auto wanted : {"trak", "mdia", "minf", "stbl", "stsz"}) {
        Box child;
        for (unsigned i = 0; ; ++i) {
            if (i == 1024 || !child.read(fd, start, end)) return 0;
            if (child.type() == wanted) break;
            start = child.end;
        }
        start = child.payload;
        end = child.end;
    }
    uint8_t fields[12];
    if (end - start < 12 || !readAt(fd, fields, sizeof(fields), start)) return 0;
    const auto samples = word(fields + 8);
    if (!word(fields + 4) && samples > (end - start - 12) / 4) return 0;
    return samples;
}

}  // namespace detail

// Only the non-fragmented, one-mdat MP4 layout produced by our muxer is eligible.
// An incomplete layout may locate bytes for journal recovery, never direct publish.
inline Layout inspect(int fd, off_t length) {
    detail::Box box;
    if (!box.read(fd, 0, length) || box.type() != "ftyp" || box.end - box.payload < 8) return {};
    Layout layout;
    bool truncated = false;
    for (unsigned i = 0; box.end < length; ++i) {
        if (i == 1024 || !box.read(fd, box.end, length)) return layout;
        layout.readable = box.end;
        if (box.type() == "mdat") {
            if (layout.payload || box.payload == box.end) return {};
            layout.payload = box.payload;
            layout.end = box.end;
            truncated = box.truncated;
        } else if (box.type() == "moov") {
            if (layout.samples) return {};
            layout.samples = detail::sampleCount(fd, box.payload, box.end);
        } else if (box.type() == "moof" || box.type() == "ftyp") {
            return {};
        }
    }
    layout.complete = layout.payload && layout.samples && !truncated;
    return layout;
}

}  // namespace evcam::mp4
