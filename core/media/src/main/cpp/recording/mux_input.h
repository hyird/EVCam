#pragma once

#include "codec_drain.h"
#include "segment_muxer.h"

namespace evcam::writer {

// EVCamMux owns format changes and timeline decisions in the same sequence as
// the compressed samples. It never calls a codec, even for sync requests.
class MuxInput {
public:
    MuxInput(const RecordingConfig& config, MuxActivity& activity, SegmentMuxer& muxer)
        : activity_(activity), muxer_(muxer), dual_(config.dual),
          format_{config.hevc, config.width, config.height, {}, {}} {}
    bool run(MuxQueue<Format>& queue, CodecDrain& drain);
    bool finish() { return muxer_.finish(peaks_); }
    void report(WriterProgress& progress) const;

private:
    bool updateFormat(int lane, Format next);
    bool consume(const MuxQueue<Format>::Event& event, CodecDrain& drain);

    MuxActivity& activity_;
    SegmentMuxer& muxer_;
    const bool dual_;
    TrackFormat format_;
    std::array<bool, 2> formatted_{};
    QueuePeaks peaks_;
    std::atomic<int64_t> ioUs_{0}, rotationUs_{0};
};

}  // namespace evcam::writer
