#include "encoder_surface.h"

#include "recording/gop_order.h"
#include "recording/segment_writer.h"
#include "trace.h"
#include "window_policy.h"

#include <GLES2/gl2ext.h>
#include <android/native_window.h>
#include <pthread.h>
#include <sys/resource.h>

#include <cinttypes>
#include <cstring>
#include <system_error>
#include <utility>

namespace evcam {
namespace {

void storeFlippedRgba(SegmentWriter& writer, const uint8_t* src) {
    constexpr int kW = SegmentWriter::kThumbnailWidth;
    constexpr int kH = SegmentWriter::kThumbnailHeight;
    constexpr std::size_t kStride = kW * 4;
    std::vector<uint8_t> topDown(SegmentWriter::kThumbnailBytes);
    for (int row = 0; row < kH; ++row) {
        std::memcpy(topDown.data() + static_cast<std::size_t>(row) * kStride,
                    src + static_cast<std::size_t>(kH - 1 - row) * kStride, kStride);
    }
    writer.setThumbnail(std::move(topDown));
}

const char* windowFormatName(int format) {
    switch (format) {
        case 1: return "RGBA_8888";
        case 2: return "RGBX_8888";
        case 3: return "RGB_888";
        case 4: return "RGB_565";
        case 0x11: return "NV21";
        case 0x22: return "IMPLEMENTATION_DEFINED";
        case 0x23: return "YCbCr_420_888";
        case 0x32315659: return "YV12";
        default: return format < 0 ? "UNKNOWN" : "VENDOR_OR_NV12_AFBC";
    }
}

EGLint configAttrib(EGLDisplay display, EGLConfig config, EGLint attribute, EGLint fallback = 0) {
    EGLint value = fallback;
    return eglGetConfigAttrib(display, config, attribute, &value) ? value : fallback;
}

EncoderConfigAttr describeConfig(EGLDisplay display, EGLConfig config, int index, bool isSharedFallback) {
    return {
        .index = index,
        .colorBufferType = configAttrib(display, config, EGL_COLOR_BUFFER_TYPE, kEglRgbBuffer),
        .red = configAttrib(display, config, EGL_RED_SIZE),
        .green = configAttrib(display, config, EGL_GREEN_SIZE),
        .blue = configAttrib(display, config, EGL_BLUE_SIZE),
        .alpha = configAttrib(display, config, EGL_ALPHA_SIZE),
        .depth = configAttrib(display, config, EGL_DEPTH_SIZE),
        .stencil = configAttrib(display, config, EGL_STENCIL_SIZE),
        .samples = configAttrib(display, config, EGL_SAMPLES),
        .bufferSize = configAttrib(display, config, EGL_BUFFER_SIZE),
        .visualId = configAttrib(display, config, EGL_NATIVE_VISUAL_ID),
        .isSharedFallback = isSharedFallback,
    };
}

}  // namespace

EncoderSurface::EncoderSurface(EGLDisplay display, EGLConfig config, int clientVersion, int width, int height)
    : display_(display), config_(config), clientVersion_(clientVersion), width_(width), height_(height) {}

EncoderSurface::~EncoderSurface() {
    stop();
    clearBanks();
}

void EncoderSurface::clearBanks() {
    pendingRelease_ = nullptr;
    for (auto& bank : frames_.banks()) {
        bank.image.clear(display_);
    }
}

bool EncoderSurface::start(SegmentWriter& writer, WatermarkAtlas atlas, std::function<void()> resume) {
    // Allow the second codec to start while the first GOP is still draining.
    if (writer.window(1)) extraFrames_ = writer::GopOrder::kFrames;
    try {
        worker_ = std::thread(&EncoderSurface::run, this, std::ref(writer), std::move(atlas), std::move(resume));
    } catch (const std::system_error& error) {
        setError("Cannot start encoder surface thread: %s", error.what());
        return false;
    }
    std::unique_lock lock(initMutex_);
    initialized_.wait(lock, [this] { return ready_ || failed(); });
    return ready_;
}

bool EncoderSurface::stop(const std::function<void()>& interrupt) {
    if (worker_.joinable()) {
        frames_.close();
        if (interrupt) {
            std::unique_lock lock(initMutex_);
            if (!initialized_.wait_for(lock, std::chrono::seconds(2), [this] { return finished_; })) {
                lock.unlock();
                failed_ = true;
                setError("Timed out presenting the final encoder input");
                interrupt();
            }
        }
        worker_.join();
    }
    return !failed();
}

bool EncoderSurface::initialize(const WatermarkAtlas& atlas) {
    if (!EglExt::get().imageTargetTexture2DOES) {
        setError("Missing glEGLImageTargetTexture2DOES on encoder context");
        return false;
    }
    if (!scene_.initialize(GL_TEXTURE_EXTERNAL_OES, clientVersion_) ||
        !watermark_.initialize(atlas, clientVersion_, width_, height_)) return false;
    const char* extensions = eglQueryString(display_, EGL_EXTENSIONS);
    eglWaitSyncSupported_ = hasExtension(extensions, "EGL_KHR_wait_sync");
    for (int i = 0; i < kCameraCount; ++i) {
        oesTextures_[i] = newTexture(GL_TEXTURE_EXTERNAL_OES);
        if (!oesTextures_[i]) return false;
        images_[i].texture = oesTextures_[i];
        images_[i].lensSlot = i;
        images_[i].online = false;
    }
    glViewport(0, 0, width_, height_);
    return glOk("initialize encoder OES pipeline");
}

bool EncoderSurface::offer(const Renderer& renderer, std::optional<int64_t> ptsNs, const SegmentWriter& writer,
                           int64_t& dropped) {
    const auto selection = frames_.select(ptsNs);
    if (selection.dropped) ++dropped;
    if (selection.retired) {
        // Withdrawn before consumer pickup: release hardware frames immediately.
        selection.retired->image.clear(display_);
    }
    if (!selection.write) return true;
    if (extraFrames_) {
        // Measure lost capture time, not time spent sleeping on Render (it never waits).
        if (!writer.canSubmit()) {
            if (blockedSinceNs_ < 0) blockedSinceNs_ = selection.write->ptsNs;
            ++gopRejected_;
            ++dropped;
            return true;
        }
        if (blockedSinceNs_ >= 0) {
            gopWaitUs_ += (selection.write->ptsNs - blockedSinceNs_) / 1000;
            blockedSinceNs_ = -1;
        }
    }
    if (!backlog_.admit(selection.write->ptsNs, presented(), writer.dequeuedSamples(), extraFrames_)) {
        ++backlogRejected_;
        ++dropped;
        return true;
    }
    renderer.capture(selection.write->image);
    frames_.submit();
    return true;
}

bool EncoderSurface::ensureThumbnailTarget() {
    if (thumbFbo_) return true;
    constexpr int kW = SegmentWriter::kThumbnailWidth;
    constexpr int kH = SegmentWriter::kThumbnailHeight;
    thumbTex_ = newTexture(GL_TEXTURE_2D);
    if (thumbTex_) {
        if (clientVersion_ >= 3) glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, kW, kH);
        else glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, kW, kH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glGenFramebuffers(1, &thumbFbo_);
        glBindFramebuffer(GL_FRAMEBUFFER, thumbFbo_);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, thumbTex_, 0);
        if (!thumbFbo_ || glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            if (thumbFbo_) glDeleteFramebuffers(1, &thumbFbo_);
            glDeleteTextures(1, &thumbTex_);
            thumbFbo_ = thumbTex_ = 0;
        }
    }
    if (thumbFbo_ && clientVersion_ >= 3 && !thumbPbo_) {
        glGenBuffers(1, &thumbPbo_);
    }
    if (!thumbFbo_) {
        while (glGetError() != GL_NO_ERROR) {}
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, width_, height_);
        return false;
    }
    return true;
}

