#pragma once

#include "frame_clock.h"
#include "render_loop.h"
#include "recording/segment_writer.h"
#include "renderer.h"

#include <jni.h>

#include <array>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>

namespace evcam {

struct WatermarkSource;

struct Metrics {
    std::array<int64_t, kCameraCount> latched{}, previews{};
    unsigned online = 0;
    int64_t composite = 0, fpsMilli = 0;
    int64_t requested = 0, rendered = 0, encoded = 0, dropped = 0, segment = 0;
    int64_t bytes = 0, bitrate = 0;
    bool recording = false, storageFailed = false, locked = false;
};

// One control coroutine borrows the synchronous command slot. The EGL owner
// receives SurfaceTexture callbacks directly on its Android Looper.
class Compositor final {
public:
    using Command = std::function<bool(Renderer&)>;
    explicit Compositor(JavaVM* vm);
    ~Compositor();
    Compositor(const Compositor&) = delete;
    Compositor& operator=(const Compositor&) = delete;

    bool ready() const { return ready_; }
    jobject frameLooper() const { return loop_->looper(); }
    bool invoke(const Command& command, bool redraw = false);
    void signal(int slot);
    void destroyInput(int slot);
    bool setComposite(ANativeWindow* window);
    bool startRecording(const RecordingConfig& config, WatermarkSource source, SegmentWriter::Finalized finalized);
    bool stopRecording(int64_t timeoutMs);
    void requestBitrate(int bitrate);
    void configureNext(SegmentOptions options);
    bool usingDirectory(const std::string& directory) const;
    bool lockRecording();
    Metrics snapshot();

private:
    using Clock = std::chrono::steady_clock;
    struct Inputs {
        unsigned dirty = 0;
        std::array<int64_t, kCameraCount> arrivalNs{};
    };
    void run(JavaVM* vm);
    bool dispatch(Renderer& renderer);
    void draw(Renderer& renderer, const Inputs& inputs, bool redraw, Clock::time_point now);
    void countPreview(Clock::time_point now);
    void releaseInputs(EncoderSurface& encoder);

    // Only synchronous commands transfer ownership. The control thread may
    // read the writer's own synchronized state between commands.
    std::unique_ptr<SegmentWriter> writer_;
    std::unique_ptr<EncoderSurface> encoder_;
    bool storageFailed_ = false;

    // Render thread only.
    Metrics counters_;
    MosaicClock mosaic_;
    int64_t startNs_ = 0, fpsFrames_ = 0;
    Clock::time_point fpsStart_{};
    Clock::time_point inputDeadline_ = Clock::time_point::max();

    std::mutex mutex_;
    std::condition_variable wake_;
    RenderLoop* loop_ = nullptr;
    const Command* command_ = nullptr;
    bool initialized_ = false, ready_ = false, stopping_ = false, result_ = false;
    bool commandRedraw_ = false, encoderReady_ = false;
    Inputs pending_;
    Metrics published_;
    Clock::time_point lastPreview_{};
    std::thread thread_;
};
}  // namespace evcam
