#include "segment_writer.h"

#include "log.h"
#include "playback/storage.h"
#include "recovery_index.h"
#include "segment_budget.h"
#include "segment_file.h"
#include "segment_timeline.h"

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
#include <optional>
#include <system_error>
#include <thread>
#include <utility>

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
          bitrate(config.bitrate), timeline(config.startWallMs, config.segmentDurationMs, config.rateHint) {}

    ~Impl() { stop(kDefaultDrainMs); }

    std::mutex optionsMutex;
    SegmentOptions options;
    std::optional<SegmentOptions> pending;
    const Finalized finalized;
    const bool hevc;
    const int width, height;
    Codec codec;
    Window surface;
    std::thread worker;
    writer::SegmentFile file;
    std::atomic<int64_t> drainMs{-1};
    std::atomic<int64_t> dequeued{0}, written{0}, bytes{0};
    std::atomic<int> segment{0}, bitrate, requestedBitrate{0};
    std::atomic<bool> failed{false}, storageFailed{false}, interrupted{false};

    // From start through EOS, only the drain thread touches the following state.
    Timeline timeline;
    Format syncRequest, bitrateRequest, outputFormat;
    struct Buffer {
        void* data = nullptr;
        size_t size = 0;
    };
    std::array<Buffer, 2> csd{};
    Muxer muxer;
    ssize_t track = -1;
    int64_t segmentBytes = 0, firstUs = 0, checkpointUs = 0;

    bool start(const RecordingConfig& config) {
        const char* mime = hevc ? kHevc : kAvc;
        codec.reset(config.codecName.empty() ? AMediaCodec_createEncoderByType(mime) :
                                              AMediaCodec_createCodecByName(config.codecName.c_str()));
        Format format(AMediaFormat_new());
        syncRequest.reset(AMediaFormat_new());
        if (!codec || !format || !syncRequest) {
            setError("Cannot create %s encoder (%s) or media format", mime, config.codecName.c_str());
            return false;
        }
        AMediaFormat_setInt32(syncRequest.get(), "request-sync", 0);
        AMediaFormat_setString(format.get(), AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_WIDTH, config.width);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_HEIGHT, config.height);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_BIT_RATE, config.bitrate);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_BITRATE_MODE, kBitrateModeVbr);
        // This is a rate-control hint, not a cadence. EGL supplies the actual input timestamps.
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_FRAME_RATE, config.rateHint);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_COLOR_FORMAT, kColorFormatSurface);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
        if (!check(AMediaCodec_configure(codec.get(), format.get(), nullptr, nullptr,
                                         AMEDIACODEC_CONFIGURE_FLAG_ENCODE),
                   "AMediaCodec_configure")) return false;

        ANativeWindow* window = nullptr;
        const auto status = AMediaCodec_createInputSurface(codec.get(), &window);
        surface.reset(window);
        if (!surface || status != AMEDIA_OK) {
            setError("AMediaCodec_createInputSurface failed: %d", status);
            return false;
        }
        if (!check(AMediaCodec_start(codec.get()), "AMediaCodec_start")) return false;
        try {
            worker = std::thread(&Impl::run, this);
        } catch (const std::system_error& error) {
            AMediaCodec_stop(codec.get());
            setError("Cannot start encoder drain: %s", error.what());
            return false;
        }
        return true;
    }

    bool stop(int64_t timeoutMs) {
        if (worker.joinable()) {
            drainMs.store(timeoutMs > 0 ? timeoutMs : kDefaultDrainMs);
            worker.join();
            surface.reset();
            codec.reset();
        }
        return !failed.load();
    }

    bool updateFormat() {
        Format next(AMediaCodec_getOutputFormat(codec.get()));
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
            if (muxer && (buffer.size != csd[i].size ||
                          std::memcmp(buffer.data, csd[i].data, buffer.size) != 0)) {
                // Changed parameter sets cannot be mixed into the active track.
                timeline.requireSync();
            }
        }
        outputFormat = std::move(next);
        csd = buffers;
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
        if (!outputFormat && !updateFormat()) return false;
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

    bool consume(size_t index, AMediaCodecBufferInfo info) {
        if (!info.size || (info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) return true;
        if (info.presentationTimeUs < 0 || info.offset < 0 || info.size < 0 ||
            (info.flags & AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME)) {
            setError("Invalid or incomplete video output sample");
            return false;
        }
        // A sync sample is already out of MediaCodec while we finish, validate and
        // publish the old segment. Credit it once, even if the timeline skips it.
        ++dequeued;
        const auto sample = timeline.next(info.presentationTimeUs, info.flags & kSyncSample);
        if (sample.requestSync && syncRequest && drainMs.load() < 0) {
            const auto status = AMediaCodec_setParameters(codec.get(), syncRequest.get());
            if (status != AMEDIA_OK) {
                logInfo("Video sync request rejected (%d); using periodic keyframes", status);
                syncRequest.reset();
            }
        }
        if (sample.action == Timeline::Action::Skip) return true;

        size_t capacity = 0;
        const auto* data = AMediaCodec_getOutputBuffer(codec.get(), index, &capacity);
        if (!data || static_cast<size_t>(info.offset) + info.size > capacity) {
            setError("Invalid video output buffer");
            return false;
        }
        if (sample.action == Timeline::Action::Start &&
            !beginSegment(sample.wallMs, info.presentationTimeUs)) return false;

        // The NDK returns MediaCodecBuffer::data(), already advanced by offset.
        info.offset = 0;
        info.presentationTimeUs = sample.presentationUs;
        info.flags &= kSyncSample;
        if (!check(AMediaMuxer_writeSampleData(muxer.get(), track, data, &info),
                   "AMediaMuxer_writeSampleData")) return storageError();
        segmentBytes += info.size;
        bytes += info.size;
        if (sample.action == Timeline::Action::Start && written.load() > 0) ++segment;
        ++written;
        if (!writer::writeRecoverySample(file.indexFd(), info.presentationTimeUs, info.flags != 0,
                                         data, info.size)) {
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
    void applyBitrate() {
        const int target = requestedBitrate.exchange(0);
        if (target <= 0 || target == bitrate.load()) return;
        if (!bitrateRequest) bitrateRequest.reset(AMediaFormat_new());
        if (bitrateRequest) {
            AMediaFormat_setInt32(bitrateRequest.get(), "video-bitrate", target);
            if (AMediaCodec_setParameters(codec.get(), bitrateRequest.get()) == AMEDIA_OK) {
                bitrate = target;
                return;
            }
        }
        // A valid stream is worth keeping if a codec only supports a startup target.
        logInfo("Cannot change video bitrate to %d; keeping %d", target, bitrate.load());
    }

    bool drain() {
        using namespace std::chrono;
        bool sentEos = false;
        steady_clock::time_point deadline;
        for (;;) {
            if (interrupted) {
                setError("Encoder drain interrupted");
                return false;
            }
            int64_t waitUs = kPollUs;
            const int64_t timeout = drainMs.load();
            if (timeout < 0) {
                if (requestedBitrate.load(std::memory_order_relaxed)) applyBitrate();
            } else {
                if (!sentEos) {
                    deadline = steady_clock::now() + milliseconds(timeout);
                    if (!check(AMediaCodec_signalEndOfInputStream(codec.get()),
                               "AMediaCodec_signalEndOfInputStream")) return false;
                    sentEos = true;
                }
                waitUs = std::min<int64_t>(waitUs, duration_cast<microseconds>(
                        deadline - steady_clock::now()).count());
                if (waitUs <= 0) {
                    setError("Timed out draining video encoder EOS");
                    return false;
                }
            }

            AMediaCodecBufferInfo info{};
            const auto index = AMediaCodec_dequeueOutputBuffer(codec.get(), &info, waitUs);
            if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER ||
                index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                if (!updateFormat()) return false;
                continue;
            }
            if (index < 0) {
                setError("AMediaCodec_dequeueOutputBuffer failed: %zd", index);
                return false;
            }
            const bool consumed = consume(index, info);
            const auto status = AMediaCodec_releaseOutputBuffer(codec.get(), index, false);
            if (!consumed || !check(status, "AMediaCodec_releaseOutputBuffer")) return false;
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                if (!sentEos) setError("Unexpected video encoder EOS");
                return sentEos;
            }
        }
    }

    void run() {
        pthread_setname_np(pthread_self(), "EVCamMux");
        if (!drain()) failed.store(true);
        // Stop the producer even on a fatal drain error so EGL cannot block on
        // a full queue. A valid prefix can still be finalized after a codec error.
        if (!check(AMediaCodec_stop(codec.get()), "AMediaCodec_stop")) failed.store(true);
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

ANativeWindow* SegmentWriter::window() const { return impl_->surface.get(); }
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