void EncoderSurface::harvestThumbnail(SegmentWriter& writer, bool wait) {
    if (!thumbSync_) return;
    ScopedTrace trace("EVCamEncode::harvestThumbnail");
    const GLbitfield flags = wait ? GL_SYNC_FLUSH_COMMANDS_BIT : 0;
    const GLuint64 timeout = wait ? 200'000'000ULL : 0;
    const GLenum status = glClientWaitSync(thumbSync_, flags, timeout);
    if (!wait && status == GL_TIMEOUT_EXPIRED) return;
    glDeleteSync(std::exchange(thumbSync_, nullptr));
    if (status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, thumbPbo_);
        if (const auto* mapped = static_cast<const uint8_t*>(
                glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, SegmentWriter::kThumbnailBytes, GL_MAP_READ_BIT))) {
            storeFlippedRgba(writer, mapped);
            glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    } else if (wait && status == GL_TIMEOUT_EXPIRED) {
        logWarn("Thumbnail PBO readback timed out");
    }
    while (glGetError() != GL_NO_ERROR) {}
}

void EncoderSurface::startThumbnailReadback(SegmentWriter& writer, const CameraImages& images) {
    ScopedTrace trace("EVCamEncode::thumbnail");
    if (thumbSync_) harvestThumbnail(writer, true);
    if (!ensureThumbnailTarget()) return;
    constexpr int kW = SegmentWriter::kThumbnailWidth;
    constexpr int kH = SegmentWriter::kThumbnailHeight;
    glBindFramebuffer(GL_FRAMEBUFFER, thumbFbo_);
    glViewport(0, 0, kW, kH);
    scene_.render(images);
    watermark_.drawTime();
    glPixelStorei(GL_PACK_ALIGNMENT, 4);

    if (clientVersion_ >= 3 && thumbPbo_) {
        // Asynchronous DMA into GL_PIXEL_PACK_BUFFER: 0 ms GPU pipeline stall on Encode.
        glBindBuffer(GL_PIXEL_PACK_BUFFER, thumbPbo_);
        glBufferData(GL_PIXEL_PACK_BUFFER, SegmentWriter::kThumbnailBytes, nullptr, GL_STREAM_READ);
        glReadPixels(0, 0, kW, kH, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        const GLenum color = GL_COLOR_ATTACHMENT0;
        glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, &color);
        if (glGetError() == GL_NO_ERROR) {
            thumbSync_ = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        }
        while (glGetError() != GL_NO_ERROR) {}
    } else {
        const auto start = SwapTiming::Clock::now();
        thumbScratch_.resize(SegmentWriter::kThumbnailBytes);
        glReadPixels(0, 0, kW, kH, GL_RGBA, GL_UNSIGNED_BYTE, thumbScratch_.data());
        const int64_t elapsedUs = std::chrono::duration_cast<std::chrono::microseconds>(
            SwapTiming::Clock::now() - start).count();
        if (elapsedUs >= 20'000) {
            logWarn("Thumbnail sync glReadPixels slow: %" PRId64 " us", elapsedUs);
        }
        if (glGetError() == GL_NO_ERROR) storeFlippedRgba(writer, thumbScratch_.data());
        else while (glGetError() != GL_NO_ERROR) {}
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glViewport(0, 0, width_, height_);
}

bool EncoderSurface::finishFrame(Frames::Frame& frame) {
    bool ok = true;
    if (frame.image.readFence) {
        ScopedTrace fenceTrace("EVCamEncode::fenceWait");
        const auto waitStart = SwapTiming::Clock::now();
        auto fence = std::exchange(frame.image.readFence, {});
        ok = fence.clientWait(display_, 2'000'000'000ULL);
        const auto waitEnd = SwapTiming::Clock::now();
        const int64_t waitUs = std::chrono::duration_cast<std::chrono::microseconds>(
            waitEnd - waitStart).count();
        fenceMaxUs_ = std::max(fenceMaxUs_, waitUs);
        if (waitUs >= 30'000 && waitEnd >= nextSlowWarn_) {
            logWarn("Encode readFence wait slow: %" PRId64 " us", waitUs);
            nextSlowWarn_ = waitEnd + std::chrono::seconds(5);
        }
    }
    frame.image.clear(display_);
    if (pendingRelease_ == &frame) pendingRelease_ = nullptr;
    return ok;
}

bool EncoderSurface::present(SegmentWriter& writer, EGLSurface surface, Frames::Frame& frame) {
    ScopedTrace trace("EVCamEncode::present");
    const auto presentStart = SwapTiming::Clock::now();
    if (thumbSync_) harvestThumbnail(writer, false);
    auto& capture = frame.image;
    const auto& ext = EglExt::get();
    if (capture.lensRevision != appliedLensRevision_ && capture.lenses) {
        scene_.updateLenses(*capture.lenses);
        for (int i = 0; i < kCameraCount; ++i) images_[i].profile = (*capture.lenses)[i];
        appliedLensRevision_ = capture.lensRevision;
    }
    for (int i = 0; i < kCameraCount; ++i) {
        const bool online = (capture.enableMask & (1u << i)) != 0 && capture.frames[i] != nullptr;
        images_[i].online = online;
        if (!online) continue;
        const auto& hw = *capture.frames[i];
        if (boundFrameIds_[i] != hw.id) {
            if (hw.acquireSync != EGL_NO_SYNC_KHR) {
                if (!(eglWaitSyncSupported_ && ext.waitSyncKHR &&
                      ext.waitSyncKHR(display_, hw.acquireSync, 0) == EGL_TRUE) &&
                    ext.clientWaitSyncKHR) {
                    const auto waitStart = SwapTiming::Clock::now();
                    ext.clientWaitSyncKHR(display_, hw.acquireSync, 0, 2'000'000'000ULL);
                    const auto waitEnd = SwapTiming::Clock::now();
                    const int64_t waitUs = std::chrono::duration_cast<std::chrono::microseconds>(
                        waitEnd - waitStart).count();
                    ++cpuSyncWaits_;
                    if (waitUs >= 5'000 && waitEnd >= nextSlowWarn_) {
                        logWarn("Encode ISP fence CPU clientWait: slot=%d %" PRId64 " us", i, waitUs);
                        nextSlowWarn_ = waitEnd + std::chrono::seconds(5);
                    }
                }
            }
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTextures_[i]);
            ext.imageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, static_cast<GLeglImageOES>(hw.eglImage));
            if (!glOk("encoder glEGLImageTargetTexture2DOES")) return false;
            boundFrameIds_[i] = hw.id;
        }
    }
    scene_.render(images_);
    if (!watermark_.drawTime()) return false;
    if (writer.takeThumbnailRequest()) startThumbnailReadback(writer, images_);
    if (!ext.presentationTimeANDROID || !ext.presentationTimeANDROID(display_, surface, frame.ptsNs)) {
        return eglFailure("eglPresentationTimeANDROID");
    }
    auto read = GpuFence::create(display_, clientVersion_);
    if (!read) return false;
    glFlush();
    // Reclaim the previously sampled camera AImages before blocking on encoder BufferQueue backpressure.
    if (pendingRelease_ && !finishFrame(*pendingRelease_)) {
        read.destroy(display_);
        return false;
    }
    // BufferQueue backpressure belongs exclusively to this thread.
    const auto swapStart = SwapTiming::Clock::now();
    if (!eglSwapBuffers(display_, surface)) {
        eglFailure("eglSwapBuffers (encoder)");
        read.destroy(display_);
        return false;
    }
    const auto presentEnd = SwapTiming::Clock::now();
    const int64_t swapUs = std::chrono::duration_cast<std::chrono::microseconds>(presentEnd - swapStart).count();
    swapMaxUs_ = std::max(swapMaxUs_, swapUs);
    capture.readFence = read;
    pendingRelease_ = &frame;
    ++presented_;
    if (const auto report = presentTiming_.record(presentEnd, presentEnd - presentStart)) {
        const int64_t curSkipped = skipped_.load(std::memory_order_relaxed);
        const int64_t curGop = gopRejected_.load(std::memory_order_relaxed);
        const int64_t curBacklog = backlogRejected_.load(std::memory_order_relaxed);
        const int64_t dSkipped = curSkipped - lastReportedSkipped_;
        const int64_t dGop = curGop - lastReportedGopRej_;
        const int64_t dBacklog = curBacklog - lastReportedBacklogRej_;
        lastReportedSkipped_ = curSkipped;
        lastReportedGopRej_ = curGop;
        lastReportedBacklogRej_ = curBacklog;
        const bool degraded = dSkipped > 0 || dGop > 0 || dBacklog > 0 ||
                              report->p99Us >= 25'000 || fenceMaxUs_ >= 30'000;
        if (degraded) {
            logWarn("Encode perf: count=%u skipped=%" PRId64 " gopRej=%" PRId64 " backlogRej=%" PRId64
                    " presentP95Us=%" PRId64 " presentP99Us=%" PRId64 " presentMaxUs=%" PRId64
                    " swapMaxUs=%" PRId64 " fenceMaxUs=%" PRId64 " cpuSync=%" PRId64,
                    report->count, dSkipped, dGop, dBacklog, report->p95Us, report->p99Us, report->maxUs,
                    swapMaxUs_, fenceMaxUs_, cpuSyncWaits_);
        } else {
            logInfo("Encode perf: count=%u presentP95Us=%" PRId64 " presentP99Us=%" PRId64
                    " presentMaxUs=%" PRId64 " swapMaxUs=%" PRId64 " fenceMaxUs=%" PRId64,
                    report->count, report->p95Us, report->p99Us, report->maxUs, swapMaxUs_, fenceMaxUs_);
        }
        swapMaxUs_ = fenceMaxUs_ = cpuSyncWaits_ = 0;
    }
    return true;
}

void EncoderSurface::run(SegmentWriter& writer, WatermarkAtlas atlas, const std::function<void()>& resume) {
    pthread_setname_np(pthread_self(), "EVCamEncode");
    setpriority(PRIO_PROCESS, 0, -3);
    const EGLint attributes[] = {EGL_CONTEXT_CLIENT_VERSION, clientVersion_, EGL_NONE};
    EGLContext context = EGL_NO_CONTEXT;
    std::array<EGLSurface, 2> surfaces{EGL_NO_SURFACE, EGL_NO_SURFACE};
    bool current = false;
    {
        std::array<int32_t, 2> initialFormats{-1, -1};
        for (int i = 0; i < 2; ++i) {
            if (auto* window = writer.window(i)) initialFormats[i] = ANativeWindow_getFormat(window);
        }
        const int initialFormat = initialFormats[0];
        const EGLint renderableBit = clientVersion_ >= 3 ? 0x00000040 /* EGL_OPENGL_ES3_BIT_KHR */
                                                         : EGL_OPENGL_ES2_BIT;
        const EGLint filter[] = {
            EGL_RENDERABLE_TYPE, renderableBit,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RECORDABLE_ANDROID, EGL_TRUE,
            EGL_NONE,
        };
        std::vector<EGLConfig> rawConfigs;
        EGLint total = 0;
        if (eglChooseConfig(display_, filter, nullptr, 0, &total) && total > 0) {
            rawConfigs.resize(static_cast<std::size_t>(total));
            if (eglChooseConfig(display_, filter, rawConfigs.data(), total, &total) && total > 0) {
                rawConfigs.resize(static_cast<std::size_t>(total));
            } else {
                rawConfigs.clear();
            }
        }
        std::vector<EncoderConfigAttr> candidates;
        candidates.reserve(rawConfigs.size() + 1);
        bool hasShared = false;
        for (std::size_t i = 0; i < rawConfigs.size(); ++i) {
            const bool isShared = rawConfigs[i] == config_;
            hasShared |= isShared;
            candidates.push_back(describeConfig(display_, rawConfigs[i], static_cast<int>(i), isShared));
        }
        if (!hasShared) {
            rawConfigs.push_back(config_);
            candidates.push_back(describeConfig(display_, config_,
                                                static_cast<int>(rawConfigs.size() - 1), true));
        }
        rankEncoderConfigs(candidates, initialFormat);

        const char* failedOp = "eglChooseConfig (encoder)";
        EGLint lastEglErr = EGL_SUCCESS;
        for (const auto& candidate : candidates) {
            const EGLConfig cfg = rawConfigs[static_cast<std::size_t>(candidate.index)];
            context = eglCreateContext(display_, cfg, EGL_NO_CONTEXT, attributes);
            if (context == EGL_NO_CONTEXT) {
                failedOp = "eglCreateContext (encoder)";
                lastEglErr = eglGetError();
                continue;
            }
            bool surfacesOk = true;
            for (int i = 0; i < 2; ++i) {
                auto* window = writer.window(i);
                if (!window) break;
                surfaces[i] = eglCreateWindowSurface(display_, cfg, window, nullptr);
                if (surfaces[i] == EGL_NO_SURFACE) {
                    failedOp = "eglCreateWindowSurface (encoder)";
                    lastEglErr = eglGetError();
                    surfacesOk = false;
                    break;
                }
            }
            if (surfacesOk && surfaces[0] != EGL_NO_SURFACE) {
                if (eglMakeCurrent(display_, surfaces[0], surfaces[0], context)) {
                    current = true;
                    auto* primary = writer.window(0);
                    const int activeFormat = primary ? ANativeWindow_getFormat(primary) : -1;
                    const bool rgbaFallback = candidate.alpha > 0 || activeFormat == 1;
                    const int yuvCount = static_cast<int>(std::count_if(
                        candidates.begin(), candidates.end(),
                        [](const EncoderConfigAttr& c) { return c.colorBufferType == kEglYuvBufferExt; }));
                    if (rgbaFallback) {
                        logWarn("Encoder EGL config (RGBA fallback): tier=%d rgb=%d/%d/%d alpha=%d yuv=%d(avail=%d) "
                                "visual=0x%x(%s) windowFormat=0x%x(%s)->0x%x(%s)",
                                candidate.tier(initialFormat), candidate.red, candidate.green, candidate.blue,
                                candidate.alpha, candidate.colorBufferType == kEglYuvBufferExt ? 1 : 0, yuvCount,
                                candidate.visualId, windowFormatName(candidate.visualId),
                                initialFormat, windowFormatName(initialFormat),
                                activeFormat, windowFormatName(activeFormat));
                    } else {
                        logInfo("Encoder EGL config (native/YUV/RGBX): tier=%d rgb=%d/%d/%d alpha=%d yuv=%d(avail=%d) "
                                "visual=0x%x(%s) windowFormat=0x%x(%s)->0x%x(%s)",
                                candidate.tier(initialFormat), candidate.red, candidate.green, candidate.blue,
                                candidate.alpha, candidate.colorBufferType == kEglYuvBufferExt ? 1 : 0, yuvCount,
                                candidate.visualId, windowFormatName(candidate.visualId),
                                initialFormat, windowFormatName(initialFormat),
                                activeFormat, windowFormatName(activeFormat));
                    }
                    break;
                }
                failedOp = "eglMakeCurrent (encoder)";
                lastEglErr = eglGetError();
            }
            for (int i = 0; i < 2; ++i) {
                if (surfaces[i] != EGL_NO_SURFACE) {
                    eglDestroySurface(display_, surfaces[i]);
                    surfaces[i] = EGL_NO_SURFACE;
                }
                auto* window = writer.window(i);
                if (window && initialFormats[i] > 0 && ANativeWindow_getFormat(window) != initialFormats[i]) {
                    ANativeWindow_setBuffersGeometry(window, 0, 0, initialFormats[i]);
                }
            }
            eglDestroyContext(display_, context);
            context = EGL_NO_CONTEXT;
        }
        if (!current) setError("%s failed (EGL 0x%x)", failedOp, lastEglErr);
    }

    const bool started = current && initialize(atlas);
    atlas = {};  // Free CPU RGBA atlas bytes once uploaded to GL.
    if (!started) writer.fault().record(RecordingStage::Present, lastError());
    {
        std::scoped_lock lock(initMutex_);
        ready_ = started;
        failed_ = !started;
    }
    initialized_.notify_one();
    if (started) {
        int active = 0;
        const auto submit = [&](Frames::Frame& frame) {
            const int lane = writer.submitInput(frame.ptsNs);
            if (lane < 0) {
                // Neither lane can start the next independent GOP yet.
                frame.image.clear(display_);
                ++skipped_;
                return true;
            }
            if (lane != active) {
                if (!eglMakeCurrent(display_, surfaces[lane], surfaces[lane], context))
                    return eglFailure("eglMakeCurrent (GOP switch)");
                active = lane;
            }
            return present(writer, surfaces[lane], frame);
        };
        const auto finish = [this](Frames::Frame& frame) {
            return finishFrame(frame);
        };
        if (!frames_.consume(resume, submit, finish)) {
            writer.fault().record(RecordingStage::Present, lastError());
            failed_ = true;
            resume();
        }
        if (thumbSync_) harvestThumbnail(writer, true);
    }
    if (current) {
        glFinish();
    }
    clearBanks();
    if (current) {
        for (GLuint& tex : oesTextures_) {
            if (tex) glDeleteTextures(1, &tex);
            tex = 0;
        }
        if (thumbSync_) glDeleteSync(std::exchange(thumbSync_, nullptr));
        if (thumbPbo_) glDeleteBuffers(1, &thumbPbo_);
        if (thumbFbo_) glDeleteFramebuffers(1, &thumbFbo_);
        if (thumbTex_) glDeleteTextures(1, &thumbTex_);
        thumbPbo_ = thumbFbo_ = thumbTex_ = 0;
        watermark_.release();
        scene_.release();
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    for (const auto surface : surfaces) {
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display_, surface);
    }
    if (context != EGL_NO_CONTEXT) eglDestroyContext(display_, context);
    eglReleaseThread();
    {
        std::scoped_lock lock(initMutex_);
        finished_ = true;
    }
    initialized_.notify_one();
}

}  // namespace evcam
