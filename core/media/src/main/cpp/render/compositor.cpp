#include "compositor.h"

#include "camera/camera_input.h"
#include "encoder_surface.h"
#include "diagnostics/log.h"
#include "diagnostics/trace.h"

#include <pthread.h>
#include <sys/resource.h>

#include <algorithm>
#include <cinttypes>
#include <utility>

namespace evcam {
using namespace std::chrono_literals;

Compositor::Compositor() : thread_(&Compositor::run, this) {
    std::unique_lock lock(mutex_);
    channel_.waitForStart(lock);
    if (!channel_.ready()) relayError(terminalError_);
}

Compositor::~Compositor() {
    if (auto retired = detachRecording()) {
        retired->joinEncoder();
        releaseEncoder(*retired);
        retired->finish(2000);
    }
    {
        std::scoped_lock lock(mutex_);
        channel_.stop();
        if (loop_) loop_->wake();
    }
    thread_.join();
}

bool Compositor::ready() const {
    std::scoped_lock lock(mutex_);
    return channel_.ready();
}

bool Compositor::invoke(const Command& command, bool redraw) {
    RenderChannel::Request request{command, redraw};
    std::unique_lock lock(mutex_);
    if (channel_.submit(lock, request, [this] { loop_->wake(); })) return true;
    relayError(request.error.empty() ? terminalError_ : request.error);
    return false;
}

bool Compositor::configure(const Scene& scene) {
    // The serial control caller owns preparation. Do not occupy the render
    // command slot or hold its mutex while calculating displacement maps.
    try {
        auto next = prepareLenses(scene, lenses_, supportsLut_);
        if (next == lenses_) return ready();
        if (!invoke([&next](Renderer& renderer) {
                renderer.configure(next);
                return true;
            }, true)) return false;
        lenses_ = std::move(next);
        return true;
    } catch (const std::exception& error) {
        setError("Cannot prepare lens correction: %s", error.what());
        return false;
    }
}

void Compositor::signal(const ImageReaderHandle& source) {
    const MonotonicNs arrival = Clock::now();
    const auto ticks = arrival.time_since_epoch().count();
    source.timing->reader.record(ticks, ticks);
    std::scoped_lock lock(mutex_);
    if (!channel_.ready() || source.compositor.load(std::memory_order_acquire) != this) return;
    if (!pending_.queue(source.slot, arrival)) {
        source.timing->merged.fetch_add(1, std::memory_order_relaxed);
        if (coalesceDeadline_ > Clock::time_point::min() &&
            arrival - pending_.firstNs[source.slot] >= ArrivalCoalescer::kMinPeriodNs) {
            coalesceDeadline_ = Clock::time_point::min();
            loop_->wake();
        }
        return;  // The first callback already scheduled this input.
    }
    const bool singlePreview = (published_.previewMask() & pending_.dirty) != 0;
    const auto coalesceWindowNs = singlePreview
        ? ArrivalCoalescer::kWindowNs
        : (published_.hasComposite() ? ArrivalCoalescer::kCompositeWindowNs : ArrivalCoalescer::kBackgroundWindowNs);
    const int leader = singlePreview ? -1 : publishedLeader_;
    if (const auto waitUntil = coalescer_.deadlineNs(
            pending_.dirty, published_.online, pending_.firstNs, arrival, coalesceWindowNs, leader)) {
        coalesceDeadline_ = *waitUntil;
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
            if (publishedLeader_ == slot) publishedLeader_ = -1;
            coalesceDeadline_ = Clock::time_point::min();
        }
        mosaic_.forget(slot);
        recordingClock_.forget(slot);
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
            if (publishedLeader_ == slot) publishedLeader_ = -1;
            coalesceDeadline_ = Clock::time_point::min();
        }
        mosaic_.forget(slot);
        recordingClock_.forget(slot);
        counters_.online &= ~(1u << slot);
        return true;
    }, true);
}

int64_t Compositor::inputTimestamp(int slot) {
    if (slot < 0 || slot >= kCameraCount) return 0;
    std::scoped_lock lock(mutex_);
    return renderer_ ? renderer_->inputTimestamp(slot).count() : 0;
}

