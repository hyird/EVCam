#include "staging.h"
#include "log.h"
#include "mp4.h"
#include "recording/recovery_index.h"
#include "recording/segment_timeline.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>

#include <algorithm>
#include <chrono>
#include <cinttypes>
#include <fcntl.h>
#include <memory>
#include <new>
#include <string_view>
#include <unistd.h>

namespace evcam {
namespace {

template <auto Release>
struct Releaser {
    template <class T>
    void operator()(T* value) const { Release(value); }
};

using Format = std::unique_ptr<AMediaFormat, Releaser<AMediaFormat_delete>>;
using Extractor = std::unique_ptr<AMediaExtractor, Releaser<AMediaExtractor_delete>>;
using Muxer = std::unique_ptr<AMediaMuxer, Releaser<AMediaMuxer_delete>>;
constexpr uint32_t kSync = AMEDIAEXTRACTOR_SAMPLE_FLAG_SYNC;
constexpr uint32_t kMaxSample = 64U << 20;

// Use a single bounded sample buffer; never map the whole interrupted video.
struct Buffer {
    std::unique_ptr<uint8_t[]> bytes;
    size_t capacity = 0;

    bool reserve(size_t size) {
        if (!size || size > kMaxSample) return false;
        if (capacity >= size) return true;
        bytes.reset(new (std::nothrow) uint8_t[size]);
        capacity = size;
        return bytes != nullptr;
    }
};

bool videoFormat(AMediaFormat* format) {
    const char* mime = nullptr;
    int32_t width, height;
    if (!format || !AMediaFormat_getString(format, AMEDIAFORMAT_KEY_MIME, &mime) || !mime ||
        !AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_WIDTH, &width) || width <= 0 ||
        !AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_HEIGHT, &height) || height <= 0) return false;
    const bool hevc = std::string_view(mime) == "video/hevc";
    if (!hevc && std::string_view(mime) != "video/avc") return false;
    const auto csd = [format](const char* key) {
        void* data = nullptr;
        size_t size = 0;
        return AMediaFormat_getBuffer(format, key, &data, &size) && data && size > 4;
    };
    return csd(AMEDIAFORMAT_KEY_CSD_0) && (hevc || csd(AMEDIAFORMAT_KEY_CSD_1));
}

struct Remux {
    Muxer muxer;
    writer::Mp4Clock clock;
    ssize_t track = -1;

    bool start(int fd, AMediaFormat* format) {
        muxer.reset(AMediaMuxer_new(fd, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4));
        if (!muxer) return false;
        track = AMediaMuxer_addTrack(muxer.get(), format);
        return track >= 0 && AMediaMuxer_start(muxer.get()) == AMEDIA_OK;
    }

    bool write(const uint8_t* bytes, size_t size, int64_t ptsUs, bool sync) {
        AMediaCodecBufferInfo info{};
        info.size = static_cast<int32_t>(size);
        info.presentationTimeUs = clock.next(ptsUs);
        info.flags = sync ? kSync : 0;
        return AMediaMuxer_writeSampleData(muxer.get(), track, bytes, &info) == AMEDIA_OK;
    }

    bool finish() {
        const auto result = AMediaMuxer_stop(muxer.get());
        muxer.reset();
        return result == AMEDIA_OK;
    }
};

struct Extracted {
    uint32_t count = 0;
    bool ordered = true;

    bool matches(uint32_t expected) const { return ordered && count == expected; }
};

// With no output, read through every sample to distinguish a playable first
// frame from a complete video. A short read can be salvaged by a second pass.
Extracted extract(int source, off_t size, uint32_t expected, int output = -1) {
    Extractor reader(AMediaExtractor_new());
    if (!reader || AMediaExtractor_setDataSourceFd(reader.get(), source, 0, size) != AMEDIA_OK ||
        AMediaExtractor_getTrackCount(reader.get()) != 1 ||
        AMediaExtractor_selectTrack(reader.get(), 0) != AMEDIA_OK) return {};
    Format format(AMediaExtractor_getTrackFormat(reader.get(), 0));
    Remux remux;
    if (!videoFormat(format.get()) || (output >= 0 && !remux.start(output, format.get()))) return {};
    Buffer buffer;
    Extracted result;
    int64_t latestUs = -1;
    while (result.count < expected) {
        const auto bytes = AMediaExtractor_getSampleSize(reader.get());
        const auto pts = AMediaExtractor_getSampleTime(reader.get());
        const auto flags = AMediaExtractor_getSampleFlags(reader.get());
        const bool sync = flags & kSync;
        if (pts < 0 || latestUs - pts > writer::kMuxAdjustmentUs || (!result.count && !sync) ||
            (flags & AMEDIAEXTRACTOR_SAMPLE_FLAG_ENCRYPTED) || bytes <= 0 || !buffer.reserve(bytes) ||
            AMediaExtractor_readSampleData(reader.get(), buffer.bytes.get(), bytes) != bytes) break;
        // Older muxers can repeat or slightly reverse PTS on intact samples.
        // Remux the whole readable run instead of discarding everything after it.
        if (pts <= latestUs) result.ordered = false;
        latestUs = std::max(latestUs, pts);
        if (output >= 0 && !remux.write(buffer.bytes.get(), bytes, pts, sync)) return {};
        ++result.count;
        if (!AMediaExtractor_advance(reader.get())) break;
    }
    if (output >= 0 && !remux.finish()) return {};
    return result;
}

