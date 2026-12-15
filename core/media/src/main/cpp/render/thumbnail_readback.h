#pragma once

#include "scene.h"

#include <cstdint>
#include <vector>

namespace evcam {

class SegmentWriter;
class Watermark;

// Lives entirely inside the current encoder context. One optional DMA may be
// outstanding; normal frames only poll it, replacement and shutdown drain it.
class ThumbnailReadback final {
public:
    ThumbnailReadback(SegmentWriter& writer, int clientVersion, int width, int height);
    ~ThumbnailReadback();
    ThumbnailReadback(const ThumbnailReadback&) = delete;
    ThumbnailReadback& operator=(const ThumbnailReadback&) = delete;

    void poll() { if (sync_) harvest(false); }
    void captureIfRequested(SceneProgram& scene, const CameraImages& images, Watermark& watermark);

private:
    bool bindTarget();
    void releaseTarget();
    void readPixels();
    void harvest(bool wait);

    SegmentWriter& writer_;
    const int clientVersion_, width_, height_;
    GLuint fbo_ = 0, texture_ = 0, pbo_ = 0;
    GLsync sync_ = nullptr;
    std::vector<uint8_t> scratch_;
};

}  // namespace evcam
