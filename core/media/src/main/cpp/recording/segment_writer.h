#pragma once

#include "segment_transaction.h"

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

struct ANativeWindow;

namespace evcam {

struct RecordingConfig {
    std::string directory;
    int width, height, bitrate, rateHint;
    int64_t segmentDurationMs, startWallMs, reservedBytes;
    std::string codecName;
    bool hevc, dual, cbr = false;
    int64_t sessionId = 0;
};

struct SegmentOptions {
    std::string directory;
    int64_t segmentDurationMs, reservedBytes;
    int64_t destinationId = 0;
};

// One MP4 track per recording, with one or two hardware input surfaces.
class SegmentWriter {
public:
    static constexpr int kThumbnailWidth = 320;
    static constexpr int kThumbnailHeight = 180;
    static constexpr std::size_t kThumbnailBytes = kThumbnailWidth * kThumbnailHeight * 4;
    using Finalized = std::function<void(const SegmentTransaction&, const PublishedSegment*)>;

    static std::unique_ptr<SegmentWriter> start(const RecordingConfig& config, Finalized finalized,
                                                const std::shared_ptr<RecordingFault>& fault);
    ~SegmentWriter();
    ANativeWindow* window(int lane) const;
    // Encoder thread only. A negative lane means both groups are still in use.
    int submitInput(int64_t ptsNs);
    bool takeThumbnailRequest();
    void setThumbnail(std::vector<uint8_t> rgba);
    int64_t dequeuedSamples() const;
    bool canSubmit() const;
    bool storageBackedUp() const;
    bool failed() const;
    RecordingFault& fault() const;
    WriterProgress progress() const;
    // Serial control thread, never EGL.
    void requestBitrate(int bitrate);
    void configureNext(SegmentOptions options);
    // Abort a stalled producer; the drain thread stops the codec to unblock EGL.
    void interrupt();
    // Called after detaching EGL. Drains EOS, finalizes and joins before returning.
    bool stop(int64_t timeoutMs);

private:
    struct Impl;
    explicit SegmentWriter(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl_;
};

}  // namespace evcam
