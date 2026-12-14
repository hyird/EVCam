#include "segment_writer.h"

#include "log.h"
#include "playback/storage.h"
#include "recovery_index.h"
#include "segment_budget.h"
#include "segment_file.h"
#include "segment_timeline.h"
#include "gop_order.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>
#include <pthread.h>
#include <sys/statvfs.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <new>
#include <optional>
#include <system_error>
#include <thread>
#include <utility>
#include <vector>

namespace evcam {
namespace {

constexpr char kAvc[] = "video/avc";
constexpr char kHevc[] = "video/hevc";
constexpr int64_t kCheckpointUs = 5000000;
constexpr int kColorFormatSurface = 0x7f000789;
constexpr int kBitrateModeVbr = 1;
// MediaCodec.BUFFER_FLAG_KEY_FRAME, named in the NDK only from API 34.
constexpr uint32_t kSyncSample = AMEDIAEXTRACTOR_SAMPLE_FLAG_SYNC;
constexpr int64_t kDefaultDrainMs = 2000;
constexpr int64_t kPollUs = 20000;

template <auto Release>
struct Releaser {
    template <class T>
    void operator()(T* value) const { Release(value); }
};

using Format = std::unique_ptr<AMediaFormat, Releaser<AMediaFormat_delete>>;
using Muxer = std::unique_ptr<AMediaMuxer, Releaser<AMediaMuxer_delete>>;
using Extractor = std::unique_ptr<AMediaExtractor, Releaser<AMediaExtractor_delete>>;
using Codec = std::unique_ptr<AMediaCodec, Releaser<AMediaCodec_delete>>;
using Window = std::unique_ptr<ANativeWindow, Releaser<ANativeWindow_release>>;
using Timeline = writer::SegmentTimeline;

bool check(media_status_t status, const char* operation) {
    if (status == AMEDIA_OK) return true;
    setError("%s failed: %d", operation, status);
    return false;
}

bool preflight(const SegmentOptions& options, int bitrate, const std::string& latest = {},
               int64_t previousBytes = 0, int64_t elapsedUs = 0) {
    const char* directory = options.directory.c_str();
    struct stat attributes{};
    struct statvfs space{};
    if (stat(directory, &attributes) != 0 || access(directory, W_OK | X_OK) != 0 ||
        statvfs(directory, &space) != 0) {
        setError("Cannot access recording directory %s: %s", directory, strerror(errno));
        return false;
    }
    if (!S_ISDIR(attributes.st_mode)) {
        setError("Recording path is not a directory: %s", directory);
        return false;
    }
    const int64_t target = writer::spaceTarget(bitrate, options.segmentDurationMs,
                                               options.reservedBytes, previousBytes, elapsedUs);
    const uint64_t blockSize = space.f_frsize ? space.f_frsize : space.f_bsize;
    if (!blockSize) {
        setError("Invalid filesystem block size in %s", directory);
        return false;
    }
    const uint64_t blocks = 1 + (target - 1) / blockSize;
    if (space.f_bavail >= blocks) return true;
    if (options.reservedBytes > 0 && space.f_blocks >= blocks &&
        cleanupStorage(options.directory, target, latest).available >= target) return true;
    setError("Insufficient space in %s: need %lld bytes for reserve and next segment",
             directory, static_cast<long long>(target));
    return false;
}

bool validateSegment(int fd, int64_t mediaBytes) {
    // Some muxers report success before a deferred I/O error is visible. Check
    // the completed container and first video sample, without decoding frames.
    struct stat file{};
    if (TEMP_FAILURE_RETRY(fsync(fd)) != 0 || fstat(fd, &file) != 0) {
        setError("Cannot flush MP4: %s", strerror(errno));
        return false;
    }
    Extractor extractor(AMediaExtractor_new());
    if (file.st_size < mediaBytes || !extractor ||
        AMediaExtractor_setDataSourceFd(extractor.get(), fd, 0, file.st_size) != AMEDIA_OK ||
        AMediaExtractor_getTrackCount(extractor.get()) != 1 ||
        AMediaExtractor_selectTrack(extractor.get(), 0) != AMEDIA_OK ||
        AMediaExtractor_getSampleSize(extractor.get()) <= 0 ||
        !(AMediaExtractor_getSampleFlags(extractor.get()) & kSyncSample)) {
        setError("Invalid MP4: incomplete media or missing video sync sample");
        return false;
    }
    return true;
}

}  // namespace

struct SegmentWriter::Impl {
    Impl(const RecordingConfig& config, Finalized finalized)
        : options{config.directory, config.segmentDurationMs, config.reservedBytes},
          finalized(std::move(finalized)), hevc(config.hevc), width(config.width), height(config.height),
          laneCount(config.dual ? 2 : 1), bitrate(config.bitrate),
          timeline(config.startWallMs, config.segmentDurationMs, config.rateHint) {}

