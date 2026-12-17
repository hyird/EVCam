#include "segment_muxer.h"

#include "codec_lane.h"
#include "diagnostics/trace.h"
#include "gop_order.h"
#include "recovery_journal.h"
#include "segment_budget.h"
#include "segment_space.h"
#include "storage/mp4.h"
#include "storage/segment_file.h"

#include <media/NdkMediaMuxer.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cinttypes>
#include <cstring>
#include <utility>

namespace evcam::writer {
namespace {
using Clock = std::chrono::steady_clock;
using Stage = RecordingStage;
constexpr int64_t kCheckpointUs = 5'000'000;
constexpr int64_t kWritebackStepBytes = 512 << 10;

bool sameVolume(int fd, const std::string& directory) {
    struct stat file{}, destination{};
    return fstat(fd, &file) == 0 && stat(directory.c_str(), &destination) == 0 &&
           file.st_dev == destination.st_dev;
}

bool flushJournal(RecoveryJournal& journal) {
    if (journal.flush()) return true;
    setError("Cannot append recovery index: %s", strerror(errno));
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

struct SegmentMuxer::Segment {
    Segment(const std::string& directory, int64_t firstUs)
        : directory(directory), firstUs(firstUs), lastUs(firstUs) {}

    ~Segment() {
        // Only a successfully started track takes ownership of the staging
        // files. Never discard it on a failed stop, validation or exception.
        muxer.reset();
        file.retain();
    }

    FinalizationResult finalize();

    const std::string directory;
    const int64_t firstUs;
    int64_t lastUs, bytes = 0, maxWriteUs = 0, maxSyncUs = 0;
    uint32_t samples = 0;
    SegmentFile file;
    RecoveryJournal journal;
    std::unique_ptr<AMediaMuxer, Releaser<AMediaMuxer_delete>> muxer;
    ssize_t track = -1;
    int number = 0;
    QueuePeaks peaks;
    std::vector<uint8_t> thumbnail;
};

SegmentMuxer::SegmentMuxer(const RecordingConfig& config, SegmentWriter::Finalized finalized, MuxActivity& activity)
    : activity_(activity), initialBitrate_(config.bitrate),
      options_{config.directory, config.segmentDurationMs, config.reservedBytes},
      timeline_(config.startWallMs, config.segmentDurationMs, config.rateHint, GopOrder::periodicFrames(config.codecName)),
      finalizer_(std::move(finalized)) {}

SegmentMuxer::~SegmentMuxer() = default;

void SegmentMuxer::configureNext(SegmentOptions options) {
    std::scoped_lock guard(optionsMutex_);
    pending_ = std::move(options);
}


void SegmentMuxer::setThumbnail(std::vector<uint8_t> rgba) {
    std::scoped_lock lock(thumbnailMutex_);
    // A late readback of the retired track must not become the next cover.
    if (!wantThumbnail_.load(std::memory_order_relaxed)) thumbnail_ = std::move(rgba);
}

void SegmentMuxer::report(WriterProgress& progress) const {
    {
        std::scoped_lock guard(optionsMutex_);
        progress.written = written_.load();
        progress.bytes = bytes_.load();
        progress.segment = segment_;
        progress.destinationId = destinationId_;
        progress.attemptId = options_.destinationId;
    }
    progress.syncUs = syncUs_.load();
    progress.remainingMs = remainingMs_.load();
    progress.observedBytesPerSecond = observedBytesPerSecond_.load();
    progress.lastWrittenPtsUs = lastWrittenPtsUs_.load();
}

SegmentTimeline::Sample SegmentMuxer::next(int64_t ptsUs, bool idr) {
    const auto sample = timeline_.next(ptsUs, idr);
    if (sample.action != SegmentTimeline::Action::Append)
        activity_.waitForIdr(sample.action == SegmentTimeline::Action::Skip);
    // Never pair a new segment index with the previous near-zero forecast.
    if (sample.action == SegmentTimeline::Action::Start) remainingMs_.store(-1, std::memory_order_relaxed);
    return sample;
}

bool SegmentMuxer::flush() {
    if (!active() || !current_->journal.pending()) return true;
    activity_.enter(Stage::Index);
    return flushJournal(current_->journal);
}

FinalizationResult SegmentMuxer::Segment::finalize() {
    ScopedTrace trace("EVCamMux::finishSegment");
    const auto finishStart = Clock::now();
    if (!flushJournal(journal)) return {Stage::Index, lastError()};

    const auto stopStart = Clock::now();
    const auto status = AMediaMuxer_stop(muxer.get());
    muxer.reset();
    const auto stopMs = elapsedUsSince(stopStart) / 1000;
    file.trimPreallocation();
    if (!checkMedia(status, "AMediaMuxer_stop")) return {Stage::Publish, lastError()};
    if (!bytes || !samples) {
        setError("Cannot publish an empty segment");
        return {Stage::Publish, lastError()};
    }
    const auto validateStart = Clock::now();
    if (!validateSegment(file.fd(), bytes, samples)) return {Stage::Publish, lastError()};
    const auto validateMs = elapsedUsSince(validateStart) / 1000;
    const auto publishStart = Clock::now();
    const auto publication = file.publish();
    if (!publication) {
        setError("Cannot publish MP4 in %s: op=%s errno=%d (%s) renameat2Errno=%d linkatErrno=%d",
                 directory.c_str(), publication.operation, publication.error, strerror(publication.error),
                 publication.renameError, publication.linkError);
        return {Stage::Publish, lastError()};
    }
    const auto publishMs = elapsedUsSince(publishStart) / 1000;
    const auto totalMs = elapsedUsSince(finishStart) / 1000;
    const int64_t durMs = std::max<int64_t>(0, (lastUs - firstUs) / 1000);
    const int64_t kbps = durMs > 0 ? (bytes * 8) / durMs : 0;
    const std::string& publishedPath = file.path();
    const auto slash = publishedPath.rfind('/');
    const char* fileName = slash == std::string::npos ? publishedPath.c_str() : publishedPath.c_str() + slash + 1;
    const auto log = totalMs >= 500 || maxSyncUs >= 150'000 ? logWarn : logInfo;
    log("Segment finalized #%d %s: samples=%u size=%" PRId64 "KB dur=%" PRId64 "ms kbps=%" PRId64
        " stop=%" PRId64 "ms validate=%" PRId64 "ms publish=%" PRId64 "ms total=%" PRId64 "ms"
        " maxWrite=%" PRId64 "ms maxSync=%" PRId64 "ms maxQueue=%zu/%zuKB"
        " op=%s renameat2Errno=%d linkatErrno=%d",
        number, fileName, samples, bytes >> 10, durMs, kbps,
        stopMs, validateMs, publishMs, totalMs, maxWriteUs / 1000, maxSyncUs / 1000,
        peaks.depth, peaks.bytes >> 10, publication.operation,
        publication.renameError, publication.linkError);
    return {};
}

std::unique_ptr<SegmentMuxer::Segment> SegmentMuxer::takeSegment(const QueuePeaks& peaks, bool rotating) {
    if (!active()) return {};
    current_->number = segment_ + 1;
    current_->peaks = peaks;
    {
        std::scoped_lock lock(thumbnailMutex_);
        current_->thumbnail.swap(thumbnail_);
        if (rotating) wantThumbnail_.store(true, std::memory_order_release);
    }
    return std::move(current_);
}

bool SegmentMuxer::checkFinalization() {
    const auto& failure = finalizer_.failure();
    const auto stage = failure.stage();
    if (stage == Stage::None) return true;
    activity_.enter(stage);
    relayError(failure.message());
    return false;
}

bool SegmentMuxer::finish(const QueuePeaks& peaks) {
    activity_.enter(Stage::Publish);
    finalizer_.finish(takeSegment(peaks, false));
    preparation_.stop();
    return checkFinalization();
}

bool SegmentMuxer::prepare(int64_t rawPtsUs, int bitrate, const QueuePeaks& peaks) {
    activity_.enter(Stage::Prepare);
    {
        std::scoped_lock guard(optionsMutex_);
        if (pending_) {
            if (pending_->segmentDurationMs != options_.segmentDurationMs && pending_->segmentDurationMs > 0)
                timeline_.setDurationAtStart(pending_->segmentDurationMs);
            options_ = std::move(*pending_);
            pending_.reset();
        }
    }
    if (options_.segmentDurationMs <= 0 || options_.reservedBytes < 0) {
        setError("Invalid next segment settings");
        return false;
    }
    // Load may clear mid-segment. Reserve for a return to the starting target.
    const auto rate = active() ? observedRate(current_->bytes, rawPtsUs - current_->firstUs) : 0;
    const auto target = spaceTarget(std::max(initialBitrate_, bitrate), options_.segmentDurationMs,
                                    options_.reservedBytes, rate);
    if (checkSpace(options_.directory, target)) return true;
    int error = errno;
    if (error == ENOSPC && active() && sameVolume(current_->file.fd(), options_.directory)) {
        // The old track may still hold an unused KEEP_SIZE reservation. Only
        // here wait for trim, then recheck the exact same plan. Options
        // queued during publication belong to the following sync boundary.
        activity_.enter(Stage::Publish);
        finalizer_.finish(takeSegment(peaks, true));
        if (!checkFinalization()) return false;
        activity_.enter(Stage::Prepare);
        if (checkSpace(options_.directory, target)) return true;
        error = errno;
    }
    setError("Cannot reserve %lld bytes in %s: %s", static_cast<long long>(target),
             options_.directory.c_str(), strerror(error));
    return false;
}

bool SegmentMuxer::begin(int64_t wallMs, int64_t rawPtsUs, const TrackFormat& format, int bitrate,
                         const QueuePeaks& peaks) {
    if (active()) {
        // A retired track must publish before another track changes owners.
        activity_.enter(Stage::Publish);
        finalizer_.join();
        if (!checkFinalization()) return false;
    }
    if (!prepare(rawPtsUs, bitrate, peaks)) return false;

    const auto expectedBytes = std::clamp<unsigned __int128>(
        static_cast<unsigned __int128>(bitrate) * options_.segmentDurationMs / 8000, 1U << 20, 512U << 20);
    auto staged = preparation_.take(options_.directory, wallMs);
    if (staged.fd() < 0 && !staged.create(options_.directory, wallMs)) {
        setError("Cannot stage MP4 in %s: %s", options_.directory.c_str(), strerror(errno));
        return false;
    }
    // The storage coroutine budgets the entire upcoming segment. Do not
    // consume that budget twice by reserving blocks before the final check.
    staged.preallocate(static_cast<int64_t>(expectedBytes));
    auto next = std::make_unique<Segment>(options_.directory, rawPtsUs);
    if (!next->journal.begin(staged.indexFd(), format.hevc, format.width, format.height, format.csd[0], format.csd[1])) {
        setError("Cannot initialize recovery index: %s", strerror(errno));
        return false;
    }
    next->muxer.reset(AMediaMuxer_new(staged.fd(), AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4));
    if (!next->muxer) {
        setError("AMediaMuxer_new failed");
        return false;
    }
    activity_.enter(Stage::Codec);
    next->track = AMediaMuxer_addTrack(next->muxer.get(), format.output.get());
    if (next->track < 0) {
        setError("AMediaMuxer_addTrack failed: %zd", next->track);
        return false;
    }
    activity_.enter(Stage::Write);
    if (!checkMedia(AMediaMuxer_start(next->muxer.get()), "AMediaMuxer_start")) return false;
    next->file = std::move(staged);
    // A failed start leaves any unsealed old track for finish().
    if (active()) {
        const bool changedDirectory = current_->directory != next->directory;
        finalizer_.rotate(takeSegment(peaks, true), changedDirectory);
    }
    current_ = std::move(next);
    hintedBytes_ = checkpointUs_ = nextEstimateUs_ = 0;
    return true;
}

bool SegmentMuxer::checkpoint(int64_t presentationUs) {
    if (!flush()) return false;
    activity_.enter(Stage::Sync);
    ScopedTrace trace("EVCamMux::checkpoint");
    const auto started = Clock::now();
    if (!current_->file.checkpoint()) {
        setError("Cannot flush active recording: %s", strerror(errno));
        return false;
    }
    const auto duration = elapsedUsSince(started);
    syncUs_.store(duration, std::memory_order_relaxed);
    current_->maxSyncUs = std::max(current_->maxSyncUs, duration);
    if (duration >= 150'000) logWarn("Mux checkpoint slow: %" PRId64 " ms", duration / 1000);
    checkpointUs_ = presentationUs;
    return true;
}

bool SegmentMuxer::write(const SegmentTimeline::Sample& sample, int64_t rawPtsUs, bool idr,
                         std::span<const uint8_t> payload, RecoveryDigest digest) {
    activity_.enter(Stage::Write);
    AMediaCodecBufferInfo info{};
    info.size = static_cast<int32_t>(payload.size());
    info.presentationTimeUs = sample.presentationUs;
    info.flags = idr ? kSyncSample : 0;
    const auto started = Clock::now();
    auto& segment = *current_;
    if (!checkMedia(AMediaMuxer_writeSampleData(segment.muxer.get(), segment.track, payload.data(), &info),
                    "AMediaMuxer_writeSampleData")) return false;
    const auto writeUs = elapsedUsSince(started);
    segment.maxWriteUs = std::max(segment.maxWriteUs, writeUs);
    if (writeUs >= 50'000 && slowIoWarn_.admit(Clock::now()))
        logWarn("Mux writeSampleData slow: %" PRId64 " ms size=%d", writeUs / 1000, info.size);
    segment.lastUs = rawPtsUs;
    segment.bytes += info.size;
    ++segment.samples;
    if (sample.action == SegmentTimeline::Action::Start) {
        std::scoped_lock guard(optionsMutex_);
        if (hasSamples()) ++segment_;
        destinationId_ = options_.destinationId;
        bytes_ += info.size;
        ++written_;
    } else {
        bytes_ += info.size;
        ++written_;
    }
    if (segment.bytes - hintedBytes_ >= kWritebackStepBytes) {
        segment.file.hintWriteback(kWritebackStepBytes);
        hintedBytes_ = segment.bytes;
    }
    activity_.enter(Stage::Index);
    if (!segment.journal.append(sample.presentationUs, idr, digest)) {
        setError("Cannot append recovery index: %s", strerror(errno));
        return false;
    }
    if (idr && !flush()) return false;
    if (sample.presentationUs - checkpointUs_ >= kCheckpointUs && !checkpoint(sample.presentationUs)) return false;
    // Session PTS, not segment-local MP4 time, drives encoder lag feedback.
    lastWrittenPtsUs_ = rawPtsUs;
    if (sample.presentationUs >= nextEstimateUs_) {
        const auto rate = observedRate(segment.bytes, sample.presentationUs);
        const auto remaining = timeline_.remainingMs(sample.wallMs);
        observedBytesPerSecond_.store(rate, std::memory_order_relaxed);
        remainingMs_.store(remaining, std::memory_order_relaxed);
        nextEstimateUs_ = sample.presentationUs + 250'000;
        if (preparation_.due(remaining)) {
            SegmentOptions plan;
            {
                std::scoped_lock guard(optionsMutex_);
                plan = pending_ ? *pending_ : options_;
            }
            if (plan.segmentDurationMs > 0 && plan.reservedBytes >= 0) {
                const auto target = spaceTarget(initialBitrate_, plan.segmentDurationMs, plan.reservedBytes,
                                                rate, remaining);
                preparation_.start(std::move(plan.directory), timeline_.forecastStartWallMs(sample.wallMs), target);
            }
        }
    }
    return true;
}

}  // namespace evcam::writer
