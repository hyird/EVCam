#include "encoder_surface.h"

#include "diagnostics/log.h"
#include "diagnostics/trace.h"
#include "encoder_egl_context.h"
#include "recording/gop_order.h"
#include "recording/segment_writer.h"
#include "thumbnail_readback.h"

#include <pthread.h>
#include <sys/resource.h>

#include <algorithm>
#include <chrono>
#include <cinttypes>
#include <system_error>
#include <utility>

namespace evcam {
using Clock = TimingWindow::Clock;

EncoderSurface::EncoderSurface(EGLDisplay display, EGLConfig config, int clientVersion, int width, int height)
    : display_(display), config_(config), clientVersion_(clientVersion), width_(width), height_(height) {}

EncoderSurface::~EncoderSurface() {
    // A failed draw retains its images until producer detach and GPU drain.
    stop();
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
    nativeRelease_ = EglExt::get().canExportFence(hasExtension(extensions, "EGL_ANDROID_native_fence_sync"));
    logInfo("Encoder read fence: nativeRelease=%d", nativeRelease_);
    for (int i = 0; i < kCameraCount; ++i) {
        images_[i].texture = newTexture(GL_TEXTURE_EXTERNAL_OES);
        if (!images_[i].texture) return false;
        images_[i].lensSlot = i;
    }
    glViewport(0, 0, width_, height_);
    if (!glOk("initialize encoder OES pipeline")) return false;
    gpuTiming_.initialize("encoder");
    return true;
}

bool EncoderSurface::offer(const Renderer& renderer, std::optional<RecordingPtsNs> ptsNs, const SegmentWriter& writer,
                           int64_t& dropped) {
    const auto selection = frames_.select(ptsNs);
    if (selection.dropped) ++dropped;
    if (!selection.write) return true;
    // Reject before taking a camera reference or reserving a GOP timestamp.
    // Storage drops are not evidence against the chosen hardware encoder.
    if (writer.storageBackedUp()) {
        ++dropped;
        return true;
    }
    if (extraFrames_) {
        // Measure lost capture time, not time spent sleeping on Render (it never waits).
        if (!writer.canSubmit()) {
            if (blockedSinceNs_ < RecordingPtsNs{}) blockedSinceNs_ = selection.write->ptsNs;
            ++gopRejected_;
            ++dropped;
            return true;
        }
        if (blockedSinceNs_ >= RecordingPtsNs{}) {
            gopWaitUs_ += elapsedUs(selection.write->ptsNs - blockedSinceNs_);
            blockedSinceNs_ = RecordingPtsNs{-1};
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

bool EncoderSurface::prepareReadFence(CapturedInputs& capture, GpuFence& fallbackFence) {
    if (nativeRelease_) {
        ScopedTrace exportTrace("EVCamEncode::fenceExport");
        const auto start = Clock::now();
        ReadTargets targets{};
        for (int i = 0; i < kCameraCount; ++i) {
            if (capture.frames[i]) targets[i] = &capture.frames[i]->encoderRead;
        }
        const bool exported = exportReadFence(display_, targets, exportWarnings_);
        const auto end = Clock::now();
        exportMaxUs_ = std::max(exportMaxUs_, elapsedUs(end - start));
        if (exported) {
            ++asyncReads_;
            capture.clear(std::chrono::duration_cast<std::chrono::nanoseconds>(end.time_since_epoch()).count());
            return true;
        }
        ++exportFailures_;
    }
    // Retire any previous in-flight read before blocking on swap so at most one
    // draw holds camera buffers while TBDR rasterization overlaps BufferQueue swap.
    if (!drainDeferredRead()) return false;
    fallbackFence = GpuFence::create(display_, clientVersion_);
    if (!fallbackFence) return false;
    glFlush();
    return true;
}

bool EncoderSurface::waitReadFence(CapturedInputs& capture, GpuFence& fence) {
    ScopedTrace fenceTrace("EVCamEncode::fenceWait");
    ++syncReads_;
    const auto waitStart = Clock::now();
    const bool ok = fence.clientWait(2'000'000'000ULL);
    const auto waitEnd = Clock::now();
    const int64_t waitUs = elapsedUs(waitEnd - waitStart);
    fenceMaxUs_ = std::max(fenceMaxUs_, waitUs);
    if (waitUs >= 30'000 && slowWaitWarnings_.admit(waitEnd)) {
        logWarn("Encode readFence wait slow: %" PRId64 " us", waitUs);
    }
    if (!ok) return false;  // Keep the image until GPU drain and producer detach.
    capture.clear(std::chrono::duration_cast<std::chrono::nanoseconds>(waitEnd.time_since_epoch()).count());
    return true;
}

bool EncoderSurface::drainDeferredRead() {
    return deferredRead_.drain([this](CapturedInputs& capture, GpuFence& fence) {
        return waitReadFence(capture, fence);
    });
}

bool EncoderSurface::inputsReady(const CapturedInputs& capture) {
    for (int i = 0; i < kCameraCount; ++i) {
        const auto& hw = capture.frames[i];
        if (!hw || hw->id == boundFrameIds_[i] || hw->acquireSync.get() == EGL_NO_SYNC_KHR) continue;
        const auto result = waitForIsp(display_, hw->acquireSync.get(), eglWaitSyncSupported_, i, ispWarnings_);
        if (result != AcquireWait::Queued) ++cpuSyncWaits_;
        if (result == AcquireWait::Failed) return false;
    }
    return true;
}

bool EncoderSurface::present(EncoderEglContext& egl, ThumbnailReadback& thumbnail, Frames::Frame& frame) {
    ScopedTrace trace("EVCamEncode::present");
    const auto presentStart = Clock::now();
    thumbnail.poll();
    auto& capture = frame.image;
    const auto& ext = EglExt::get();
    if (capture.lensRevision != appliedLensRevision_ && capture.lenses) {
        scene_.updateLenses(*capture.lenses, kCameraCount);
        for (int i = 0; i < kCameraCount; ++i) images_[i].profile = capture.lenses->profiles[i];
        appliedLensRevision_ = capture.lensRevision;
    }
    for (int i = 0; i < kCameraCount; ++i) {
        const bool online = (capture.enableMask & (1u << i)) != 0 && capture.frames[i] != nullptr;
        images_[i].online = online;
        if (!online) continue;
        const auto& hw = *capture.frames[i];
        if (boundFrameIds_[i] != hw.id) {
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, images_[i].texture);
            ext.imageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, static_cast<GLeglImageOES>(hw.eglSlot->image));
            if (!hw.eglSlot->isVerified(EglImageSlot::kVerifiedEncoder)) {
                if (!glOk("encoder glEGLImageTargetTexture2DOES")) return false;
                hw.eglSlot->markVerified(EglImageSlot::kVerifiedEncoder);
            }
            boundFrameIds_[i] = hw.id;
        }
    }
    bool drawn = false;
    gpuTiming_.measure([&] {
        scene_.render(images_);
        drawn = watermark_.drawTime();
    });
    if (!drawn) return false;
    thumbnail.captureIfRequested(scene_, images_, watermark_);
    if (!egl.setPresentationTime(frame.ptsNs.count())) return false;
    GpuFence fallbackFence;
    if (!prepareReadFence(capture, fallbackFence)) return false;
    const auto swapStart = Clock::now();
    if (!egl.swap()) return false;
    const auto presentEnd = Clock::now();
    if (fallbackFence) {
        if (fallbackFence.ready()) {
            ++syncReads_;
            fallbackFence.reset();
            capture.clear(std::chrono::duration_cast<std::chrono::nanoseconds>(
                presentEnd.time_since_epoch()).count());
        } else {
            deferredRead_.stage(std::move(capture), std::move(fallbackFence));
        }
    }
    swapMaxUs_ = std::max(swapMaxUs_, elapsedUs(presentEnd - swapStart));
    ++presented_;
    if (const auto report = presentTiming_.record(presentEnd, presentEnd - presentStart)) reportTiming(*report);
    return true;
}

void EncoderSurface::reportTiming(const TimingWindow::Report& report) {
    const auto delta = [](const std::atomic<int64_t>& count, int64_t& previous) {
        const int64_t current = count.load(std::memory_order_relaxed);
        return current - std::exchange(previous, current);
    };
    const auto skipped = delta(skipped_, lastReportedSkipped_);
    const auto gop = delta(gopRejected_, lastReportedGopRej_);
    const auto backlog = delta(backlogRejected_, lastReportedBacklogRej_);
    const bool degraded = skipped > 0 || gop > 0 || backlog > 0 || exportFailures_ ||
                          report.p99Us >= 50'000 || fenceMaxUs_ >= 30'000;
    const auto log = degraded ? logWarn : logInfo;
    log("Encode perf: count=%u skipped=%" PRId64 " gopRej=%" PRId64 " backlogRej=%" PRId64
        " presentP95Us=%" PRId64 " presentP99Us=%" PRId64 " presentMaxUs=%" PRId64
        " swapMaxUs=%" PRId64 " fenceMaxUs=%" PRId64 " cpuSync=%" PRId64
        " readAsync=%u readSync=%u exportFail=%u exportMaxUs=%" PRId64,
        report.count, skipped, gop, backlog, report.p95Us, report.p99Us, report.maxUs,
        swapMaxUs_, fenceMaxUs_, cpuSyncWaits_, asyncReads_, syncReads_, exportFailures_, exportMaxUs_);
    swapMaxUs_ = fenceMaxUs_ = cpuSyncWaits_ = exportMaxUs_ = 0;
    asyncReads_ = syncReads_ = exportFailures_ = 0;
}

void EncoderSurface::consume(SegmentWriter& writer, EncoderEglContext& egl, const std::function<void()>& resume) {
    ThumbnailReadback thumbnail(writer, clientVersion_, width_, height_);
    const auto submit = [&](Frames::Frame& frame) {
        // Dropping after reserving a dual-codec timestamp would leave a hole in the GOP.
        if (!inputsReady(frame.image)) {
            frame.image.clear();
            ++ispRejected_;
            return true;
        }
        const int lane = writer.submitInput(frame.ptsNs.count());
        if (lane < 0) {
            frame.image.clear();
            ++skipped_;
            return true;
        }
        return egl.select(lane) && present(egl, thumbnail, frame);
    };
    if (!frames_.consume(resume, submit, [this] { return drainDeferredRead(); })) {
        writer.fault().record(RecordingStage::Present, lastError());
        failed_ = true;
        resume();
    }
}

void EncoderSurface::run(SegmentWriter& writer, WatermarkAtlas atlas, const std::function<void()>& resume) {
    pthread_setname_np(pthread_self(), "EVCamEncode");
    setpriority(PRIO_PROCESS, 0, -3);
    {
        EncoderEglContext egl(display_, config_, clientVersion_, {writer.window(0), writer.window(1)});
        const bool started = egl.current() && initialize(atlas);
        atlas = {};  // Free CPU RGBA atlas bytes once uploaded to GL.
        if (!started) writer.fault().record(RecordingStage::Present, lastError());
        {
            std::scoped_lock lock(initMutex_);
            ready_ = started;
            failed_ = !started;
        }
        initialized_.notify_one();
        if (started) consume(writer, egl, resume);
        if (egl.current()) {
            glFinish();
            deferredRead_.reset();
            for (auto& image : images_) {
                if (image.texture) glDeleteTextures(1, &image.texture);
            }
            gpuTiming_.release();
            watermark_.release();
            scene_.release();
        }
    }
    {
        std::scoped_lock lock(initMutex_);
        finished_ = true;
    }
    initialized_.notify_one();
}

}  // namespace evcam
