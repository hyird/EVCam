#include "segment_writer.h"

#include "bitrate_control.h"
#include "gop_order.h"
#include "log.h"
#include "playback/mp4.h"
#include "recovery_index.h"
#include "sample_queue.h"
#include "segment_budget.h"
#include "segment_file.h"
#include "segment_space.h"
#include "segment_timeline.h"
#include "trace.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>
#include <pthread.h>
#include <sys/resource.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cinttypes>
#include <cstring>
#include <mutex>
#include <new>
#include <optional>
#include <span>
#include <system_error>
#include <thread>
#include <utility>
#include <vector>

namespace evcam {
namespace {

constexpr char kAvc[] = "video/avc";
constexpr char kHevc[] = "video/hevc";
constexpr int64_t kCheckpointUs = 5'000'000;
constexpr int64_t kWritebackStepBytes = 512 << 10;
constexpr int kColorFormatSurface = 0x7f000789;
constexpr int kBitrateModeVbr = 1;
// MediaCodec.BUFFER_FLAG_KEY_FRAME, named in the NDK only from API 34.
constexpr uint32_t kSyncSample = 1;
constexpr int64_t kDefaultDrainMs = 2000;
constexpr int64_t kPollUs = 20000;

template <auto Release>
struct Releaser {
    template <class T>
    void operator()(T* value) const { Release(value); }
};

using Format = std::unique_ptr<AMediaFormat, Releaser<AMediaFormat_delete>>;
using Muxer = std::unique_ptr<AMediaMuxer, Releaser<AMediaMuxer_delete>>;
using Codec = std::unique_ptr<AMediaCodec, Releaser<AMediaCodec_delete>>;
using Window = std::unique_ptr<ANativeWindow, Releaser<ANativeWindow_release>>;
using Timeline = writer::SegmentTimeline;
using Stage = RecordingStage;
using Clock = std::chrono::steady_clock;

int64_t elapsedUsSince(Clock::time_point start) {
    return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - start).count();
}

bool check(media_status_t status, const char* operation) {
    if (status == AMEDIA_OK) return true;
    setError("%s failed: %d", operation, status);
    return false;
}

bool preflight(const SegmentOptions& options, int bitrate, int64_t observedRate = 0) {
    const auto target = writer::spaceTarget(bitrate, options.segmentDurationMs, options.reservedBytes, observedRate);
    if (writer::checkSpace(options.directory, target, false)) return true;
    setError("Cannot reserve %lld bytes in %s: %s", static_cast<long long>(target),
             options.directory.c_str(), strerror(errno));
    return false;
}

bool validateSegment(int fd, int64_t mediaBytes, uint32_t expectedSamples) {
    // Flush deferred storage errors and verify the MP4 box hierarchy, sample count
    // and opening sync entry in-process without a Binder round-trip to MediaExtractor.
    struct stat file{};
    if (TEMP_FAILURE_RETRY(fsync(fd)) != 0 || fstat(fd, &file) != 0) {
        setError("Cannot flush MP4: %s", strerror(errno));
        return false;
    }
    const auto layout = mp4::inspect(fd, file.st_size);
    if (file.st_size < mediaBytes || !layout.complete || !layout.startsWithSync ||
        layout.samples != expectedSamples) {
        setError("Invalid MP4: size=%" PRId64 " mediaBytes=%" PRId64 " complete=%d sync=%d samples=%u expected=%u",
                 static_cast<int64_t>(file.st_size), mediaBytes,
                 layout.complete ? 1 : 0, layout.startsWithSync ? 1 : 0,
                 layout.samples, expectedSamples);
        return false;
    }
    return true;
}

}  // namespace

struct SegmentWriter::Impl {
    Impl(const RecordingConfig& config, Finalized finalized, const std::shared_ptr<RecordingFault>& fault)
        : options{config.directory, config.segmentDurationMs, config.reservedBytes},
          finalized(std::move(finalized)), fault(fault), hevc(config.hevc), width(config.width), height(config.height),
          laneCount(config.dual ? 2 : 1), initialBitrate(config.bitrate), bitrate(config.bitrate),
          timeline(config.startWallMs, config.segmentDurationMs, config.rateHint,
                   writer::GopOrder::periodicFrames(config.codecName)) {}

    ~Impl() { stop(kDefaultDrainMs); }

