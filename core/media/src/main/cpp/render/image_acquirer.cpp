#include "image_acquirer.h"

#include "acquire_fence.h"
#include "camera/camera_input.h"
#include "diagnostics/log.h"
#include "diagnostics/pixel_format.h"
#include "gl.h"

#include <android/hardware_buffer.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>
#include <unistd.h>

#include <algorithm>
#include <bit>
#include <cerrno>
#include <cinttypes>
#include <type_traits>
#include <utility>

namespace evcam {
namespace {

using Clock = std::chrono::steady_clock;

void acquireError(WarningGate& warnings, int slot, const char* operation, int status) {
    if (!warnings.admit(Clock::now())) return;
    setError("Camera %d %s failed (status=%d/0x%x)", slot, operation, status, static_cast<unsigned>(status));
}

}  // namespace

// AImageReader returns two resources together. On every early exit (including
// allocation failure), return the image with its unconsumed producer fence.
struct ImageAcquirer::PendingImage {
    AImage* image = nullptr;
    int fenceFd = -1;
    media_status_t status;

    BufferTiming& buffers;
    const int64_t acquiredNs;

    explicit PendingImage(ImageReaderHandle& input)
        : status(AImageReader_acquireLatestImageAsync(input.reader, &image, &fenceFd)),
          buffers(input.timing->buffers), acquiredNs(monotonicNs()) {
        if (image) buffers.acquire();
    }
    PendingImage(const PendingImage&) = delete;
    PendingImage& operator=(const PendingImage&) = delete;
    ~PendingImage() {
        if (image) {
            AImage_deleteAsync(image, fenceFd);
            buffers.release(acquiredNs, monotonicNs(), 0, 0);
        } else if (fenceFd >= 0) close(fenceFd);
    }

    int releaseFence() { return std::exchange(fenceFd, -1); }

    AImage* releaseReadyImage() {
        // Either EGL owns the fence already, or we observed it signal on CPU.
        if (fenceFd >= 0) close(releaseFence());
        return std::exchange(image, nullptr);
    }
};

void HardwareImageCache::clear() {
    entries_.clear();
    importAttempts_ = 0;
    formatLogged_ = false;
}

bool HardwareImageCache::bind(EGLDisplay display, HardwareFrame& frame, GLuint texture, WarningGate& errors) {
    const int slot = frame.owner->slot;
    AHardwareBuffer* buffer = nullptr;
    if (const auto result = AImage_getHardwareBuffer(frame.image.get(), &buffer); result != AMEDIA_OK || !buffer) {
        acquireError(errors, slot, "AImage_getHardwareBuffer", result);
        return false;
    }
    if (!formatLogged_) {
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(buffer, &desc);
        formatLogged_ = true;
        logInfo("Camera %d AHardwareBuffer: %ux%u stride=%u layers=%u format=0x%x(%s) usage=0x%" PRIx64,
                slot, desc.width, desc.height, desc.stride, desc.layers,
                desc.format, pixelFormatName(desc.format), static_cast<uint64_t>(desc.usage));
    }
    const auto& ext = EglExt::get();
    const auto hits = entries_.hits();
    frame.eglSlot = entries_.findOrCreate(buffer, [&]() -> std::shared_ptr<EglImageSlot> {
        // Include failed imports when reporting churn, unlike successful cache fills.
        if (++importAttempts_ >= 16 && std::has_single_bit(importAttempts_)) {
            logWarn("Camera %d EGLImage cache churn: misses=%" PRIu64 " hits=%" PRIu64,
                    slot, importAttempts_, entries_.hits());
        }
        const EGLClientBuffer client = ext.getNativeClientBufferANDROID(buffer);
        if (!client) {
            acquireError(errors, slot, "eglGetNativeClientBufferANDROID", eglGetError());
            return nullptr;
        }
        constexpr EGLint kImageAttrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        // Keep ownership local until the shared slot allocation succeeds.
        const auto destroy = [display](EGLImageKHR image) { EglExt::get().destroyImageKHR(display, image); };
        std::unique_ptr<std::remove_pointer_t<EGLImageKHR>, decltype(destroy)> image(
            ext.createImageKHR(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client, kImageAttrs), destroy);
        if (!image) {
            acquireError(errors, slot, "eglCreateImageKHR", eglGetError());
            return nullptr;
        }
        auto entry = std::make_shared<EglImageSlot>(display, image.get());
        image.release();
        return entry;
    });
    if (!frame.eglSlot) return false;
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture);
    ext.imageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, static_cast<GLeglImageOES>(frame.eglSlot->image));
    return entries_.hits() != hits || glOk("glEGLImageTargetTexture2DOES");
}

