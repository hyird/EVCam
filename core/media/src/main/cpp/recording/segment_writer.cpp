#include "segment_writer.h"

#include "log.h"
#include "recovery_index.h"
#include "segment_budget.h"
#include "segment_space.h"
#include "segment_file.h"
#include "segment_timeline.h"
#include "gop_order.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>
#include <pthread.h>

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
    Impl(const RecordingConfig& config, Finalized finalized, const std::shared_ptr<RecordingFault>& fault)
        : options{config.directory, config.segmentDurationMs, config.reservedBytes},
          finalized(std::move(finalized)), fault(fault), hevc(config.hevc), width(config.width), height(config.height),
          laneCount(config.dual ? 2 : 1), bitrate(config.bitrate),
          timeline(config.startWallMs, config.segmentDurationMs, config.rateHint) {}

    ~Impl() { stop(kDefaultDrainMs); }

    std::mutex optionsMutex;
    SegmentOptions options;
    std::optional<SegmentOptions> pending;
    const Finalized finalized;
    const std::shared_ptr<RecordingFault> fault;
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
    std::atomic<bool> failed{false}, interrupted{false};
    std::atomic<Stage> stage{Stage::Codec};
    std::atomic<int64_t> ioUs{0}, syncUs{0}, rotationUs{0}, remainingMs{-1}, observedBytesPerSecond{0};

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
    int64_t segmentBytes = 0, firstUs = 0, checkpointUs = 0, nextEstimateUs = 0;

    void enter(Stage value) { stage.store(value, std::memory_order_relaxed); }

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

    bool storageError() { return fail(stage.load(std::memory_order_relaxed)); }

    bool finishSegment(std::optional<int64_t> nextStartUs = std::nullopt) {
        if (!muxer) return true;
        enter(Stage::Publish);
        const auto status = AMediaMuxer_stop(muxer.get());
        muxer.reset();
        if (!segmentBytes) setError("Cannot publish an empty segment");
        if (!check(status, "AMediaMuxer_stop") || !segmentBytes || !validateSegment(file.fd(), segmentBytes)) {
            file.retain();
            return storageError();
        }
        if (!file.publish()) {
            setError("Cannot publish MP4 in %s: %s", options.directory.c_str(), strerror(errno));
            return storageError();
        }
        // Publish the completed file even when the next volume is unavailable.
        const bool ready = !nextStartUs || applyOptions(*nextStartUs);
        if (finalized) finalized(file.path());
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
        if (!preflight(options, bitrate.load(), writer::observedRate(segmentBytes, elapsedUs - firstUs)))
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
        enter(Stage::Codec);
        track = AMediaMuxer_addTrack(next.get(), outputFormat.get());
        if (track < 0) {
            setError("AMediaMuxer_addTrack failed: %zd", track);
            return false;
        }
        enter(Stage::Write);
        if (!check(AMediaMuxer_start(next.get()), "AMediaMuxer_start")) return storageError();
        muxer = std::move(next);
        segmentBytes = checkpointUs = nextEstimateUs = 0;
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
        // The validated access unit is now private. Reuse the codec lane before
        // touching disk, without holding an output buffer or queuing another GOP.
        ++dequeued;
        if (laneCount == 2) order.complete();
        return writeSample(lane, info);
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
        if (sample.action == Timeline::Action::Skip) {
            enter(Stage::Keyframe);
            return true;
        }

        const auto started = Clock::now();
        if (sample.action == Timeline::Action::Start) {
            // Never pair a new segment index with the previous near-zero forecast.
            remainingMs.store(-1, std::memory_order_relaxed);
            const bool rotating = muxer != nullptr;
            if (!beginSegment(sample.wallMs, info.presentationTimeUs)) return false;
            if (rotating) rotationUs.store(elapsedUsSince(started), std::memory_order_relaxed);
        }
        enter(Stage::Write);

        info.offset = 0;
        info.presentationTimeUs = sample.presentationUs;
        info.flags &= kSyncSample;
        if (!check(AMediaMuxer_writeSampleData(muxer.get(), track, sampleData.data(), &info),
                   "AMediaMuxer_writeSampleData")) return storageError();
        segmentBytes += info.size;
        bytes += info.size;
        if (sample.action == Timeline::Action::Start && written.load() > 0) ++segment;
        ++written;
        enter(Stage::Index);
        if (!writer::writeRecoverySample(file.indexFd(), info.presentationTimeUs, info.flags != 0,
                                         sampleData.data(), info.size)) {
            setError("Cannot append recovery index: %s", strerror(errno));
            return storageError();
        }
        // Catch deferred write errors and detached volumes during long segments.
        if (sample.presentationUs - checkpointUs >= kCheckpointUs) {
            enter(Stage::Sync);
            const auto checkpoint = Clock::now();
            if (!file.checkpoint()) {
                setError("Cannot flush active recording: %s", strerror(errno));
                return storageError();
            }
            syncUs.store(elapsedUsSince(checkpoint), std::memory_order_relaxed);
            checkpointUs = sample.presentationUs;
        }
        ioUs.fetch_add(elapsedUsSince(started), std::memory_order_relaxed);
        enter(Stage::Codec);
        if (sample.presentationUs >= nextEstimateUs) {
            observedBytesPerSecond.store(writer::observedRate(segmentBytes, sample.presentationUs),
                                         std::memory_order_relaxed);
            remainingMs.store(timeline.remainingMs(sample.wallMs), std::memory_order_relaxed);
            nextEstimateUs = sample.presentationUs + 250'000;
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
                enter(Stage::Drain);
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
        if (!drain()) fail(stage.load(std::memory_order_relaxed));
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
int64_t SegmentWriter::dequeuedSamples() const { return impl_->dequeued.load(); }
bool SegmentWriter::canSubmit() const { return impl_->laneCount == 1 || impl_->order.canSubmit(); }
bool SegmentWriter::failed() const { return impl_->failed.load(); }
RecordingFault& SegmentWriter::fault() const { return *impl_->fault; }

WriterProgress SegmentWriter::progress() const {
    const auto& s = *impl_;
    const auto written = s.written.load();
    return {s.stage.load(), s.dequeued.load(), written, s.bytes.load(), s.segment.load(), s.bitrate.load(),
            s.ioUs.load(), s.syncUs.load(), s.rotationUs.load(), s.remainingMs.load(), s.observedBytesPerSecond.load()};
}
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