// A process/power loss before stop() generally leaves no moov at all. The
// writer's journal supplies the exact CSD, timestamps, frame sizes and hashes;
// never guess a frame rate or scan arbitrary mdat bytes for apparent keyframes.
uint32_t replayIndex(const StagedVideo& file, const mp4::Layout& layout, int index,
                     writer::RecoveryHeader& header, int output) {
    Format format(AMediaFormat_new());
    if (!format) return 0;
    AMediaFormat_setString(format.get(), AMEDIAFORMAT_KEY_MIME, header.hevc ? "video/hevc" : "video/avc");
    AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_WIDTH, header.width);
    AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_HEIGHT, header.height);
    AMediaFormat_setBuffer(format.get(), AMEDIAFORMAT_KEY_CSD_0, header.csd0.data(), header.csd0.size());
    if (!header.hevc)
        AMediaFormat_setBuffer(format.get(), AMEDIAFORMAT_KEY_CSD_1, header.csd1.data(), header.csd1.size());
    Remux remux;
    if (!videoFormat(format.get())) return 0;
    Buffer buffer;
    writer::RecoverySample sample{};
    uint32_t count = 0;
    off_t offset = layout.payload;
    int64_t previous = -1;
    while (writer::readRecoverySample(index, sample)) {
        if (sample.ptsUs <= previous || (!count && !sample.sync) || sample.size > layout.end - offset ||
            !buffer.reserve(sample.size) || !mp4::readAt(file.source, buffer.bytes.get(), sample.size, offset) ||
            !writer::toAnnexB(buffer.bytes.get(), sample)) break;
        if (!count && !remux.start(output, format.get())) return 0;
        if (!remux.write(buffer.bytes.get(), sample.size, sample.ptsUs, sample.sync)) return 0;
        offset += sample.size;
        previous = sample.ptsUs;
        ++count;
    }
    return count && remux.finish() ? count : 0;
}

// Only remove the exact index or temporary file we opened, never a replacement.
void unlinkOpened(int directory, const char* name, int fd) {
    struct stat opened, current;
    if (fstat(fd, &opened) == 0 && fstatat(directory, name, &current, AT_SYMLINK_NOFOLLOW) == 0 &&
        opened.st_dev == current.st_dev && opened.st_ino == current.st_ino)
        unlinkat(directory, name, 0);
}

bool repair(const StagedVideo& file, const mp4::Layout& layout, uint32_t prefix,
            int index, writer::RecoveryHeader& header) {
    const auto temporary = file.name + ".repair-" + std::to_string(getpid());
    const int output = openat(file.directory, temporary.c_str(),
                              O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644);
    if (output < 0) return false;
    const auto count = prefix ? extract(file.source, layout.readable, prefix, output).count
                              : replayIndex(file, layout, index, header, output);
    bool published = false;
    struct stat result;
    if (count && (!prefix || count == prefix) && fstat(output, &result) == 0) {
        const auto rebuilt = mp4::inspect(output, result.st_size);
        if (rebuilt.complete && rebuilt.samples == count && extract(output, result.st_size, count).matches(count))
            published = file.publish(output, temporary.c_str());
    }
    if (!published) unlinkOpened(file.directory, temporary.c_str(), output);
    close(output);
    return published;
}

void recoverOne(const StagedVideo& file) {
    const auto started = std::chrono::steady_clock::now();
    const auto layout = mp4::inspect(file.source, file.original.st_size);
    if (!layout.payload) {
        logWarn("Recovery skipped %s: no media payload (size=%" PRId64 ")",
                file.name.c_str(), static_cast<int64_t>(file.original.st_size));
        return;
    }
    const auto prefix = layout.samples ? extract(file.source, layout.readable, layout.samples) : Extracted{};
    const auto sidecar = file.name + ".recording.idx";
    const int index = openat(file.directory, sidecar.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    struct stat info;
    writer::RecoveryHeader header{};
    const bool indexed = index >= 0 && fstat(index, &info) == 0 && S_ISREG(info.st_mode) &&
                         info.st_nlink == 1 && writer::readRecoveryHeader(index, header);
    bool published = false;
    const char* mode = "none";
    if (layout.complete && prefix.matches(layout.samples)) {
        mode = "direct";
        published = file.publish(file.source);
    } else if (prefix.count || indexed) {
        mode = prefix.count ? "extract_remux" : "index_replay";
        published = repair(file, layout, prefix.count, index, header);
    }
    const int64_t elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - started).count();
    if (published) {
        logInfo("Recovered %s mode=%s size=%" PRId64 "KB samples=%u indexed=%d elapsed=%" PRId64 "ms",
                file.name.c_str(), mode, static_cast<int64_t>(file.original.st_size >> 10),
                prefix.count ? prefix.count : layout.samples, indexed ? 1 : 0, elapsedMs);
    } else {
        logWarn("Recovery failed %s mode=%s size=%" PRId64 "KB layoutSamples=%u prefix=%u indexed=%d elapsed=%" PRId64 "ms",
                file.name.c_str(), mode, static_cast<int64_t>(file.original.st_size >> 10),
                layout.samples, prefix.count, indexed ? 1 : 0, elapsedMs);
    }
    if (published && indexed) unlinkOpened(file.directory, sidecar.c_str(), index);
    if (index >= 0) close(index);
}

}  // namespace

void recoverRecordings(const std::vector<std::string>& directories) {
    visitStaging(directories, recoverOne);
}

}  // namespace evcam