    ~Impl() { stop(kDefaultDrainMs); }

    std::mutex optionsMutex;
    SegmentOptions options;
    std::optional<SegmentOptions> pending;
    const Finalized finalized;
    const bool hevc;
    const int width, height, laneCount;
    struct Lane {
        Codec codec;
        Window surface;
        bool formatted = false, eos = false;
    };
    std::array<Lane, 2> lanes;
    writer::GopOrder order;
    std::thread worker;
    writer::SegmentFile file;
    std::atomic<int64_t> drainMs{-1};
    std::atomic<int64_t> dequeued{0}, written{0}, bytes{0};
    std::atomic<int> segment{0}, bitrate, requestedBitrate{0};
    std::atomic<bool> failed{false}, storageFailed{false}, interrupted{false};

    // From start through EOS, only the drain thread touches the following state.
    Timeline timeline;
    Format syncRequest, bitrateRequest, outputFormat;
    std::vector<uint8_t> sampleData;
    struct Buffer {
        void* data = nullptr;
        size_t size = 0;
    };
    std::array<Buffer, 2> csd{};
    Muxer muxer;
    ssize_t track = -1;
    int64_t segmentBytes = 0, firstUs = 0, checkpointUs = 0;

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
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_COLOR_FORMAT, kColorFormatSurface);
        if (config.dual) {
            // A runtime sync request can return a non-IDR intra frame. Let
            // each encoder generate its own periodic IDRs starting at frame 1.
            AMediaFormat_setFloat(format.get(), AMEDIAFORMAT_KEY_I_FRAME_INTERVAL,
                                  writer::GopOrder::intervalSeconds(config.codecName, config.rateHint));
            AMediaFormat_setInt32(format.get(), "max-bframes", 0);
        } else {
            AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
        }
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
        return check(AMediaCodec_start(codec.get()), "AMediaCodec_start");
    }

    bool start(const RecordingConfig& config) {
        if (!config.dual) {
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
                lane.surface.reset();
                lane.codec.reset();
            }
        }
        return !failed.load();
    }

    bool updateFormat(Lane& lane) {
        Format next(AMediaCodec_getOutputFormat(lane.codec.get()));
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
        outputFormat = std::move(next);
        csd = buffers;
        lane.formatted = true;
        return true;
    }

    bool storageError() {
        storageFailed = true;
        return false;
    }

    bool finishSegment(std::optional<int64_t> nextStartUs = std::nullopt) {
        if (!muxer) return true;
        const auto status = AMediaMuxer_stop(muxer.get());
        muxer.reset();
        if (!check(status, "AMediaMuxer_stop") || !segmentBytes ||
            !validateSegment(file.fd(), segmentBytes)) {
            file.retain();
            return storageError();
        }
        if (!file.publish()) {
            setError("Cannot publish MP4 in %s: %s", options.directory.c_str(), strerror(errno));
            return storageError();
        }
        // One notification delivers both the published path and any removals
        // by preflight, even if there is insufficient space for the next file.
        const bool ready = !nextStartUs || applyOptions(*nextStartUs);
        if (finalized) finalized(file.path());
        return ready;
    }

    bool applyOptions(int64_t elapsedUs) {
        bool switched = false;
        {
            std::scoped_lock guard(optionsMutex);
            if (pending) {
                switched = pending->directory != options.directory;
                if (pending->segmentDurationMs != options.segmentDurationMs &&
                    pending->segmentDurationMs > 0)
                    timeline.setDurationAtStart(pending->segmentDurationMs);
                options = std::move(*pending);
                pending.reset();
            } else if (!segmentBytes) {
                return true;  // The initial configuration already passed preflight.
            }
        }
        if (options.segmentDurationMs <= 0 || options.reservedBytes < 0) {
            setError("Invalid next segment settings");
            return false;
        }
        const std::string empty;
        if (!preflight(options, bitrate.load(), switched ? empty : file.path(), segmentBytes, elapsedUs - firstUs))
            return storageError();
        return true;
    }

    bool beginSegment(int64_t wallMs, int64_t elapsedUs) {
        const bool ready = muxer ? finishSegment(elapsedUs) : applyOptions(elapsedUs);
        if (!ready) return false;
        if (!file.create(options.directory, wallMs)) {
            setError("Cannot stage MP4 in %s: %s", options.directory.c_str(), strerror(errno));
            return storageError();
        }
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
        track = AMediaMuxer_addTrack(next.get(), outputFormat.get());
        if (track < 0) {
            setError("AMediaMuxer_addTrack failed: %zd", track);
            return false;
        }
        if (!check(AMediaMuxer_start(next.get()), "AMediaMuxer_start")) return storageError();
        muxer = std::move(next);
        segmentBytes = checkpointUs = 0;
        firstUs = elapsedUs;
        return true;
    }

    // Keep just one compressed access unit. MediaCodec can reuse its buffer
    // while the mux thread rotates, writes the index or flushes a slow volume.
    bool copySample(Lane& lane, size_t index, const AMediaCodecBufferInfo& info) {
        if (info.presentationTimeUs < 0 || info.offset < 0 || info.size < 0 ||
            static_cast<size_t>(info.size) > writer::index::kMaxSample ||
            (info.flags & AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME)) {
            setError("Invalid or incomplete video output sample");
            return false;
        }
        size_t capacity = 0;
        const auto* data = AMediaCodec_getOutputBuffer(lane.codec.get(), index, &capacity);
        if (!data || static_cast<size_t>(info.offset) + info.size > capacity) {
            setError("Invalid video output buffer");
            return false;
        }
        // MediaCodecBuffer::data() is already advanced by offset in the NDK.
        try {
            sampleData.assign(data, data + info.size);
        } catch (const std::bad_alloc&) {
            setError("Cannot retain %d bytes of encoded video", info.size);
            return false;
        }
        return true;
    }

    bool consume(Lane& lane, AMediaCodecBufferInfo info) {
        if (!lane.formatted && !updateFormat(lane)) return false;
        if (laneCount == 2 && !order.matches(info.presentationTimeUs, info.flags & kSyncSample, sampleData, hevc)) {
            setError("Parallel encoder output missing IDR or out of order at %lld us",
                     static_cast<long long>(info.presentationTimeUs));
            return false;
        }
        // Credit each dequeued sample once, even if the timeline skips it.
        ++dequeued;
        if (!writeSample(lane, info)) return false;
        if (laneCount == 2) order.complete();
        return true;
    }

    bool writeSample(Lane& lane, AMediaCodecBufferInfo info) {
        const auto sample = timeline.next(info.presentationTimeUs, info.flags & kSyncSample);
        if (syncRequest && sample.requestSync && drainMs.load() < 0) {
            const auto status = AMediaCodec_setParameters(lane.codec.get(), syncRequest.get());
            if (status != AMEDIA_OK) {
                logInfo("Video sync request rejected (%d); using periodic keyframes", status);
                syncRequest.reset();
            }
        }
        if (sample.action == Timeline::Action::Skip) return true;

        if (sample.action == Timeline::Action::Start &&
            !beginSegment(sample.wallMs, info.presentationTimeUs)) return false;

        info.offset = 0;
        info.presentationTimeUs = sample.presentationUs;
        info.flags &= kSyncSample;
        if (!check(AMediaMuxer_writeSampleData(muxer.get(), track, sampleData.data(), &info),
                   "AMediaMuxer_writeSampleData")) return storageError();
        segmentBytes += info.size;
        bytes += info.size;
        if (sample.action == Timeline::Action::Start && written.load() > 0) ++segment;
        ++written;
        if (!writer::writeRecoverySample(file.indexFd(), info.presentationTimeUs, info.flags != 0,
                                         sampleData.data(), info.size)) {
            setError("Cannot append recovery index: %s", strerror(errno));
            return storageError();
        }
        // Catch deferred write errors and detached volumes during long segments.
        if (sample.presentationUs - checkpointUs >= kCheckpointUs) {
            if (!file.checkpoint()) {
                setError("Cannot flush active recording: %s", strerror(errno));
                return storageError();
            }
            checkpointUs = sample.presentationUs;
        }
        return true;
    }

    // Rate control follows measured throughput, independently of the file rotation clock.
    bool applyBitrate() {
        const int target = requestedBitrate.exchange(0);
        if (target <= 0 || target == bitrate.load()) return true;
        if (!bitrateRequest) bitrateRequest.reset(AMediaFormat_new());
        if (!bitrateRequest) return true;
        AMediaFormat_setInt32(bitrateRequest.get(), "video-bitrate", target);
        for (int i = 0; i < laneCount; ++i) {
            if (AMediaCodec_setParameters(lanes[i].codec.get(), bitrateRequest.get()) != AMEDIA_OK) {
                if (i > 0) {
                    setError("Parallel encoders could not agree on bitrate %d", target);
                    return false;
                }
                logInfo("Cannot change video bitrate to %d; keeping %d", target, bitrate.load());
                return true;
            }
        }
        bitrate = target;
        return true;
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
            int64_t waitUs = kPollUs;
            const int64_t timeout = drainMs.load();
            if (timeout < 0) {
                if (requestedBitrate.load(std::memory_order_relaxed) && !applyBitrate()) return false;
            } else {
                if (!sentEos) {
                    deadline = steady_clock::now() + milliseconds(timeout);
                    // The producer has joined. A short recording may never
                    // have fed the second codec, which then has no CSD or EOS to wait for.
                    if (laneCount == 2 && !order.usedSecondLane()) remaining = 1;
                    for (int i = 0; i < remaining; ++i) {
                        if (!check(AMediaCodec_signalEndOfInputStream(lanes[i].codec.get()),
                                   "AMediaCodec_signalEndOfInputStream")) return false;
                    }
                    sentEos = true;
                }
                waitUs = std::min<int64_t>(waitUs, duration_cast<microseconds>(
                        deadline - steady_clock::now()).count());
                if (waitUs <= 0) {
                    setError("Timed out draining video encoder EOS");
                    return false;
                }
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
            auto& codec = lane.codec;
            AMediaCodecBufferInfo info{};
            const auto index = AMediaCodec_dequeueOutputBuffer(codec.get(), &info, waitUs);
            if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER ||
                index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                if (!updateFormat(lane)) return false;
                continue;
            }
            if (index < 0) {
                setError("AMediaCodec_dequeueOutputBuffer failed: %zd", index);
                return false;
            }
            const bool sample = info.size != 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
            const bool copied = !sample || copySample(lane, index, info);
            const auto status = AMediaCodec_releaseOutputBuffer(codec.get(), index, false);
            if (!copied || !check(status, "AMediaCodec_releaseOutputBuffer")) return false;
            if (sample && !consume(lane, info)) return false;
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                if (!sentEos) {
                    setError("Unexpected video encoder EOS");
                    return false;
                }
                lane.eos = true;
                if (--remaining == 0) {
                    if (order.empty()) return true;
                    setError("Missing video samples at parallel encoder EOS");
                    return false;
                }
            }
        }
    }

    void run() {
        pthread_setname_np(pthread_self(), "EVCamMux");
        if (!drain()) failed.store(true);
        // Stop the producer even on a fatal drain error so EGL cannot block on
        // a full queue. A valid prefix can still be finalized after a codec error.
        for (int i = 0; i < laneCount; ++i) {
            if (!check(AMediaCodec_stop(lanes[i].codec.get()), "AMediaCodec_stop")) failed.store(true);
        }
        if (!finishSegment()) failed.store(true);
        file.discard();
        if (!failed.load() && !written.load()) {
            setError("Recording ended without a video sync sample");
            failed.store(true);
        }
    }
};

