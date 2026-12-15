#include "compositor.h"

#include "camera/camera_input.h"
#include "encoder_surface.h"
#include "log.h"
#include "trace.h"

#include <pthread.h>
#include <sys/resource.h>

#include <algorithm>
#include <utility>

namespace evcam {
using namespace std::chrono_literals;
namespace {

int64_t nowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

Compositor::Compositor() : thread_(&Compositor::run, this) {
    std::unique_lock lock(mutex_);
    wake_.wait(lock, [this] { return initialized_; });
    if (!ready_) relayError(commandError_);
}

Compositor::~Compositor() {
    if (auto retired = detachRecording()) {
        retired->joinEncoder();
        releaseEncoder(*retired);
        retired->finish(2000);
    }
    {
        std::scoped_lock lock(mutex_);
        stopping_ = true;
        if (loop_) loop_->wake();
    }
    thread_.join();
}

bool Compositor::invoke(const Command& command, bool redraw) {
    // Serialize concurrent callers (e.g., parallel camera slot open/close) so command_ is never overwritten.
    std::scoped_lock invokeLock(invokeMutex_);
    std::unique_lock lock(mutex_);
    if (!loop_) {
        relayError(commandError_);
        return false;
    }
    command_ = &command;
    commandRedraw_ = redraw;
    loop_->wake();
    // The caller may be lending an ANativeWindow or a stack reference.
    wake_.wait(lock, [this] { return command_ == nullptr; });
    if (!result_) relayError(commandError_);
    return result_;
}

void Compositor::signal(int slot) {
    if (slot < 0 || slot >= kCameraCount) return;
    std::scoped_lock lock(mutex_);
    if (stopping_ || !loop_) return;
    const unsigned bit = 1u << slot;
    const int64_t arrival = nowNs();
    if (!(pending_.dirty & bit)) pending_.arrivalNs[slot] = arrival;
    pending_.dirty |= bit;
    if (const auto waitUntil = coalescer_.deadlineNs(
            pending_.dirty, published_.online, pending_.arrivalNs, arrival)) {
        coalesceDeadline_ = Clock::time_point(std::chrono::nanoseconds(*waitUntil));
        loop_->arm(std::min(inputDeadline_, coalesceDeadline_), true);
        return;
    }
    coalesceDeadline_ = Clock::time_point::min();
    loop_->wake();
}

bool Compositor::bindInput(int slot, std::shared_ptr<ImageReaderHandle> input) {
    if (slot < 0 || slot >= kCameraCount) return false;
    return invoke([this, slot, input = std::move(input)](Renderer& renderer) mutable {
        if (!renderer.bindInput(slot, std::move(input))) return false;
        {
            std::scoped_lock lock(mutex_);
            pending_.dirty &= ~(1u << slot);
            coalescer_.forget(slot);
            coalesceDeadline_ = Clock::time_point::min();
        }
        mosaic_.forget(slot);
        counters_.online &= ~(1u << slot);
        return true;
    });
}

void Compositor::destroyInput(int slot, const ImageReaderHandle* expected) {
    if (slot < 0 || slot >= kCameraCount) return;
    invoke([this, slot, expected](Renderer& renderer) {
        if (!renderer.destroyInput(slot, expected)) return true;
        {
            std::scoped_lock lock(mutex_);
            pending_.dirty &= ~(1u << slot);
            coalescer_.forget(slot);
            coalesceDeadline_ = Clock::time_point::min();
        }
        mosaic_.forget(slot);
        counters_.online &= ~(1u << slot);
        return true;
    }, true);
}

int64_t Compositor::inputTimestamp(int slot) {
    if (slot < 0 || slot >= kCameraCount) return 0;
    std::scoped_lock lock(mutex_);
    return renderer_ ? renderer_->inputTimestamp(slot) : 0;
}

Metrics Compositor::snapshot() {
    Metrics result;
    {
        std::scoped_lock lock(mutex_);
        static_cast<RenderCounters&>(result) = published_;
        if (Clock::now() - lastPreview_ > 1s) result.fpsMilli = 0;
    }
    // Drain activity need not coincide with a render tick, especially after
    // the last input goes offline. Never take a storage lock on the EGL thread.
    if (writer_) {
        result.recording &= !writer_->failed() && !encoder_->failed();
        result.rendered = encoder_->presented();
        result.lateRejected = encoder_->skipped();
        result.dropped += result.lateRejected;
        result.gopRejected = encoder_->gopRejected();
        result.backlogRejected = encoder_->backlogRejected();
        result.gopWaitUs = encoder_->gopWaitUs();
        result.writer = writer_->progress();
        if (result.writer.lastWrittenPtsUs >= 0) {
            // Compare the same capture clock. A silent camera must not accumulate lag.
            result.writeLagMs = std::max<int64_t>(0, result.captureUs - result.writer.lastWrittenPtsUs) / 1000;
        }
    }
    if (fault_) result.fault = fault_->stage();
    return result;
}

void Compositor::requestBitrate(int bitrate) {
    if (writer_) writer_->requestBitrate(bitrate);
}

void Compositor::configureNext(SegmentOptions options) {
    if (writer_) writer_->configureNext(std::move(options));
}

bool Compositor::usingDirectory(const std::string& directory) const {
    return writer_ && writer_->usingDirectory(directory);
}

bool Compositor::setComposite(ANativeWindow* window) {
    return invoke([this, window](Renderer& renderer) {
        if (!renderer.setComposite(window)) return false;
        counters_.composite = counters_.fpsMilli = fpsFrames_ = 0;
        fpsStart_ = {};
        return true;
    }, window != nullptr);
}

bool Compositor::startRecording(const RecordingConfig& config, WatermarkAtlas atlas,
                                SegmentWriter::Finalized finalized) {
    if (writer_) {
        setError("Already recording");
        return false;
    }
    fault_ = std::make_shared<RecordingFault>();
    const auto start = nowNs();
    auto writer = SegmentWriter::start(config, std::move(finalized), fault_);
    if (!writer) return false;

    std::unique_ptr<EncoderSurface> encoder;
    invoke([&encoder, &config](Renderer& renderer) {
        encoder = renderer.prepareEncoder(config.width, config.height);
        return encoder != nullptr;
    });
    const auto resume = [this] {
        std::scoped_lock lock(mutex_);
        encoderReady_ = true;
        if (loop_) loop_->wake();
    };
    // EGL window creation, codec startup and all joins stay off the preview thread.
    if (!encoder || !encoder->start(*writer, std::move(atlas), resume)) {
        fault_->record(encoder ? RecordingStage::Present : RecordingStage::Capture, lastError());
        if (encoder) encoder->stop();
        writer->interrupt();
        writer->stop(2000);
        relayError(fault_->message());
        return false;
    }
    const bool attached = invoke([this, &writer, &encoder, start](Renderer&) {
        writer_ = std::move(writer);
        encoder_ = std::move(encoder);
        startNs_ = start;
        counters_.requested = counters_.dropped = 0;
        counters_.captureUs = 0;
        counters_.recording = true;
        return true;
    });
    if (attached) {
        const auto startupMs = (nowNs() - start) / 1'000'000;
        logInfo("Recording pipeline started: %dx%d hevc=%d dual=%d bitrate=%d hint=%d elapsed=%lldms",
                config.width, config.height, config.hevc ? 1 : 0, config.dual ? 1 : 0,
                config.bitrate, config.rateHint, static_cast<long long>(startupMs));
    }
    return attached;
}

std::string Compositor::recordingError() const {
    return fault_ ? fault_->message() : lastError();
}

std::unique_ptr<RetiringRecording> Compositor::detachRecording() {
    if (!writer_) return nullptr;
    auto retired = std::make_unique<RetiringRecording>();
    retired->stoppedNs = nowNs();
    const auto detach = [this, &retired] {
        counters_.recording = false;
        retired->encoder = std::move(encoder_);
        retired->writer = std::move(writer_);
    };
    if (!invoke([&detach](Renderer&) { detach(); return true; })) detach();
    return retired;
}

RetiringRecording::~RetiringRecording() = default;

void RetiringRecording::joinEncoder() {
    encoder->stop([this] {
        writer->fault().record(RecordingStage::Present, lastError());
        writer->interrupt();
    });
}

void Compositor::releaseEncoder(RetiringRecording& retired) {
    // EncoderSurface::run already cleared all banks and OES textures before exit.
    retired.encoder.reset();
}

RecordingStage RetiringRecording::finish(int64_t timeoutMs) {
    const auto producerMs = (nowNs() - stoppedNs) / 1'000'000;
    writer->stop(timeoutMs);
    const auto& fault = writer->fault();
    const auto progress = writer->progress();
    logInfo("Recording stop: producer=%lld ms total=%lld ms dequeued=%lld written=%lld sync=%lld us rotate=%lld us fault=%d %s",
            static_cast<long long>(producerMs), static_cast<long long>((nowNs() - stoppedNs) / 1'000'000),
            static_cast<long long>(progress.dequeued), static_cast<long long>(progress.written),
            static_cast<long long>(progress.syncUs), static_cast<long long>(progress.rotationUs),
            static_cast<int>(fault.stage()), fault.message().c_str());
    return fault.stage();
}

void Compositor::run() {
    pthread_setname_np(pthread_self(), "EVCamRender");
    setpriority(PRIO_PROCESS, 0, -4);  // Android THREAD_PRIORITY_DISPLAY
    RenderLoop loop;
    Renderer renderer;
    const bool ready = loop.ready() && renderer.initialize();
    if (!loop.ready()) setError("Cannot initialize native EGL RenderLoop");
    {
        std::scoped_lock lock(mutex_);
        if (ready) {
            loop_ = &loop;
            renderer_ = &renderer;
        } else {
            commandError_ = lastError();
        }
        initialized_ = true;
        ready_ = ready;
        wake_.notify_one();
    }
    if (ready) {
        loop.run([this, &renderer] { return dispatch(renderer); });
        std::scoped_lock lock(mutex_);
        loop_ = nullptr;
        renderer_ = nullptr;
        if (!stopping_) {
            setError("Native EGL RenderLoop exited unexpectedly");
            commandError_ = lastError();
            result_ = false;
            command_ = nullptr;
            wake_.notify_all();
        }
    }
}

bool Compositor::dispatch(Renderer& renderer) {
    std::unique_lock lock(mutex_);
    if (stopping_) return false;
    bool redraw = false;
    if (const auto* command = command_) {
        lock.unlock();
        const bool result = (*command)(renderer);
        lock.lock();
        command_ = nullptr;
        result_ = result;
        if (!result) commandError_ = lastError();
        redraw = commandRedraw_ && result;
        published_ = counters_;
        wake_.notify_one();
    }
    const auto now = Clock::now();
    const bool readyInputs = pending_.dirty && (redraw || encoderReady_ || now >= coalesceDeadline_);
    if (redraw || readyInputs || encoderReady_ || now >= inputDeadline_) {
        const Inputs inputs = pending_;
        pending_.dirty = 0;
        coalesceDeadline_ = Clock::time_point::min();
        encoderReady_ = false;
        lock.unlock();
        const DrawOutcome outcome = draw(renderer, inputs, redraw, now);
        lock.lock();
        inputDeadline_ = outcome.nextInputDeadline;
        if (outcome.latchedMask) coalescer_.consumed(outcome.latchedMask, inputs.arrivalNs);
        for (int i = 0; outcome.expiredMask && i < kCameraCount; ++i) {
            if (outcome.expiredMask & (1u << i)) coalescer_.forget(i);
        }
        if (!counters_.online) coalescer_ = {};
        if (counters_.composite != published_.composite) lastPreview_ = now;
        published_ = counters_;
    }
    const bool coalescing = pending_.dirty && coalesceDeadline_ > Clock::time_point::min();
    const auto nextWake = coalescing ? std::min(inputDeadline_, coalesceDeadline_) : inputDeadline_;
    loop_->arm(nextWake, coalescing);
    return true;
}

Compositor::DrawOutcome Compositor::draw(Renderer& renderer, const Inputs& inputs, bool redraw, Clock::time_point now) {
    ScopedTrace trace("EVCamRender::draw");
    const auto tickStart = Clock::now();
    DrawOutcome outcome;
    MosaicClock::Captures captures{};
    unsigned online = 0, previews = 0;
    for (int i = 0; i < kCameraCount; ++i) {
        const unsigned bit = 1u << i;
        if (inputs.dirty & bit) {
            captures[i] = renderer.latch(i, inputs.arrivalNs[i]);
            if (captures[i]) {
                ++counters_.latched[i];
                outcome.latchedMask |= bit;
            }
        }
        const bool expired = renderer.expireInput(i, now);
        if (expired) {
            mosaic_.forget(i);
            outcome.expiredMask |= bit;
        }
        const auto deadline = renderer.inputDeadline(i);
        outcome.nextInputDeadline = std::min(outcome.nextInputDeadline, deadline);
        if (deadline != Clock::time_point::max()) online |= bit;
        if ((captures[i] || redraw || expired) && renderer.hasPreview(i)) previews |= bit;
    }
    const auto afterLatch = Clock::now();
    const unsigned previousOnline = counters_.online;
    const bool lost = (previousOnline & ~online) != 0;
    if (online != previousOnline) {
        if (lost) {
            logWarn("Camera online mask changed: 0x%x->0x%x expired=0x%x",
                    previousOnline, online, outcome.expiredMask);
        } else {
            logInfo("Camera online mask changed: 0x%x->0x%x", previousOnline, online);
        }
    }
    counters_.online = online;
    if (!online) mosaic_ = {};
    const auto captureNs = mosaic_.advance(captures);

    if (counters_.recording && (writer_->failed() || encoder_->failed())) counters_.recording = false;
    if (counters_.recording && online) {
        ScopedTrace offerTrace("EVCamRender::offer");
        std::optional<int64_t> input;
        if (captureNs && *captureNs >= startNs_) {
            input = *captureNs - startNs_;
            counters_.captureUs = *input / 1000;
            ++counters_.requested;
        }
        if (!encoder_->offer(renderer, input, *writer_, counters_.dropped)) {
            writer_->fault().record(RecordingStage::Capture, lastError());
            ++counters_.dropped;
            counters_.recording = false;
        }
    }
    const auto beforeComposite = Clock::now();
    if (renderer.hasComposite() && (redraw || captureNs || lost) && renderer.renderComposite() &&
        (captureNs || !counters_.composite)) {
        countPreview(now);
    }
    const auto afterComposite = Clock::now();
    // A slow auxiliary BufferQueue must not delay this tick's main surface
    // or its recording handoff. Each optional window has its own backoff.
    for (int i = 0; previews && i < kCameraCount; ++i) {
        if ((previews & (1u << i)) && renderer.renderPreview(i, redraw)) ++counters_.previews[i];
    }
    const auto tickEnd = Clock::now();
    const auto totalUs = std::chrono::duration_cast<std::chrono::microseconds>(tickEnd - tickStart).count();
    if (totalUs >= 33'000 && tickEnd >= nextSlowTickWarn_) {
        const auto latchUs = std::chrono::duration_cast<std::chrono::microseconds>(afterLatch - tickStart).count();
        const auto compositeUs = std::chrono::duration_cast<std::chrono::microseconds>(afterComposite - beforeComposite).count();
        const auto previewUs = std::chrono::duration_cast<std::chrono::microseconds>(tickEnd - afterComposite).count();
        logWarn("Render tick slow: total=%lld us latch=%lld us composite=%lld us preview=%lld us dirty=0x%x online=0x%x",
                static_cast<long long>(totalUs), static_cast<long long>(latchUs),
                static_cast<long long>(compositeUs), static_cast<long long>(previewUs),
                inputs.dirty, online);
        nextSlowTickWarn_ = tickEnd + 5s;
    }
    return outcome;
}

void Compositor::countPreview(Clock::time_point now) {
    ++counters_.composite;
    if (fpsStart_ == Clock::time_point{}) {
        fpsStart_ = now;
        return;
    }
    ++fpsFrames_;
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - fpsStart_).count();
    if (ms >= 500) {
        counters_.fpsMilli = fpsFrames_ * 1'000'000 / ms;
        fpsStart_ = now;
        fpsFrames_ = 0;
    }
}

}  // namespace evcam
