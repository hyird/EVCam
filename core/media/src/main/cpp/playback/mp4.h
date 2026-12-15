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
    bool startsWithSync = false;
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

struct TrackTable {
    uint32_t samples = 0;
    bool startsWithSync = false;
};

// MediaExtractor reports the same end condition for a truncated sample and
// clean EOS. Read the single video track's declared sample count and sync table
// directly in-process without a Binder round-trip to media.extractor.
inline TrackTable inspectMovie(int fd, off_t start, off_t end) {
    off_t trakStart = 0, trakEnd = 0;
    unsigned tracks = 0;
    for (unsigned i = 0; start < end; ++i) {
        Box child;
        if (i == 1024 || !child.read(fd, start, end)) return {};
        if (child.type() == "trak") {
            if (++tracks > 1) return {};
            trakStart = child.payload;
            trakEnd = child.end;
        }
        start = child.end;
    }
    if (tracks != 1) return {};
    for (const auto wanted : {"mdia", "minf", "stbl"}) {
        Box child;
        for (unsigned i = 0; ; ++i) {
            if (i == 1024 || !child.read(fd, trakStart, trakEnd)) return {};
            if (child.type() == wanted) break;
            trakStart = child.end;
        }
        trakStart = child.payload;
        trakEnd = child.end;
    }
    uint32_t samples = 0;
    bool foundStsz = false, foundStss = false, startsWithSync = false;
    for (unsigned i = 0; trakStart < trakEnd; ++i) {
        Box child;
        if (i == 1024 || !child.read(fd, trakStart, trakEnd)) return {};
        if (child.type() == "stsz") {
            if (foundStsz) return {};
            uint8_t fields[12];
            if (child.end - child.payload < 12 || !readAt(fd, fields, sizeof(fields), child.payload)) return {};
            samples = word(fields + 8);
            if (!word(fields + 4) && samples > (child.end - child.payload - 12) / 4) return {};
            foundStsz = true;
        } else if (child.type() == "stss") {
            if (foundStss) return {};
            uint8_t fields[12];
            if (child.end - child.payload < 8 || !readAt(fd, fields, 8, child.payload)) return {};
            const auto entries = word(fields + 4);
            if (entries > (child.end - child.payload - 8) / 4) return {};
            if (entries >= 1) {
                if (!readAt(fd, fields + 8, 4, child.payload + 8)) return {};
                startsWithSync = word(fields + 8) == 1;
            }
            foundStss = true;
        }
        trakStart = child.end;
    }
    if (!foundStsz || !samples) return {};
    if (!foundStss) startsWithSync = true;
    return {samples, startsWithSync};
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
            const auto table = detail::inspectMovie(fd, box.payload, box.end);
            layout.samples = table.samples;
            layout.startsWithSync = table.startsWithSync;
        } else if (box.type() == "moof" || box.type() == "ftyp") {
            return {};
        }
    }
    layout.complete = layout.payload && layout.samples && layout.startsWithSync && !truncated;
    return layout;
}

}  // namespace evcam::mp4