std::unique_ptr<SegmentWriter> SegmentWriter::start(const RecordingConfig& config, Finalized finalized,
                                                     bool& storageFailed) {
    storageFailed = false;
    if (config.width <= 0 || config.height <= 0 || config.bitrate <= 0 || config.rateHint <= 0 ||
        config.segmentDurationMs <= 0 || config.startWallMs < 0 || config.reservedBytes < 0) {
        setError("Invalid recording configuration");
        return nullptr;
    }
    auto impl = std::make_unique<Impl>(config, std::move(finalized));
    if (!preflight(impl->options, config.bitrate)) {
        storageFailed = true;
        return nullptr;
    }
    if (!impl->start(config)) return nullptr;
    return std::unique_ptr<SegmentWriter>(new SegmentWriter(std::move(impl)));
}

SegmentWriter::SegmentWriter(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}
SegmentWriter::~SegmentWriter() = default;

ANativeWindow* SegmentWriter::window(int lane) const { return impl_->lanes[lane].surface.get(); }
int SegmentWriter::submitInput(int64_t ptsNs) {
    return impl_->laneCount == 2 ? impl_->order.submit(ptsNs / 1000) : 0;
}
int64_t SegmentWriter::dequeuedSamples() const { return impl_->dequeued.load(); }
int64_t SegmentWriter::writtenSamples() const { return impl_->written.load(); }
int SegmentWriter::segmentIndex() const { return impl_->segment.load(); }
bool SegmentWriter::failed() const { return impl_->failed.load(); }
bool SegmentWriter::storageFailed() const { return impl_->storageFailed.load(); }
int64_t SegmentWriter::bytesWritten() const { return impl_->bytes.load(); }
int SegmentWriter::bitrate() const { return impl_->bitrate.load(); }
void SegmentWriter::interrupt() { impl_->interrupted = true; }

void SegmentWriter::requestBitrate(int bitrate) { impl_->requestedBitrate = bitrate; }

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