Metrics Compositor::snapshot() {
    Metrics result;
    {
        std::scoped_lock lock(mutex_);
        static_cast<RenderSnapshot&>(result) = published_;
        if (!(result.readyOutputs & OutputMasks::compositeBit) || Clock::now() - lastPreview_ > 1s)
            result.fpsMilli = 0;
    }
    // Drain activity need not coincide with a render tick, especially after
    // the last input goes offline. Never take a storage lock on the EGL thread.
    if (writer_) {
        result.recording &= !writer_->failed() && !encoder_->failed();
        result.rendered = encoder_->presented();
        result.lateRejected = encoder_->skipped();
        result.ispRejected = encoder_->ispRejected();
        result.dropped += result.lateRejected + result.ispRejected;
        result.gopRejected = encoder_->gopRejected();
        result.backlogRejected = encoder_->backlogRejected();
        result.gopWaitUs = encoder_->gopWaitUs();
        result.writer = writer_->progress();
        if (result.writer.lastWrittenPtsUs >= 0) {
            // Compare the same capture clock. A silent camera must not accumulate lag.
            const auto lag = RecordingPtsUs{result.captureUs} - RecordingPtsUs{result.writer.lastWrittenPtsUs};
            result.writeLagMs = std::max<int64_t>(0, std::chrono::duration_cast<std::chrono::milliseconds>(lag).count());
        }
    }
    if (fault_) result.fault = fault_->stage();
    if (result.fault != RecordingStage::None) result.recording = false;
    return result;
}

void Compositor::requestBitrate(int bitrate) {
    if (writer_ && ready()) writer_->requestBitrate(bitrate);
}

void Compositor::configureNext(SegmentOptions options) {
    if (writer_ && ready()) writer_->configureNext(std::move(options));
}

bool Compositor::setComposite(ANativeWindow* window) {
    return invoke([this, window](Renderer& renderer) {
        const bool bound = renderer.outputs().hasComposite();
        if (!renderer.setComposite(window)) return false;
        if (bound == (window != nullptr)) return true;
        counters_.composite = counters_.fpsMilli = fpsFrames_ = 0;
        fpsStart_ = {};
        return true;
    }, window != nullptr);
}

RecordingStage Compositor::startRecording(const RecordingConfig& config, WatermarkAtlas atlas,
                                           SegmentWriter::Finalized finalized) {
    if (writer_) {
        setError("Already recording");
        return RecordingStage::Capture;
    }
    fault_ = std::make_shared<RecordingFault>(events_);
    const MonotonicNs start = Clock::now();
    // The encoder worker borrows the writer, including during startup unwind.
    std::unique_ptr<SegmentWriter> writer;
    std::unique_ptr<EncoderSurface> encoder;
    if (!invoke([&encoder, &config](Renderer& renderer) {
            encoder = renderer.prepareEncoder(config.width, config.height);
            return encoder != nullptr;
        })) {
        fault_->record(RecordingStage::Capture, lastError());
        return fault_->stage();
    }
    writer = SegmentWriter::start(config, std::move(finalized), fault_);
    if (!writer) return fault_->stage();
    const auto resume = [this] {
        std::scoped_lock lock(mutex_);
        if (!channel_.ready()) return;
        encoderReady_ = true;
        loop_->wake();
    };
    // EGL window creation, codec startup and all joins stay off the preview thread.
    const bool started = encoder->start(*writer, std::move(atlas), resume);
    const bool attached = started && invoke([this, &writer, &encoder, start](Renderer&) {
        writer_ = std::move(writer);
        encoder_ = std::move(encoder);
        recordingClock_ = RecordingClock(start);
        counters_.requested = counters_.dropped = 0;
        counters_.captureUs = 0;
        counters_.recording = true;
        return true;
    });
    if (!attached) {
        fault_->record(started ? RecordingStage::Capture : RecordingStage::Present, lastError());
        encoder.reset();
        writer->interrupt();
        writer->stop(2000);
        relayError(fault_->message());
        return fault_->stage();
    }
    const auto startupMs = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count();
    logInfo("Recording pipeline started: %dx%d hevc=%d dual=%d cbr=%d bitrate=%d hint=%d elapsed=%lldms",
            config.width, config.height, config.hevc ? 1 : 0, config.dual ? 1 : 0, config.cbr ? 1 : 0,
            config.bitrate, config.rateHint, static_cast<long long>(startupMs));
    return RecordingStage::None;
}

