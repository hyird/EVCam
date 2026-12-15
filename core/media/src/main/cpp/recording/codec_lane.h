#pragma once

#include "media_handles.h"
#include "render/native_window.h"
#include "sample_queue.h"

#include <media/NdkMediaCodec.h>

#include <atomic>

namespace evcam {
struct RecordingConfig;

namespace writer {

struct QueuePeaks {
    std::size_t depth = 0, bytes = 0;
};

// Codec stop must unblock a stalled EGL producer. Keep its borrowed window
// alive until that producer has detached and the mux thread has joined.
class CodecLane {
public:
    using Queue = SampleQueue<Format>;

    ~CodecLane();
    bool start(const RecordingConfig& config);
    bool stop();
    void release();
    ANativeWindow* window() const { return surface_.get(); }
    media_status_t setParameters(AMediaFormat* request);
    bool signalEos();

    bool poll(int64_t waitUs, std::atomic<int64_t>& dequeued, QueuePeaks& peaks);
    bool full() const { return !codecEos_ && !queue_.writable(); }
    Queue& queue() { return queue_; }

private:
    bool copySample(std::size_t index, const AMediaCodecBufferInfo& info);

    std::unique_ptr<AMediaCodec, Releaser<AMediaCodec_delete>> codec_;
    NativeWindow surface_;
    Queue queue_;
    bool started_ = false, codecEos_ = false;
};

}  // namespace writer
}  // namespace evcam