    std::mutex optionsMutex;
    SegmentOptions options;
    std::optional<SegmentOptions> pending;
    const Finalized finalized;
    const std::shared_ptr<RecordingFault> fault;
    const bool hevc;
    const int width, height, laneCount, initialBitrate;
    struct Lane {
        Codec codec;
        Window surface;
        writer::SampleQueue queue;
        std::vector<Format> formats;
        bool formatted = false, codecEos = false, eos = false;
    };
    std::array<Lane, 2> lanes;
    writer::GopOrder order;
    std::thread worker;
    writer::SegmentFile file;
    std::atomic<int64_t> drainMs{-1};
    std::atomic<int64_t> dequeued{0}, written{0}, bytes{0}, lastWrittenPtsUs{-1};
    std::atomic<int> segment{0};
    writer::BitrateControl bitrate;
    std::atomic<bool> failed{false}, interrupted{false}, wantThumbnail{true};
    MuxActivity activity;
    std::atomic<int64_t> ioUs{0}, syncUs{0}, rotationUs{0}, remainingMs{-1}, observedBytesPerSecond{0};
    std::mutex thumbnailMutex;
    std::vector<uint8_t> currentThumbnail;

    // From start through EOS, only the drain thread touches the following state.
    Timeline timeline;
    Format syncRequest, bitrateRequest, outputFormat;
    struct Buffer {
        void* data = nullptr;
        size_t size = 0;
    };
    std::array<Buffer, 2> csd{};
    std::array<uint8_t, 4096> indexBuffer{};
    std::size_t indexBuffered = 0;
    Muxer muxer;
    ssize_t track = -1;
    uint32_t segmentSamples = 0;
    int64_t segmentBytes = 0, hintedBytes = 0, firstUs = 0, lastSegmentUs = 0, checkpointUs = 0, nextEstimateUs = 0;
    int64_t segMaxWriteUs = 0, segMaxSyncUs = 0;
    std::size_t segMaxQueueDepth = 0, segMaxQueueBytes = 0;
    Clock::time_point nextQueueFullWarn{}, nextSlowIoWarn{};

    void enter(Stage value) { activity.enter(value); }

    bool fail(Stage at) {
        fault->record(at, lastError());
        failed.store(true);
        return false;
    }

