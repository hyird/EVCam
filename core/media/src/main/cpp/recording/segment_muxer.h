#pragma once

#include "diagnostics/timing.h"
#include "media_handles.h"
#include "segment_finalizer.h"
#include "segment_preparation.h"
#include "segment_timeline.h"
#include "segment_writer.h"
#include "storage/recovery_index.h"

#include <atomic>
#include <memory>
#include <mutex>
#include <optional>

namespace evcam::writer {

struct QueuePeaks;

// Only EVCamMux touches the timeline and active track. At a sync boundary
// the complete old track, including its index and thumbnail, changes owners.
class SegmentMuxer {
public:
    SegmentMuxer(const RecordingConfig& config, SegmentWriter::Finalized finalized,
                 MuxActivity& activity, RecordingFault& fault);
    ~SegmentMuxer();

    void requireSync() { timeline_.requireSync(); }
    SegmentTimeline::Sample next(RecordingPtsUs ptsUs, bool idr);
    bool active() const { return current_ != nullptr; }
    bool checkFinalization();
    bool begin(WallMs wallMs, RecordingPtsUs rawPtsUs, const TrackFormat& format, int bitrate, const QueuePeaks& peaks);
    bool write(const SegmentTimeline::Sample& sample, RecordingPtsUs rawPtsUs, bool idr,
               std::span<const uint8_t> payload, RecoveryDigest digest);
    bool flush();
    bool finish(const QueuePeaks& peaks);

    void configureNext(SegmentOptions options);
    bool takeThumbnailRequest() { return wantThumbnail_.exchange(false, std::memory_order_acq_rel); }
    void setThumbnail(std::vector<uint8_t> rgba);
    bool hasSamples() const { return written_.load() != 0; }
    void report(WriterProgress& progress) const;

private:
    struct Segment;
    bool prepare(RecordingPtsUs rawPtsUs, int bitrate, const QueuePeaks& peaks);
    std::unique_ptr<Segment> takeSegment(const QueuePeaks& peaks, bool rotating);
    bool checkpoint(SegmentPtsUs presentationUs);

    MuxActivity& activity_;
    const int initialBitrate_;
    const int64_t sessionId_;
    int64_t nextSegmentId_ = 0;
    std::optional<SegmentTransaction> opening_;
    mutable std::mutex optionsMutex_;
    SegmentOptions options_;
    std::optional<SegmentOptions> pending_;
    std::atomic<bool> wantThumbnail_{true};
    std::mutex thumbnailMutex_;
    std::vector<uint8_t> thumbnail_;
    std::atomic<int64_t> written_{0}, bytes_{0};
    std::atomic<RecordingPtsUs> lastWrittenPtsUs_{RecordingPtsUs{-1}};
    // Only rotation and reporting need to agree on the segment/destination pair.
    int64_t segment_ = 0;
    int64_t destinationId_ = -1;
    std::atomic<int64_t> syncUs_{0}, remainingMs_{-1}, observedBytesPerSecond_{0};

    SegmentTimeline timeline_;
    int64_t hintedBytes_ = 0;
    SegmentPtsUs checkpointUs_{}, nextEstimateUs_{};
    WarningGate slowIoWarn_;
    std::unique_ptr<Segment> current_;
    SegmentFinalizer<Segment> finalizer_;
    SegmentPreparation preparation_;
};

}  // namespace evcam::writer
