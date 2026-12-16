#include "staging.h"

#include "diagnostics/log.h"
#include "diagnostics/timing.h"
#include "recovery_file.h"
#include "recovery_samples.h"
#include "storage/file_publication.h"
#include "storage/mp4.h"
#include "storage/mp4_clock.h"
#include "storage/recovery_index.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>

#include <algorithm>
#include <chrono>
#include <cinttypes>
#include <fcntl.h>
#include <memory>
#include <optional>
#include <string_view>
#include <unistd.h>

namespace evcam {
namespace {

template <auto Release>
struct Releaser {
    template <class T>
    void operator()(T* value) const { Release(value); }
};

using recovery::Pause;
using Format = std::unique_ptr<AMediaFormat, Releaser<AMediaFormat_delete>>;
using Extractor = std::unique_ptr<AMediaExtractor, Releaser<AMediaExtractor_delete>>;
using Muxer = std::unique_ptr<AMediaMuxer, Releaser<AMediaMuxer_delete>>;
constexpr uint32_t kSync = AMEDIAEXTRACTOR_SAMPLE_FLAG_SYNC;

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

// expected 已按 mdat 边界裁到完整样本。提前结束可能是 I/O 或资源故障，
// 此时放弃本次恢复，既不能发布已读前缀，也不能改走索引重试。
std::optional<Extracted> extract(int source, off_t size, uint32_t expected, int output = -1) {
    if (Pause::active()) return {};
    if (!expected) return Extracted{};
    Extractor reader(AMediaExtractor_new());
    if (!reader || AMediaExtractor_setDataSourceFd(reader.get(), source, 0, size) != AMEDIA_OK ||
        AMediaExtractor_getTrackCount(reader.get()) != 1 ||
        AMediaExtractor_selectTrack(reader.get(), 0) != AMEDIA_OK) return {};
    Format format(AMediaExtractor_getTrackFormat(reader.get(), 0));
    Remux remux;
    if (Pause::active() || !videoFormat(format.get()) || (output >= 0 && !remux.start(output, format.get()))) return {};
    recovery::SampleBuffer buffer;
    Extracted result;
    int64_t latestUs = -1;
    while (result.count < expected) {
        if (Pause::active()) return {};
        const auto bytes = AMediaExtractor_getSampleSize(reader.get());
        const auto pts = AMediaExtractor_getSampleTime(reader.get());
        const auto flags = AMediaExtractor_getSampleFlags(reader.get());
        if (bytes <= 0 || pts < 0 || flags == UINT32_MAX) return {};
        const bool sync = flags & kSync;
        if (latestUs - pts > writer::kMuxAdjustmentUs || (!result.count && !sync) ||
            (flags & AMEDIAEXTRACTOR_SAMPLE_FLAG_ENCRYPTED)) break;
        if (Pause::active()) return {};
        auto* data = buffer.reserve(bytes);
        if (!data || AMediaExtractor_readSampleData(reader.get(), data, bytes) != bytes) return {};
        if (Pause::active()) return {};
        // Older muxers can repeat or slightly reverse PTS on intact samples.
        // Remux the whole readable run instead of discarding everything after it.
        if (pts <= latestUs) result.ordered = false;
        latestUs = std::max(latestUs, pts);
        if (output >= 0 && !remux.write(data, bytes, pts, sync)) return {};
        ++result.count;
        if (Pause::active() || (result.count < expected && !AMediaExtractor_advance(reader.get()))) return {};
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
    const auto count = recovery::replaySamples(file.source, layout, index,
        [&](const uint8_t* bytes, const writer::RecoverySample& sample) {
            if (!remux.muxer && !remux.start(output, format.get())) return false;
            return remux.write(bytes, sample.size, sample.ptsUs, sample.sync);
        });
    return count && remux.finish() ? count : 0;
}

writer::Publication repair(const StagedVideo& file, const mp4::Layout& layout, uint32_t prefix,
                           int index, writer::RecoveryHeader& header, uint32_t& count) {
    recovery::RepairFile temporary(file);
    const int output = temporary.fd();
    if (output < 0) return {"openat-repair", errno};
    count = prefix ? extract(file.source, layout.readable, prefix, output).value_or(Extracted{}).count
                   : replayIndex(file, layout, index, header, output);
    if (Pause::active()) return {"recording-active", ECANCELED};
    if (!count || (prefix && count != prefix)) return {"remux-samples", EBADMSG};
    struct stat rebuiltFile{};
    if (fstat(output, &rebuiltFile) != 0) return {"stat-repair", errno};
    const auto rebuilt = mp4::inspect(output, rebuiltFile.st_size, Pause::active);
    const bool valid = rebuilt.complete && rebuilt.samples == count &&
                       mp4::verifyDirectPublish(output, rebuiltFile.st_size, rebuilt, Pause::active);
    if (Pause::active()) return {"recording-active", ECANCELED};
    if (!valid) return {"validate-repair", EBADMSG};
    return temporary.publish();
}

void recoverOne(const StagedVideo& file) {
    const auto started = std::chrono::steady_clock::now();
    const auto layout = mp4::inspect(file.source, file.original.st_size, Pause::active);
    if (Pause::active()) return;
    if (!layout.payload) {
        logWarn("Recovery skipped %s: no media payload (size=%" PRId64 ")",
                file.name.c_str(), static_cast<int64_t>(file.original.st_size));
        return;
    }
    const auto sidecar = file.name + ".recording.idx";
    recovery::Descriptor journal(openat(file.directory, sidecar.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC));
    const int index = journal.fd;
    struct stat info;
    writer::RecoveryHeader header{};
    auto status = writer::RecoveryRead::End;
    if (index < 0) {
        if (errno != ENOENT) status = writer::RecoveryRead::Error;
    } else if (fstat(index, &info) != 0) {
        status = writer::RecoveryRead::Error;
    } else if (S_ISREG(info.st_mode) && info.st_nlink == 1) {
        status = writer::readRecoveryHeader(index, header);
    }
    if (Pause::active()) return;
    if (status == writer::RecoveryRead::Error) {
        logWarn("Recovery deferred %s: cannot read index (errno=%d)", file.name.c_str(), errno);
        return;
    }
    const bool indexed = status == writer::RecoveryRead::Ready;

    writer::Publication result{"no-valid-samples", EBADMSG};
    const char* mode = "none";
    uint32_t samples = 0;
    if (layout.complete && mp4::verifyDirectPublish(file.source, file.original.st_size, layout, Pause::active)) {
        if (Pause::active()) return;
        mode = "direct";
        samples = layout.samples;
        result = file.publish(file.source);
    } else {
        const auto prefix = extract(file.source, layout.readable, layout.readableSamples);
        if (Pause::active()) return;
        if (!prefix) {
            logWarn("Recovery deferred %s: cannot extract expected samples", file.name.c_str());
            return;
        }
        samples = prefix->count;
        if (layout.complete && prefix->matches(layout.samples)) {
            mode = "direct";
            result = file.publish(file.source);
        } else if (prefix->count || indexed) {
            mode = prefix->count ? "extract_remux" : "index_replay";
            result = repair(file, layout, prefix->count, index, header, samples);
        }
    }
    const int64_t elapsedMs = elapsedUsSince(started) / 1000;
    if (result) {
        logInfo("Recovered %s mode=%s size=%" PRId64 "KB samples=%u indexed=%d elapsed=%" PRId64 "ms"
                " op=%s renameat2Errno=%d linkatErrno=%d",
                file.name.c_str(), mode, static_cast<int64_t>(file.original.st_size >> 10),
                samples, indexed ? 1 : 0, elapsedMs, result.operation, result.renameError, result.linkError);
        if (indexed) {
            struct stat current{};
            // 重封装发布后原片若仍在（删除失败或已被替换），必须给它保留索引。
            if (fstatat(file.directory, (file.name + ".recording").c_str(), &current, AT_SYMLINK_NOFOLLOW) != 0 &&
                errno == ENOENT && writer::sameFile(file.directory, sidecar.c_str(), info, 1, info.st_size))
                unlinkat(file.directory, sidecar.c_str(), 0);
        }
    } else if (!Pause::active() && result.error != ECANCELED) {
        logWarn("Recovery failed %s mode=%s size=%" PRId64 "KB layoutSamples=%u samples=%u indexed=%d elapsed=%" PRId64
                "ms op=%s errno=%d renameat2Errno=%d linkatErrno=%d",
                file.name.c_str(), mode, static_cast<int64_t>(file.original.st_size >> 10),
                layout.samples, samples, indexed ? 1 : 0, elapsedMs,
                result.operation, result.error, result.renameError, result.linkError);
    }
}

}  // namespace

void recoverRecordings(const std::vector<std::string>& directories) {
    visitStaging(directories, recoverOne);
}

}  // namespace evcam