    bool startCodec(const RecordingConfig& config, Lane& lane) {
        const char* mime = hevc ? kHevc : kAvc;
        auto& codec = lane.codec;
        codec.reset(config.codecName.empty() ? AMediaCodec_createEncoderByType(mime) :
                                              AMediaCodec_createCodecByName(config.codecName.c_str()));
        Format format(AMediaFormat_new());
        if (!codec || !format) {
            setError("Cannot create %s encoder (%s) or media format", mime, config.codecName.c_str());
            return false;
        }
        AMediaFormat_setString(format.get(), AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_WIDTH, config.width);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_HEIGHT, config.height);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_BIT_RATE, config.bitrate);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_BITRATE_MODE, kBitrateModeVbr);
        // This is a rate-control hint, not a cadence. EGL supplies the actual input timestamps.
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_FRAME_RATE, config.rateHint);
        // Request realtime VPU clock DVFS and scheduling priority (ignored by unsupported codecs).
        AMediaFormat_setInt32(format.get(), "priority", 0);
        AMediaFormat_setInt32(format.get(), "operating-rate", config.rateHint);
        // Prevent VBR from dropping to ultra-low QP on sensor noise and spiking IDR size after idle stops.
        AMediaFormat_setInt32(format.get(), "video-qp-min", 16);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_COLOR_FORMAT, kColorFormatSurface);
        AMediaFormat_setFloat(format.get(), AMEDIAFORMAT_KEY_I_FRAME_INTERVAL,
                              writer::GopOrder::intervalSeconds(config.codecName, config.rateHint));
        AMediaFormat_setInt32(format.get(), "max-bframes", 0);
        if (!check(AMediaCodec_configure(codec.get(), format.get(), nullptr, nullptr,
                                         AMEDIACODEC_CONFIGURE_FLAG_ENCODE),
                   "AMediaCodec_configure")) return false;

        ANativeWindow* window = nullptr;
        const auto status = AMediaCodec_createInputSurface(codec.get(), &window);
        lane.surface.reset(window);
        if (!lane.surface || status != AMEDIA_OK) {
            setError("AMediaCodec_createInputSurface failed: %d", status);
            return false;
        }
        if (!check(AMediaCodec_start(codec.get()), "AMediaCodec_start")) return false;
        Format inputFormat(AMediaCodec_getInputFormat(codec.get()));
        const int32_t winFmt = ANativeWindow_getFormat(lane.surface.get());
        const char* inStr = inputFormat ? AMediaFormat_toString(inputFormat.get()) : nullptr;
        logInfo("Encoder started: codec=%s mime=%s surfaceFormat=0x%x inputFormat=%s",
                config.codecName.empty() ? "default" : config.codecName.c_str(),
                mime, winFmt, inStr ? inStr : "(null)");
        return true;
    }

    bool start(const RecordingConfig& config) {
        if (!config.dual && !timeline.periodicOnly()) {
            syncRequest.reset(AMediaFormat_new());
            if (!syncRequest) {
                setError("Cannot allocate sync request");
                return false;
            }
            AMediaFormat_setInt32(syncRequest.get(), "request-sync", 0);
        }
        for (int i = 0; i < laneCount; ++i) {
            if (!startCodec(config, lanes[i])) {
                for (int j = 0; j < i; ++j) AMediaCodec_stop(lanes[j].codec.get());
                return false;
            }
        }
        try {
            worker = std::thread(&Impl::run, this);
        } catch (const std::system_error& error) {
            for (int i = 0; i < laneCount; ++i) AMediaCodec_stop(lanes[i].codec.get());
            setError("Cannot start encoder drain: %s", error.what());
            return false;
        }
        return true;
    }

    bool stop(int64_t timeoutMs) {
        if (worker.joinable()) {
            drainMs.store(timeoutMs > 0 ? timeoutMs : kDefaultDrainMs);
            worker.join();
            for (auto& lane : lanes) {
                lane.queue.clear();
                lane.formats.clear();
                lane.surface.reset();
                lane.codec.reset();
            }
        }
        return !failed.load();
    }

    bool updateFormat(Lane& lane, Format next) {
        int32_t actualWidth = 0, actualHeight = 0;
        if (!next || !AMediaFormat_getInt32(next.get(), AMEDIAFORMAT_KEY_WIDTH, &actualWidth) ||
            !AMediaFormat_getInt32(next.get(), AMEDIAFORMAT_KEY_HEIGHT, &actualHeight) ||
            actualWidth != width || actualHeight != height) {
            setError("Encoder output %dx%d does not match %dx%d", actualWidth, actualHeight, width, height);
            return false;
        }
        // AVC uses separate SPS/PPS entries; HEVC packs VPS/SPS/PPS into csd-0.
        std::array<Buffer, 2> buffers{};
        const char* keys[] = {AMEDIAFORMAT_KEY_CSD_0, AMEDIAFORMAT_KEY_CSD_1};
        for (int i = 0; i < (hevc ? 1 : 2); ++i) {
            auto& buffer = buffers[i];
            if (!AMediaFormat_getBuffer(next.get(), keys[i], &buffer.data, &buffer.size) ||
                !buffer.data || !buffer.size) {
                setError("%s output format missing %s", hevc ? kHevc : kAvc, keys[i]);
                return false;
            }
            if (outputFormat && (buffer.size != csd[i].size ||
                          std::memcmp(buffer.data, csd[i].data, buffer.size) != 0)) {
                if (laneCount == 2) {
                    setError("Parallel encoders have incompatible %s", keys[i]);
                    return false;
                }
                // Changed parameter sets cannot be mixed into the active track.
                timeline.requireSync();
            }
        }
        const char* outStr = AMediaFormat_toString(next.get());
        logInfo("Encoder output format: %dx%d csd0=%zu csd1=%zu format=%s",
                actualWidth, actualHeight, buffers[0].size, buffers[1].size, outStr ? outStr : "(null)");
        outputFormat = std::move(next);
        csd = buffers;
        lane.formatted = true;
        return true;
    }

    bool storageError() { return fail(activity.operation()); }

    bool flushIndex() {
        if (!indexBuffered) return true;
        const std::size_t pendingBytes = std::exchange(indexBuffered, 0);
        if (file.indexFd() < 0 || !writer::index::writeAll(file.indexFd(), indexBuffer.data(), pendingBytes)) {
            setError("Cannot append recovery index: %s", strerror(errno));
            return false;
        }
        return true;
    }

    bool appendIndex(int64_t ptsUs, bool sync, const uint8_t* data, std::size_t size) {
        if (indexBuffered + writer::kRecoverySampleRecordBytes > indexBuffer.size() && !flushIndex())
            return false;
        uint8_t encoded[writer::kRecoverySampleRecordBytes];
        if (!writer::encodeRecoverySample(encoded, ptsUs, sync, data, size)) {
            setError("Cannot encode recovery index: %s", strerror(errno));
            return false;
        }
        std::memcpy(indexBuffer.data() + indexBuffered, encoded, sizeof(encoded));
        indexBuffered += sizeof(encoded);
        return true;
    }

    bool finishSegment(std::optional<int64_t> nextStartUs = std::nullopt) {
        if (!muxer) return true;
        ScopedTrace trace("EVCamMux::finishSegment");
        const auto finishStart = Clock::now();
        enter(Stage::Index);
        if (!flushIndex()) {
            muxer.reset();
            file.retain();
            return storageError();
        }
        enter(Stage::Publish);
        const auto stopStart = Clock::now();
        const auto status = AMediaMuxer_stop(muxer.get());
        muxer.reset();
        const auto stopMs = elapsedUsSince(stopStart) / 1000;
        file.trimPreallocation();
        if (!segmentBytes || !segmentSamples) setError("Cannot publish an empty segment");
        const auto validateStart = Clock::now();
        const bool valid = check(status, "AMediaMuxer_stop") && segmentBytes && segmentSamples &&
                           validateSegment(file.fd(), segmentBytes, segmentSamples);
        const auto validateMs = elapsedUsSince(validateStart) / 1000;
        if (!valid) {
            file.retain();
            return storageError();
        }
        const auto publishStart = Clock::now();
        const auto publication = file.publish();
        if (!publication) {
            setError("Cannot publish MP4 in %s: op=%s errno=%d (%s) renameat2Errno=%d linkatErrno=%d",
                     options.directory.c_str(), publication.operation, publication.error, strerror(publication.error),
                     publication.renameError, publication.linkError);
            return storageError();
        }
        const auto publishMs = elapsedUsSince(publishStart) / 1000;
        const auto totalMs = elapsedUsSince(finishStart) / 1000;
        const int64_t durMs = std::max<int64_t>(0, (lastSegmentUs - firstUs) / 1000);
        const int64_t kbps = durMs > 0 ? (segmentBytes * 8) / durMs : 0;
        const std::string& publishedPath = file.path();
        const auto slash = publishedPath.rfind('/');
        const char* fileName = slash == std::string::npos ? publishedPath.c_str() : publishedPath.c_str() + slash + 1;
        if (totalMs >= 500 || segMaxSyncUs >= 150'000) {
            logWarn("Segment finalized #%d %s: samples=%u size=%" PRId64 "KB dur=%" PRId64 "ms kbps=%" PRId64
                    " stop=%" PRId64 "ms validate=%" PRId64 "ms publish=%" PRId64 "ms total=%" PRId64 "ms"
                    " maxWrite=%" PRId64 "ms maxSync=%" PRId64 "ms maxQueue=%zu/%zuKB"
                    " op=%s renameat2Errno=%d linkatErrno=%d",
                    segment.load() + 1, fileName, segmentSamples, segmentBytes >> 10, durMs, kbps,
                    stopMs, validateMs, publishMs, totalMs, segMaxWriteUs / 1000, segMaxSyncUs / 1000,
                    segMaxQueueDepth, segMaxQueueBytes >> 10, publication.operation,
                    publication.renameError, publication.linkError);
        } else {
            logInfo("Segment finalized #%d %s: samples=%u size=%" PRId64 "KB dur=%" PRId64 "ms kbps=%" PRId64
                    " stop=%" PRId64 "ms validate=%" PRId64 "ms publish=%" PRId64 "ms total=%" PRId64 "ms"
                    " maxWrite=%" PRId64 "ms maxSync=%" PRId64 "ms maxQueue=%zu/%zuKB"
                    " op=%s renameat2Errno=%d linkatErrno=%d",
                    segment.load() + 1, fileName, segmentSamples, segmentBytes >> 10, durMs, kbps,
                    stopMs, validateMs, publishMs, totalMs, segMaxWriteUs / 1000, segMaxSyncUs / 1000,
                    segMaxQueueDepth, segMaxQueueBytes >> 10, publication.operation,
                    publication.renameError, publication.linkError);
        }
        std::vector<uint8_t> thumbnail;
        {
            std::scoped_lock lock(thumbnailMutex);
            thumbnail = std::move(currentThumbnail);
        }
        // Publish the completed file even when the next volume is unavailable.
        const bool ready = !nextStartUs || applyOptions(*nextStartUs);
        if (finalized) finalized(file.path(), thumbnail);
        return ready;
    }

    bool applyOptions(int64_t elapsedUs) {
        enter(Stage::Prepare);
        {
            std::scoped_lock guard(optionsMutex);
            if (pending) {
                if (pending->segmentDurationMs != options.segmentDurationMs &&
                    pending->segmentDurationMs > 0)
                    timeline.setDurationAtStart(pending->segmentDurationMs);
                options = std::move(*pending);
                pending.reset();
            }
        }
        if (options.segmentDurationMs <= 0 || options.reservedBytes < 0) {
            setError("Invalid next segment settings");
            return false;
        }
        // Load may clear mid-segment. Reserve for a return to the starting target.
        if (!preflight(options, std::max(initialBitrate, bitrate.applied()),
                       writer::observedRate(segmentBytes, elapsedUs - firstUs)))
            return storageError();
        return true;
    }

    bool beginSegment(int64_t wallMs, int64_t elapsedUs) {
        const bool rotating = muxer != nullptr;
        if (rotating) {
            // Reclaim ready hardware codec buffers before flushing the closing file.
            for (int i = 0; i < laneCount; ++i) {
                if (!lanes[i].codecEos && !pollLane(i, 0)) return false;
            }
        }
        const bool ready = rotating ? finishSegment(elapsedUs) : applyOptions(elapsedUs);
        if (!ready) return false;
        const int64_t expectedBytes = std::clamp<int64_t>(
            (static_cast<int64_t>(bitrate.applied()) * options.segmentDurationMs) / 8000,
            1LL << 20, 512LL << 20);
        if (!file.create(options.directory, wallMs, expectedBytes)) {
            setError("Cannot stage MP4 in %s: %s", options.directory.c_str(), strerror(errno));
            return storageError();
        }
        indexBuffered = 0;
        if (!writer::writeRecoveryHeader(file.indexFd(), hevc, width, height,
                                         csd[0].data, csd[0].size, csd[1].data, csd[1].size)) {
            setError("Cannot initialize recovery index: %s", strerror(errno));
            return storageError();
        }
        Muxer next(AMediaMuxer_new(file.fd(), AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4));
        if (!next) {
            setError("AMediaMuxer_new failed");
            return storageError();
        }
        enter(Stage::Codec);
        track = AMediaMuxer_addTrack(next.get(), outputFormat.get());
        if (track < 0) {
            setError("AMediaMuxer_addTrack failed: %zd", track);
            return false;
        }
        enter(Stage::Write);
        if (!check(AMediaMuxer_start(next.get()), "AMediaMuxer_start")) return storageError();
        muxer = std::move(next);
        if (rotating) wantThumbnail.store(true, std::memory_order_release);
        segmentSamples = 0;
        segmentBytes = hintedBytes = checkpointUs = nextEstimateUs = 0;
        firstUs = lastSegmentUs = elapsedUs;
        segMaxWriteUs = segMaxSyncUs = 0;
        segMaxQueueDepth = segMaxQueueBytes = 0;
        return true;
    }

    // Drain any ready output buffers into the bounded ring so MediaCodec's small
    // hardware pool (often 4-8 buffers on embedded OMX codecs) never stalls EGL.
    bool pollLane(int slot, int64_t waitUs) {
        auto& lane = lanes[slot];
        while (!lane.codecEos && lane.queue.writable()) {
            AMediaCodecBufferInfo info{};
            const auto index = AMediaCodec_dequeueOutputBuffer(lane.codec.get(), &info, waitUs);
            waitUs = 0;
            if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER ||
                index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) return true;
            if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                Format next(AMediaCodec_getOutputFormat(lane.codec.get()));
                if (!next) {
                    setError("AMediaCodec_getOutputFormat returned null");
                    return false;
                }
                lane.formats.push_back(std::move(next));
                if (!lane.queue.pushFormat(lane.formats.size() - 1)) {
                    setError("Encoder format queue overflow");
                    return false;
                }
                continue;
            }
            if (index < 0) {
                setError("AMediaCodec_dequeueOutputBuffer failed: %zd", index);
                return false;
            }
            const bool sample = info.size != 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
            bool copied = true;
            if (sample) {
                if (info.presentationTimeUs < 0 || info.offset < 0 || info.size < 0 ||
                    static_cast<size_t>(info.size) > writer::index::kMaxSample ||
                    (info.flags & AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME)) {
                    setError("Invalid or incomplete video output sample");
                    copied = false;
                } else {
                    size_t capacity = 0;
                    const auto* data = AMediaCodec_getOutputBuffer(lane.codec.get(), index, &capacity);
                    if (!data || static_cast<size_t>(info.offset) + info.size > capacity) {
                        setError("Invalid video output buffer");
                        copied = false;
                    } else {
                        try {
                            copied = lane.queue.pushSample(data, static_cast<size_t>(info.size),
                                                           info.presentationTimeUs, info.flags);
                        } catch (const std::bad_alloc&) {
                            setError("Cannot retain %d bytes of encoded video", info.size);
                            copied = false;
                        }
                    }
                }
            }
            const auto status = AMediaCodec_releaseOutputBuffer(lane.codec.get(), index, false);
            if (!copied || !check(status, "AMediaCodec_releaseOutputBuffer")) return false;
            if (sample) {
                ++dequeued;
                segMaxQueueDepth = std::max(segMaxQueueDepth, lane.queue.size());
                segMaxQueueBytes = std::max(segMaxQueueBytes, lane.queue.bufferedBytes());
            }
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                lane.codecEos = true;
                if (!lane.queue.pushEos(info.presentationTimeUs, info.flags)) {
                    setError("Encoder EOS queue overflow");
                    return false;
                }
            }
        }
        if (!lane.codecEos && !lane.queue.writable()) {
            const auto now = Clock::now();
            if (now >= nextQueueFullWarn) {
                logWarn("Mux sample queue full: lane=%d depth=%zu bytes=%zuKB",
                        slot, lane.queue.size(), lane.queue.bufferedBytes() >> 10);
                nextQueueFullWarn = now + std::chrono::seconds(5);
            }
        }
        return true;
    }

    bool consume(Lane& lane, AMediaCodecBufferInfo info, std::span<const uint8_t> payload) {
        if (!lane.formatted) {
            setError("Video sample arrived before encoder output format");
            return false;
        }
        if (laneCount == 2 && !order.matches(info.presentationTimeUs, info.flags & kSyncSample, payload, hevc)) {
            setError("Parallel encoder output missing IDR or out of order at %lld us",
                     static_cast<long long>(info.presentationTimeUs));
            return false;
        }
        if (laneCount == 2) order.complete();
        return writeSample(lane, info, payload);
    }

    bool writeSample(Lane& lane, AMediaCodecBufferInfo info, std::span<const uint8_t> payload) {
        // Verify actual IDR NAL units even on single encoders: some OMX drivers
        // emit TRAIL_R or open-GOP slices tagged with BUFFER_FLAG_KEY_FRAME.
        const bool idr = (info.flags & kSyncSample) && writer::startsWithIdr(payload, hevc);
        const auto sample = timeline.next(info.presentationTimeUs, idr);
        if (sample.action != Timeline::Action::Append)
            activity.waitForIdr(sample.action == Timeline::Action::Skip);
        ScopedTrace trace("EVCamMux::writeSample");
        if (syncRequest && sample.requestSync && drainMs.load() < 0) {
            const auto status = AMediaCodec_setParameters(lane.codec.get(), syncRequest.get());
            if (status != AMEDIA_OK) {
                logWarn("Video sync request rejected (%d); using periodic keyframes", status);
                syncRequest.reset();
            }
        }
        if (sample.action == Timeline::Action::Skip) return true;

        const auto started = Clock::now();
        if (sample.action == Timeline::Action::Start) {
            // Never pair a new segment index with the previous near-zero forecast.
            remainingMs.store(-1, std::memory_order_relaxed);
            const bool rotating = muxer != nullptr;
            if (!beginSegment(sample.wallMs, info.presentationTimeUs)) return false;
            if (rotating) rotationUs.store(elapsedUsSince(started), std::memory_order_relaxed);
        }
        enter(Stage::Write);

        // Keep the session PTS for segment stats and load feedback across segment boundaries.
        const int64_t rawPtsUs = info.presentationTimeUs;
        info.offset = 0;
        info.presentationTimeUs = sample.presentationUs;
        info.flags = idr ? kSyncSample : 0;
        const auto writeStart = Clock::now();
        if (!check(AMediaMuxer_writeSampleData(muxer.get(), track, payload.data(), &info),
                   "AMediaMuxer_writeSampleData")) return storageError();
        const auto writeUs = elapsedUsSince(writeStart);
        segMaxWriteUs = std::max(segMaxWriteUs, writeUs);
        if (writeUs >= 50'000) {
            const auto now = Clock::now();
            if (now >= nextSlowIoWarn) {
                logWarn("Mux writeSampleData slow: %" PRId64 " ms size=%d", writeUs / 1000, info.size);
                nextSlowIoWarn = now + std::chrono::seconds(5);
            }
        }
        lastSegmentUs = rawPtsUs;
        segmentBytes += info.size;
        ++segmentSamples;
        bytes += info.size;
        if (sample.action == Timeline::Action::Start && written.load() > 0) ++segment;
        ++written;
        if (segmentBytes - hintedBytes >= kWritebackStepBytes) {
            file.hintWriteback(kWritebackStepBytes);
            hintedBytes = segmentBytes;
        }
        enter(Stage::Index);
        if (!appendIndex(info.presentationTimeUs, idr, payload.data(), payload.size()))
            return storageError();
        // Catch deferred write errors and detached volumes during long segments.
        if (sample.presentationUs - checkpointUs >= kCheckpointUs) {
            if (!flushIndex()) return storageError();
            enter(Stage::Sync);
            ScopedTrace syncTrace("EVCamMux::checkpoint");
            const auto checkpoint = Clock::now();
            if (!file.checkpoint()) {
                setError("Cannot flush active recording: %s", strerror(errno));
                return storageError();
            }
            const auto syncElapsedUs = elapsedUsSince(checkpoint);
            syncUs.store(syncElapsedUs, std::memory_order_relaxed);
            segMaxSyncUs = std::max(segMaxSyncUs, syncElapsedUs);
            if (syncElapsedUs >= 150'000) {
                logWarn("Mux checkpoint slow: %" PRId64 " ms", syncElapsedUs / 1000);
            }
            checkpointUs = sample.presentationUs;
        }
        lastWrittenPtsUs = rawPtsUs;
        ioUs.fetch_add(elapsedUsSince(started), std::memory_order_relaxed);
        if (laneCount == 1 && sample.syncOverdue) {
            // Close and publish the intact current segment before upgrading to
            // alternating dual encoders for devices that never emit runtime IDRs.
            if (!finishSegment()) return false;
            setError("Single encoder did not emit an IDR keyframe for segment rotation");
            return fail(Stage::Keyframe);
        }
        enter(drainMs.load() < 0 ? Stage::Codec : Stage::Drain);
        if (sample.presentationUs >= nextEstimateUs) {
            observedBytesPerSecond.store(writer::observedRate(segmentBytes, sample.presentationUs),
                                         std::memory_order_relaxed);
            remainingMs.store(timeline.remainingMs(sample.wallMs), std::memory_order_relaxed);
            nextEstimateUs = sample.presentationUs + 250'000;
        }
        return true;
    }

    // Both lanes share one live target, independent of the file rotation clock.
    bool applyBitrate() {
        using Result = writer::BitrateControl::Result;
        const auto change = bitrate.poll(laneCount, [this](int target) {
            if (!bitrateRequest) bitrateRequest.reset(AMediaFormat_new());
            if (!bitrateRequest) return false;
            AMediaFormat_setInt32(bitrateRequest.get(), "video-bitrate", target);
            return true;
        }, [this](int lane) {
            return AMediaCodec_setParameters(lanes[lane].codec.get(), bitrateRequest.get()) == AMEDIA_OK;
        }, Clock::now);
        switch (change.result) {
            case Result::Idle:
                return true;
            case Result::Applied:
                logInfo("Video bitrate adjusted to %d bps", change.target);
                return true;
            case Result::Retry:
                logWarn("Cannot change video bitrate to %d; retrying", change.target);
                return true;
            case Result::Exhausted:
                logWarn("Cannot change video bitrate to %d after retries; keeping %d",
                        change.target, bitrate.applied());
                return true;
            case Result::Partial:
                setError("Parallel encoders could not agree on bitrate %d", change.target);
                break;
        }
        return fail(Stage::Codec);
    }

    bool drain() {
        using namespace std::chrono;
        bool sentEos = false;
        int remaining = laneCount;
        steady_clock::time_point deadline;
        for (;;) {
            if (interrupted) {
                setError("Encoder drain interrupted");
                return false;
            }
            const int64_t timeout = drainMs.load();
            if (timeout < 0) {
                if (!applyBitrate()) return false;
            } else if (!sentEos) {
                enter(Stage::Drain);
                deadline = steady_clock::now() + milliseconds(timeout);
                // The producer has joined. A short recording may never
                // have fed the second codec, which then has no CSD or EOS to wait for.
                if (laneCount == 2 && !order.usedSecondLane()) {
                    remaining = 1;
                    lanes[1].codecEos = lanes[1].eos = true;
                }
                for (int i = 0; i < remaining; ++i) {
                    if (!check(AMediaCodec_signalEndOfInputStream(lanes[i].codec.get()),
                               "AMediaCodec_signalEndOfInputStream")) return false;
                }
                sentEos = true;
            }

            // While samples remain, the capture ledger determines which codec
            // may advance the track. Drain both trailing EOS markers after it.
            int slot = order.outputLane();
            if (sentEos && order.empty()) slot = lanes[0].eos ? 1 : 0;
            auto& lane = lanes[slot];
            if (lane.eos) {
                setError("Parallel encoder ended before its submitted frames");
                return false;
            }

            if (lane.queue.empty()) {
                if (indexBuffered) {
                    enter(Stage::Index);
                    if (!flushIndex()) return storageError();
                }
                enter(sentEos ? Stage::Drain : Stage::Codec);
                if (laneCount == 2) {
                    const int peer = 1 - slot;
                    if (!lanes[peer].codecEos && !pollLane(peer, 0)) return false;
                }
                if (lane.codecEos) {
                    setError("Parallel encoder ended before its submitted frames");
                    return false;
                }
                int64_t waitUs = kPollUs;
                if (sentEos) {
                    waitUs = std::min<int64_t>(waitUs, duration_cast<microseconds>(
                            deadline - steady_clock::now()).count());
                    if (waitUs <= 0) {
                        setError("Timed out draining video encoder EOS");
                        return false;
                    }
                }
                if (!pollLane(slot, waitUs)) return false;
                if (laneCount == 2) {
                    const int peer = 1 - slot;
                    if (!lanes[peer].codecEos && !pollLane(peer, 0)) return false;
                }
                if (lane.queue.empty()) continue;
            } else {
                for (int i = 0; i < laneCount; ++i) {
                    if (!lanes[i].codecEos && !pollLane(i, 0)) return false;
                }
            }

            const auto& entry = lane.queue.front();
            if (entry.kind == writer::SampleQueue::Kind::Format) {
                const auto formatIndex = entry.formatIndex;
                Format next = std::move(lane.formats[formatIndex]);
                lane.queue.pop();
                if (!updateFormat(lane, std::move(next))) return false;
                continue;
            }
            if (entry.kind == writer::SampleQueue::Kind::Sample) {
                AMediaCodecBufferInfo info{};
                info.size = static_cast<int32_t>(entry.payload.size());
                info.presentationTimeUs = entry.ptsUs;
                info.flags = entry.flags;
                const bool ok = consume(lane, info, entry.payload);
                lane.queue.pop();
                if (!ok) return false;
                continue;
            }
            lane.queue.pop();
            if (!sentEos) {
                setError("Unexpected video encoder EOS");
                return false;
            }
            lane.eos = true;
            if (--remaining == 0) {
                if (order.empty()) {
                    enter(Stage::Index);
                    return flushIndex() || storageError();
                }
                setError("Missing video samples at parallel encoder EOS");
                return false;
            }
        }
    }

    void run() {
        pthread_setname_np(pthread_self(), "EVCamMux");
        setpriority(PRIO_PROCESS, 0, -2);
        if (!drain()) fail(activity.operation());
        if (indexBuffered && file.indexFd() >= 0) {
            writer::index::writeAll(file.indexFd(), indexBuffer.data(), std::exchange(indexBuffered, 0));
        } else {
            indexBuffered = 0;
        }
        // Stop the producer even on a fatal drain error so EGL cannot block on
        // a full queue. A valid prefix can still be finalized after a codec error.
        enter(Stage::Drain);
        for (int i = 0; i < laneCount; ++i) {
            if (!check(AMediaCodec_stop(lanes[i].codec.get()), "AMediaCodec_stop")) fail(Stage::Drain);
        }
        finishSegment();
        file.discard();
        if (!failed.load() && !written.load()) {
            setError("Recording ended without a video sync sample");
            fail(Stage::Keyframe);
        }
        enter(Stage::None);
    }
};