std::string Compositor::recordingError() const {
    return fault_ ? fault_->message() : lastError();
}

std::unique_ptr<RetiringRecording> Compositor::detachRecording() {
    if (!writer_) return nullptr;
    auto retired = std::make_unique<RetiringRecording>();
    retired->stoppedNs = monotonicNs();
    const auto detach = [this, &retired] {
        retired->encoder = std::move(encoder_);
        retired->writer = std::move(writer_);
    };
    // Once the channel is terminal, no draw can access the generation again.
    if (!invoke([this, &detach](Renderer&) {
            counters_.recording = false;
            detach();
            return true;
        })) detach();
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
    // Join completed the GPU drain. Release remaining AImages before EGL teardown.
    retired.encoder.reset();
}

RecordingStage RetiringRecording::finish(int64_t timeoutMs) {
    const auto producerMs = (monotonicNs() - stoppedNs) / 1'000'000;
    writer->stop(timeoutMs);
    const auto& fault = writer->fault();
    const auto progress = writer->progress();
    logInfo("Recording stop: producer=%lld ms total=%lld ms dequeued=%lld written=%lld sync=%lld us rotate=%lld us fault=%d %s",
            static_cast<long long>(producerMs), static_cast<long long>((monotonicNs() - stoppedNs) / 1'000'000),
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
    try {
        if (loop.ready() && renderer.initialize()) {
            {
                std::scoped_lock lock(mutex_);
                loop_ = &loop;
                renderer_ = &renderer;
                supportsLut_ = renderer.supportsLut();
                channel_.start();
            }
            while (loop.poll() && dispatch(renderer)) {}
        }
    } catch (const std::exception& error) {
        setError("Native render thread failed: %s", error.what());
    } catch (...) {
        setError("Unknown native render thread failure");
    }

    std::unique_lock lock(mutex_);
    loop_ = nullptr;
    renderer_ = nullptr;
    if (!channel_.stopping()) {
        terminalError_ = lastError();
        published_.terminate();
        events_->notify();
        if (writer_) writer_->fault().record(RecordingStage::Capture, terminalError_);
    }
    // The control owner closes only after joinEncoder and releaseEncoder.
    // Keep both EGL and the imported inputs alive while it runs those steps.
    channel_.retire(lock);
}

bool Compositor::dispatch(Renderer& renderer) {
    std::unique_lock lock(mutex_);
    if (channel_.stopping()) return false;
    bool redraw = false;
    if (const auto* request = channel_.pending()) {
        lock.unlock();
        const bool result = request->command(renderer);
        lock.lock();
        redraw = request->redraw && result;
        if (published_.update(counters_, renderer.outputs())) events_->notify();
        channel_.complete(result, result ? std::string{} : lastError());
    }
    const auto now = Clock::now();
    const bool readyInputs = pending_.dirty && (redraw || encoderReady_ || now >= coalesceDeadline_);
    if (redraw || readyInputs || encoderReady_ || now >= inputDeadline_) {
        const ArrivalBatch inputs = pending_;
        pending_.dirty = 0;
        coalesceDeadline_ = Clock::time_point::min();
        encoderReady_ = false;
        lock.unlock();
        const DrawOutcome outcome = draw(renderer, inputs, redraw, now);
        lock.lock();
        inputDeadline_ = outcome.nextInputDeadline;
        if (outcome.latchedMask) coalescer_.consumed(outcome.latchedMask, inputs.latestNs);
        for (int i = 0; outcome.expiredMask && i < kCameraCount; ++i) {
            if (outcome.expiredMask & (1u << i)) coalescer_.forget(i);
        }
        if (!counters_.online) coalescer_ = {};
        if (counters_.composite != published_.composite) lastPreview_ = now;
        if (published_.update(counters_, renderer.outputs())) events_->notify();
        publishedLeader_ = counters_.online ? mosaic_.leader() : -1;
    }
    const bool coalescing = pending_.dirty && coalesceDeadline_ > Clock::time_point::min();
    const auto nextWake = coalescing ? std::min(inputDeadline_, coalesceDeadline_) : inputDeadline_;
    loop_->arm(nextWake, coalescing);
    return true;
}

Compositor::DrawOutcome Compositor::draw(Renderer& renderer, const ArrivalBatch& inputs, bool redraw, Clock::time_point now) {
    ScopedTrace trace("EVCamRender::draw");
    const auto tickStart = Clock::now();
    DrawOutcome outcome;
    MosaicClock::Captures captures{};
    unsigned online = 0, previews = 0;
    const auto outputs = renderer.outputs();
    const unsigned previewMask = outputs.previewMask();
    for (int i = 0; i < kCameraCount; ++i) {
        const unsigned bit = 1u << i;
        if (inputs.dirty & bit) {
            captures[i] = renderer.latch(i, inputs.latestNs[i]);
            if (captures[i]) {
                ++counters_.latched[i];
                outcome.latchedMask |= bit;
            }
        }
        const bool expired = renderer.expireInput(i, now);
        if (expired) {
            mosaic_.forget(i);
            recordingClock_.forget(i);
            outcome.expiredMask |= bit;
        }
        const auto deadline = renderer.inputDeadline(i);
        outcome.nextInputDeadline = std::min(outcome.nextInputDeadline, deadline);
        if (deadline != Clock::time_point::max()) online |= bit;
        if ((captures[i] || redraw || expired) && (previewMask & bit)) previews |= bit;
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
    if (outcome.latchedMask) ++tickStats_.fresh;
    if (captureNs) ++tickStats_.mosaics;

    if (counters_.recording && (writer_->failed() || encoder_->failed())) counters_.recording = false;
    if (counters_.recording && online) {
        ScopedTrace offerTrace("EVCamRender::offer");
        std::optional<RecordingPtsNs> input;
        if (captureNs) {
            const int slot = mosaic_.leader();
            input = recordingClock_.advance(slot, renderer.inputTimestamp(slot), *captureNs);
        }
        if (input) {
            counters_.captureUs = recordingUs(*input).count();
            ++counters_.requested;
            ++tickStats_.requests;
        }
        const auto dropped = counters_.dropped;
        if (!encoder_->offer(renderer, input, *writer_, counters_.dropped)) {
            writer_->fault().record(RecordingStage::Capture, lastError());
            ++counters_.dropped;
            counters_.recording = false;
        }
        tickStats_.drops += counters_.dropped - dropped;
    }
    const auto beforeComposite = Clock::now();
    if (outputs.hasComposite() && (redraw || captureNs || lost) && renderer.renderComposite() &&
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
    const auto totalUs = elapsedUs(tickEnd - tickStart);
    const auto latchUs = elapsedUs(afterLatch - tickStart);
    const auto compositeUs = elapsedUs(afterComposite - beforeComposite);
    const auto previewUs = elapsedUs(tickEnd - afterComposite);
    auto& stats = tickStats_;
    stats.latchMaxUs = std::max(stats.latchMaxUs, latchUs);
    stats.offerMaxUs = std::max(stats.offerMaxUs, elapsedUs(beforeComposite - afterLatch));
    stats.compositeMaxUs = std::max(stats.compositeMaxUs, compositeUs);
    stats.previewMaxUs = std::max(stats.previewMaxUs, previewUs);
    if (const auto report = tickTiming_.record(tickEnd, tickEnd - tickStart)) {
        logInfo("Render perf ticks=%u freshBatches=%u mosaics=%u requests=%u offerDrop=%u "
                "tickP95Us=%" PRId64 " tickP99Us=%" PRId64 " maxUs=%" PRId64 " latchMaxUs=%" PRId64
                " offerMaxUs=%" PRId64 " compositeMaxUs=%" PRId64 " previewMaxUs=%" PRId64,
                report->count, stats.fresh, stats.mosaics, stats.requests, stats.drops,
                report->p95Us, report->p99Us, report->maxUs, stats.latchMaxUs, stats.offerMaxUs,
                stats.compositeMaxUs, stats.previewMaxUs);
        stats = {};
    }
    if (totalUs >= 33'000 && slowTickWarning_.admit(tickEnd)) {
        logWarn("Render tick slow: total=%lld us latch=%lld us composite=%lld us preview=%lld us dirty=0x%x online=0x%x",
                static_cast<long long>(totalUs), static_cast<long long>(latchUs),
                static_cast<long long>(compositeUs), static_cast<long long>(previewUs),
                inputs.dirty, online);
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
