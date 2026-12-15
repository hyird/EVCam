#include "thumbnail_readback.h"

#include "diagnostics/log.h"
#include "diagnostics/timing.h"
#include "diagnostics/trace.h"
#include "recording/segment_writer.h"
#include "watermark.h"

#include <cinttypes>
#include <cstring>
#include <utility>

namespace evcam {
namespace {

constexpr int kWidth = SegmentWriter::kThumbnailWidth;
constexpr int kHeight = SegmentWriter::kThumbnailHeight;
constexpr auto kBytes = SegmentWriter::kThumbnailBytes;

std::vector<uint8_t> flippedRgba(const uint8_t* src) {
    constexpr std::size_t kStride = kWidth * 4;
    std::vector<uint8_t> topDown(kBytes);
    for (int row = 0; row < kHeight; ++row) {
        std::memcpy(topDown.data() + static_cast<std::size_t>(row) * kStride,
                    src + static_cast<std::size_t>(kHeight - 1 - row) * kStride, kStride);
    }
    return topDown;
}

}  // namespace

ThumbnailReadback::ThumbnailReadback(SegmentWriter& writer, int clientVersion, int width, int height)
    : writer_(writer), clientVersion_(clientVersion), width_(width), height_(height) {}

ThumbnailReadback::~ThumbnailReadback() {
    if (sync_) harvest(true);
    if (pbo_) glDeleteBuffers(1, &pbo_);
    releaseTarget();
}

void ThumbnailReadback::releaseTarget() {
    if (fbo_) glDeleteFramebuffers(1, &fbo_);
    if (texture_) glDeleteTextures(1, &texture_);
    fbo_ = texture_ = 0;
}

bool ThumbnailReadback::bindTarget() {
    if (fbo_) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
        return true;
    }
    texture_ = newTexture(GL_TEXTURE_2D);
    if (!texture_) return false;
    if (clientVersion_ >= 3) glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, kWidth, kHeight);
    else glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, kWidth, kHeight, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glGenFramebuffers(1, &fbo_);
    if (fbo_) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture_, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
            if (clientVersion_ >= 3) {
                glGenBuffers(1, &pbo_);
                // A failed optional PBO must not invalidate the synchronous draw.
                if (!pbo_) while (glGetError() != GL_NO_ERROR) {}
            }
            return true;
        }
    }
    releaseTarget();
    return false;
}

void ThumbnailReadback::harvest(bool wait) {
    ScopedTrace trace("EVCamEncode::harvestThumbnail");
    const GLbitfield flags = wait ? GL_SYNC_FLUSH_COMMANDS_BIT : 0;
    const GLuint64 timeout = wait ? 200'000'000ULL : 0;
    const GLenum status = glClientWaitSync(sync_, flags, timeout);
    if (!wait && status == GL_TIMEOUT_EXPIRED) return;
    glDeleteSync(std::exchange(sync_, nullptr));
    if (status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo_);
        if (const auto* mapped = static_cast<const uint8_t*>(
                glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, kBytes, GL_MAP_READ_BIT))) {
            auto rgba = flippedRgba(mapped);
            if (glUnmapBuffer(GL_PIXEL_PACK_BUFFER)) writer_.setThumbnail(std::move(rgba));
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    } else if (status == GL_TIMEOUT_EXPIRED) {
        logWarn("Thumbnail PBO readback timed out");
    }
    while (glGetError() != GL_NO_ERROR) {}
}

void ThumbnailReadback::readPixels() {
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    if (pbo_) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo_);
        glBufferData(GL_PIXEL_PACK_BUFFER, kBytes, nullptr, GL_STREAM_READ);
        glReadPixels(0, 0, kWidth, kHeight, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        const GLenum color = GL_COLOR_ATTACHMENT0;
        glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, &color);
        if (glGetError() == GL_NO_ERROR) sync_ = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        return;
    }

    const auto start = TimingWindow::Clock::now();
    scratch_.resize(kBytes);
    glReadPixels(0, 0, kWidth, kHeight, GL_RGBA, GL_UNSIGNED_BYTE, scratch_.data());
    const int64_t readUs = elapsedUsSince(start);
    if (readUs >= 20'000) logWarn("Thumbnail sync glReadPixels slow: %" PRId64 " us", readUs);
    if (glGetError() == GL_NO_ERROR) writer_.setThumbnail(flippedRgba(scratch_.data()));
}

void ThumbnailReadback::captureIfRequested(SceneProgram& scene, const CameraImages& images, Watermark& watermark) {
    if (sync_ || !writer_.takeThumbnailRequest()) return;
    ScopedTrace trace("EVCamEncode::thumbnail");
    if (bindTarget()) {
        glViewport(0, 0, kWidth, kHeight);
        scene.render(images);
        if (watermark.drawTime()) readPixels();
        glViewport(0, 0, width_, height_);
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    // An optional thumbnail must not poison subsequent recording work.
    while (glGetError() != GL_NO_ERROR) {}
}

}  // namespace evcam
