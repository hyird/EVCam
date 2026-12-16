#pragma once

#include <bit>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <new>
#include <unistd.h>
#include <vector>

namespace evcam::writer {

// The index contains no frame payload. A torn tail cannot make earlier records
// unreadable. The MP4 writer replaces four-byte Annex B prefixes with lengths;
// verify each reconstructed access unit against the actual encoder output.
struct RecoveryHeader {
    bool hevc;
    int width, height;
    std::vector<uint8_t> csd0, csd1;
};

struct RecoverySample {
    int64_t ptsUs;
    bool sync;
    uint32_t size, fingerprint;
};

// 完整记录、记录间 EOF、截断或非法记录、可重试的系统故障。
enum class RecoveryRead { Ready, End, Damaged, Error };

namespace index {

static_assert(std::endian::native == std::endian::little);
constexpr uint32_t kMagic = 0x31435645;  // EVC1
constexpr size_t kMaxCsd = 1 << 20;
constexpr size_t kMaxSample = 64 << 20;
constexpr uint8_t kStart[] = {0, 0, 0, 1};

inline bool validFormat(bool hevc, int width, int height, size_t len0, size_t len1) {
    return width > 0 && height > 0 && width <= 16384 && height <= 16384 &&
           len0 > 0 && len0 <= kMaxCsd && (hevc ? len1 == 0 : len1 > 0 && len1 <= kMaxCsd);
}

inline bool writeAll(int fd, const void* data, size_t size) {
    auto* bytes = static_cast<const uint8_t*>(data);
    while (size) {
        const ssize_t count = TEMP_FAILURE_RETRY(write(fd, bytes, size));
        if (count < 0) return false;
        if (!count) {
            errno = EIO;
            return false;
        }
        bytes += count;
        size -= count;
    }
    return true;
}

inline RecoveryRead readAll(int fd, void* data, size_t size) {
    auto* bytes = static_cast<uint8_t*>(data);
    while (size) {
        const ssize_t count = TEMP_FAILURE_RETRY(read(fd, bytes, size));
        if (count < 0) return RecoveryRead::Error;
        if (!count) return bytes == data ? RecoveryRead::End : RecoveryRead::Damaged;
        bytes += count;
        size -= count;
    }
    return RecoveryRead::Ready;
}

inline uint32_t fingerprint(const uint8_t* data, size_t size, uint32_t hash = 2166136261u) {
    constexpr uint32_t kPrime = 16777619u;
    size_t i = 0;
    for (; i + 8 <= size; i += 8) {
        hash = (hash ^ data[i]) * kPrime;
        hash = (hash ^ data[i + 1]) * kPrime;
        hash = (hash ^ data[i + 2]) * kPrime;
        hash = (hash ^ data[i + 3]) * kPrime;
        hash = (hash ^ data[i + 4]) * kPrime;
        hash = (hash ^ data[i + 5]) * kPrime;
        hash = (hash ^ data[i + 6]) * kPrime;
        hash = (hash ^ data[i + 7]) * kPrime;
    }
    for (; i < size; ++i) hash = (hash ^ data[i]) * kPrime;
    return hash;
}

}  // namespace index

inline bool writeRecoveryHeader(int fd, bool hevc, int width, int height,
                                const void* csd0, size_t len0, const void* csd1, size_t len1) {
    if (!index::validFormat(hevc, width, height, len0, len1)) {
        errno = EINVAL;
        return false;
    }
    const uint32_t header[] = {index::kMagic, hevc, static_cast<uint32_t>(width),
                               static_cast<uint32_t>(height), static_cast<uint32_t>(len0),
                               static_cast<uint32_t>(len1)};
    return index::writeAll(fd, header, sizeof(header)) && index::writeAll(fd, csd0, len0) &&
           index::writeAll(fd, csd1, len1);
}

inline RecoveryRead readRecoveryHeader(int fd, RecoveryHeader& result) {
    uint32_t header[6];
    auto status = index::readAll(fd, header, sizeof(header));
    if (status != RecoveryRead::Ready) return status;
    if (header[0] != index::kMagic || header[1] > 1 ||
        !index::validFormat(header[1], header[2], header[3], header[4], header[5]))
        return RecoveryRead::Damaged;
    result.hevc = header[1];
    result.width = header[2];
    result.height = header[3];
    try {
        result.csd0.resize(header[4]);
        result.csd1.resize(header[5]);
    } catch (const std::bad_alloc&) {
        errno = ENOMEM;
        return RecoveryRead::Error;
    }
    status = index::readAll(fd, result.csd0.data(), result.csd0.size());
    if (status == RecoveryRead::Ready)
        status = index::readAll(fd, result.csd1.data(), result.csd1.size());
    return status == RecoveryRead::End ? RecoveryRead::Damaged : status;
}

inline constexpr size_t kRecoverySampleRecordBytes = 20;

struct RecoveryDigest {
    uint32_t size, fingerprint;
};

inline RecoveryDigest recoveryDigest(const uint8_t* data, size_t size) {
    if (!size || size > index::kMaxSample) return {};
    // MPEG4Writer adds a length even for buffers without a leading start code.
    const bool prefix = size >= 4 && std::memcmp(data, index::kStart, 4) == 0;
    const size_t length = prefix ? size : size + 4;
    if (length > index::kMaxSample || length <= 4) return {};
    const auto hash = prefix ? index::fingerprint(data, size) :
                      index::fingerprint(data, size, index::fingerprint(index::kStart, 4));
    return {static_cast<uint32_t>(length), hash};
}

inline bool encodeRecoverySample(uint8_t (&out)[kRecoverySampleRecordBytes], int64_t ptsUs, bool sync,
                                 RecoveryDigest digest) {
    if (!digest.size || ptsUs < 0) {
        errno = EINVAL;
        return false;
    }
    const uint32_t sample[] = {static_cast<uint32_t>(ptsUs), static_cast<uint32_t>(ptsUs >> 32),
                               sync, digest.size, digest.fingerprint};
    std::memcpy(out, sample, sizeof(sample));
    return true;
}

inline bool writeRecoverySample(int fd, int64_t ptsUs, bool sync, const uint8_t* data, size_t size) {
    uint8_t encoded[kRecoverySampleRecordBytes];
    return encodeRecoverySample(encoded, ptsUs, sync, recoveryDigest(data, size)) &&
           index::writeAll(fd, encoded, sizeof(encoded));
}

inline RecoveryRead readRecoverySample(int fd, RecoverySample& result) {
    uint32_t sample[5];
    const auto status = index::readAll(fd, sample, sizeof(sample));
    if (status != RecoveryRead::Ready) return status;
    if (sample[1] > INT32_MAX || sample[2] > 1 || sample[3] <= 4 || sample[3] > index::kMaxSample)
        return RecoveryRead::Damaged;
    result = {(static_cast<int64_t>(sample[1]) << 32) | sample[0], sample[2] != 0, sample[3], sample[4]};
    return RecoveryRead::Ready;
}

inline bool toAnnexB(uint8_t* data, const RecoverySample& sample) {
    uint32_t pos = 0;
    while (pos < sample.size) {
        if (sample.size - pos <= 4) return false;
        auto* nal = data + pos;
        const uint32_t length = (uint32_t{nal[0]} << 24) | (nal[1] << 16) | (nal[2] << 8) | nal[3];
        if (!length || length > sample.size - pos - 4) return false;
        std::memcpy(nal, index::kStart, 4);
        pos += 4 + length;
    }
    return index::fingerprint(data, sample.size) == sample.fingerprint;
}

}  // namespace evcam::writer