ImageAcquirer::~ImageAcquirer() {
    if (input_) input_->disableListener();
}

void ImageAcquirer::bind(std::shared_ptr<ImageReaderHandle> input) {
    if (currentFrame_) currentFrame_->replacedNs = monotonicNs();
    currentFrame_.reset();
    if (input_ && input_ != input) {
        input_->disableListener();
        report(monotonicNs(), "detach");
    }
    cache_.clear();
    input_ = std::move(input);
    clock_ = {};
    health_ = {};
    lastSensorNs_.store(0, std::memory_order_release);
    fenceWarnings_ = {};
    acquireWarnings_ = {};
    lastLatchNs_ = 0;
    perf_ = {.startNs = input_ ? monotonicNs() : 0};
}

bool ImageAcquirer::detach(const ImageReaderHandle* expected) {
    if (expected && input_.get() != expected) return false;
    bind(nullptr);
    return true;
}

bool ImageAcquirer::synchronize(const ImageImportContext& context, PendingImage& pending, HardwareFrame& frame) {
    const int slot = input_->slot;
    const auto start = monotonicNs();
    const auto& ext = EglExt::get();
    if (!context.nativeFenceSupported || !ext.createSyncKHR || !ext.destroySyncKHR) {
        ++perf_.ispCpu;
        const int error = pollAcquireFence(pending.fenceFd, kAcquireTimeoutMs);
        perf_.ispMaxNs = std::max(perf_.ispMaxNs, monotonicNs() - start);
        if (error && fenceWarnings_.admit(Clock::now())) {
            logWarn("Camera %d dropping frame: ISP fence poll failed (%d)", slot, error);
        }
        return !error;
    }

    // Avoid allocating a sync and issuing two GPU waits for a signalled fence.
    const int error = pollAcquireFence(pending.fenceFd, 0);
    if (!error) {
        ++perf_.ispReady;
        return true;
    }
    if (error != ETIMEDOUT) {
        acquireError(acquireWarnings_, slot, "ISP fence probe", error);
        return false;
    }
    // EGL_ANDROID_native_fence_sync consumes the descriptor at the call, even
    // if creation fails. From here on the image guard must not touch that fd.
    const EGLint attrs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, pending.releaseFence(), EGL_NONE};
    const auto sync = ext.createSyncKHR(context.display, EGL_SYNC_NATIVE_FENCE_ANDROID, attrs);
    if (sync == EGL_NO_SYNC_KHR) {
        acquireError(acquireWarnings_, slot, "eglCreateSyncKHR (ISP fence)", eglGetError());
        return false;
    }
    frame.acquireSync.reset(context.display, sync);
    const auto result = waitForIsp(context.display, frame.acquireSync.get(), context.eglWaitSyncSupported,
                                   slot, fenceWarnings_);
    perf_.ispMaxNs = std::max(perf_.ispMaxNs, monotonicNs() - start);
    if (result == AcquireWait::Queued) ++perf_.ispQueued;
    else ++perf_.ispCpu;
    // Only a GPU-side wait needs repeating in the independent encoder context.
    if (result == AcquireWait::Ready) frame.acquireSync.reset();
    return result != AcquireWait::Failed;
}

