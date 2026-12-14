#pragma once

#include <android/native_window.h>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>

namespace evcam {

struct RecordingConfig {
    std::string directory;
    int width, height, bitrate, rateHint;
    int64_t segmentDurationMs, startWallMs, reservedBytes;
    std::string codecName;
    bool hevc;
};

struct SegmentOptions {
    std::string directory;
    int64_t segmentDurationMs, reservedBytes;
};

// One encoder per recording. The drain thread owns muxing and rotates on sync samples.
class SegmentWriter {
public:
    using Finalized = std::function<void(const std::string&)>;
    static std::unique_ptr<SegmentWriter> start(const RecordingConfig& config, Finalized finalized,
                                                bool& storageFailed);
    ~SegmentWriter();
    ANativeWindow* window() const;
    int64_t encodedSamples() const;
    int segmentIndex() const;
    bool failed() const;
    bool storageFailed() const;
    int64_t bytesWritten() const;
    int bitrate() const;
    bool locked() const;
    // Serial control thread, never EGL.
    void requestBitrate(int bitrate);
    void configureNext(SegmentOptions options);
    bool usingDirectory(const std::string& directory) const;
    bool lockCurrent();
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