std::unique_ptr<SegmentWriter> SegmentWriter::start(const RecordingConfig& config, Finalized finalized,
                                                     const std::shared_ptr<RecordingFault>& fault) {
    if (config.width <= 0 || config.height <= 0 || config.bitrate <= 0 || config.rateHint <= 0 ||
        config.segmentDurationMs <= 0 || config.startWallMs < 0 || config.reservedBytes < 0) {
        setError("Invalid recording configuration");
        fault->record(Stage::Codec, lastError());
        return nullptr;
    }
    auto impl = std::make_unique<Impl>(config, std::move(finalized), fault);
    // The storage task has prepared the initial directory. Revalidate on the
    // mux thread at the first sync sample, not on the camera command lane.
    if (!impl->start(config)) {
        fault->record(Stage::Codec, lastError());
        return nullptr;
    }
    return std::unique_ptr<SegmentWriter>(new SegmentWriter(std::move(impl)));
}

SegmentWriter::SegmentWriter(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}
SegmentWriter::~SegmentWriter() = default;

ANativeWindow* SegmentWriter::window(int lane) const { return impl_->lanes[lane].surface.get(); }
int SegmentWriter::submitInput(int64_t ptsNs) {
    return impl_->laneCount == 2 ? impl_->order.submit(ptsNs / 1000) : 0;
}
bool SegmentWriter::takeThumbnailRequest() {
    return impl_->wantThumbnail.exchange(false, std::memory_order_acq_rel);
}
void SegmentWriter::setThumbnail(std::vector<uint8_t> rgba) {
    if (rgba.size() != kThumbnailBytes) return;
    std::scoped_lock lock(impl_->thumbnailMutex);
    impl_->currentThumbnail = std::move(rgba);
}
int64_t SegmentWriter::dequeuedSamples() const { return impl_->dequeued.load(); }
bool SegmentWriter::canSubmit() const { return impl_->laneCount == 1 || impl_->order.canSubmit(); }
bool SegmentWriter::failed() const { return impl_->failed.load(); }
RecordingFault& SegmentWriter::fault() const { return *impl_->fault; }

WriterProgress SegmentWriter::progress() const {
    const auto& s = *impl_;
    const auto written = s.written.load();
    return {s.activity.reported(), s.dequeued.load(), written, s.bytes.load(), s.segment.load(), s.bitrate.applied(),
            s.ioUs.load(), s.syncUs.load(), s.rotationUs.load(), s.remainingMs.load(),
            s.observedBytesPerSecond.load(), s.lastWrittenPtsUs.load()};
}
void SegmentWriter::interrupt() { impl_->interrupted = true; }

void SegmentWriter::requestBitrate(int bitrate) { impl_->bitrate.request(bitrate); }

void SegmentWriter::configureNext(SegmentOptions options) {
    std::scoped_lock guard(impl_->optionsMutex);
    impl_->pending = std::move(options);
}

bool SegmentWriter::usingDirectory(const std::string& directory) const {
    std::scoped_lock guard(impl_->optionsMutex);
    return impl_->options.directory == directory;
}

bool SegmentWriter::stop(int64_t timeoutMs) { return impl_->stop(timeoutMs); }

}  // namespace evcam