std::optional<int64_t> ImageAcquirer::latch(ImageImportContext& context, GLuint texture, int64_t arrivalNs) {
    if (!input_) return std::nullopt;
    ++perf_.attempts;
    const int64_t start = monotonicNs();
    perf_.queueMaxNs = std::max(perf_.queueMaxNs, start - arrivalNs);
    PendingImage pending(*input_);
    perf_.acquireMaxNs = std::max(perf_.acquireMaxNs, pending.acquiredNs - start);
    if (pending.status == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) {
        ++perf_.empty;
        return std::nullopt;
    }
    if (pending.status != AMEDIA_OK || !pending.image) {
        ++perf_.acquireErrors;
        acquireError(acquireWarnings_, input_->slot, "acquireLatestImageAsync", pending.status);
        return std::nullopt;
    }

    // Metadata is available before pixel readiness. Reject duplicates without
    // allocating a HardwareFrame, queuing waits or replacing the current image.
    int64_t sensorNs = 0;
    if (const auto result = AImage_getTimestamp(pending.image, &sensorNs); result != AMEDIA_OK) {
        acquireError(acquireWarnings_, input_->slot, "AImage_getTimestamp", result);
        return std::nullopt;
    }
    if (lastLatchNs_ && sensorNs == lastSensorNs_.load(std::memory_order_relaxed)) {
        ++perf_.duplicate;
        return std::nullopt;
    }
    auto frame = std::make_shared<HardwareFrame>();
    frame->id = context.nextFrameId++;
    if (pending.fenceFd >= 0 && !synchronize(context, pending, *frame)) {
        ++perf_.ispDrop;
        return std::nullopt;
    }
    frame->owner = input_;
    frame->acquiredNs = pending.acquiredNs;
    frame->image.reset(pending.releaseReadyImage());
    const int64_t importStart = monotonicNs();
    if (!cache_.bind(context.display, *frame, texture, acquireWarnings_)) return std::nullopt;

    if (currentFrame_) currentFrame_->replacedNs = monotonicNs();
    currentFrame_ = std::move(frame);
    const auto timestamp = clock_.latch(sensorNs, arrivalNs);
    if (timestamp) {
        ++perf_.latched;
        lastLatchNs_ = monotonicNs();
        perf_.importMaxNs = std::max(perf_.importMaxNs, lastLatchNs_ - importStart);
        // Sensor clocks need not match CLOCK_MONOTONIC. Only measure excess
        // delivery delay above FrameClock's estimated baseline.
        perf_.jitterMaxNs = std::max(perf_.jitterMaxNs, arrivalNs - *timestamp);
        lastSensorNs_.store(sensorNs, std::memory_order_release);
        health_.received(InputHealth::Time(std::chrono::nanoseconds(arrivalNs)));
    }
    return timestamp;
}

bool ImageAcquirer::expire(InputHealth::Time now) {
    if (!input_) return false;
    const bool expired = health_.expire(now);
    if (expired && currentFrame_) {
        currentFrame_->replacedNs = monotonicNs();
        currentFrame_.reset();
    }
    const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(now.time_since_epoch()).count();
    if (expired || ns - perf_.startNs >= 10'000'000'000) {
        report(monotonicNs(), expired ? "expired" : "sample");
    }
    return expired;
}

void ImageAcquirer::report(int64_t nowNs, const char* reason) {
    const int slot = input_->slot;
    auto& timing = *input_->timing;
    const auto hal = timing.sensor.take(nowNs);
    const auto reader = timing.reader.take(nowNs);
    const auto buffers = timing.buffers.take();
    const auto failed = timing.failures.exchange(0, std::memory_order_relaxed);
    const auto lost = timing.lost.exchange(0, std::memory_order_relaxed);
    const auto merged = timing.merged.exchange(0, std::memory_order_relaxed);
    const auto other = perf_.attempts - perf_.latched - perf_.empty - perf_.duplicate - perf_.acquireErrors - perf_.ispDrop;
    logInfo("Input perf slot=%d id=%s %s windowMs=%" PRId64 " hal=%u sensorGapMaxUs=%" PRId64
            " fail=%u lost=%u cb=%u cbGapMaxUs=%" PRId64 " merged=%u latch=%u empty=%u dup=%u acqErr=%u "
            "otherDrop=%u ageMs(hal/cb/latch)=%" PRId64 "/%" PRId64 "/%" PRId64
            " jitterMaxUs=%" PRId64 " queueMaxUs=%" PRId64 " acquireMaxUs=%" PRId64
            " ispReady=%u ispGpu=%u ispCpu=%u ispDrop=%u ispSubmitMaxUs=%" PRId64 " importMaxUs=%" PRId64
            " held=%u peakHeld=%u returned=%u reads=%u readMaxUs=%" PRId64 " holdMaxUs=%" PRId64
            " encoderTailMaxUs=%" PRId64,
            slot, input_->cameraId.empty() ? "synthetic" : input_->cameraId.c_str(), reason,
            (nowNs - perf_.startNs) / 1'000'000, hal.count, hal.maxGapUs, failed, lost,
            reader.count, reader.maxGapUs, merged, perf_.latched, perf_.empty, perf_.duplicate, perf_.acquireErrors,
            other, hal.ageMs, reader.ageMs, ageMs(nowNs, lastLatchNs_), perf_.jitterMaxNs / 1000,
            perf_.queueMaxNs / 1000, perf_.acquireMaxNs / 1000, perf_.ispReady, perf_.ispQueued, perf_.ispCpu, perf_.ispDrop,
            perf_.ispMaxNs / 1000, perf_.importMaxNs / 1000,
            buffers.held, buffers.peak, buffers.returned, buffers.reads, buffers.readMaxUs,
            buffers.holdMaxUs, buffers.encoderTailMaxUs);
    perf_ = {.startNs = nowNs};
}

}  // namespace evcam
