#include "compositor.h"

#include "encoder_surface.h"
#include "log.h"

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

Compositor::Compositor(JavaVM* vm) : thread_(&Compositor::run, this, vm) {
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
    std::scoped_lock lock(mutex_);
    const bool wasIdle = !pending_.dirty;
    pending_.arrivalNs[slot] = nowNs();
    pending_.dirty |= 1u << slot;
    if (wasIdle && loop_) loop_->wake();
}

void Compositor::destroyInput(int slot) {
    // The producer was unsubscribed first. Never apply a queued signal to a
    // replacement SurfaceTexture, even if both commands beat the next draw.
    {
        std::scoped_lock lock(mutex_);
        pending_.dirty &= ~(1u << slot);
    }
    invoke([this, slot](Renderer& renderer) {
        renderer.destroyInput(slot);
        mosaic_.forget(slot);
        counters_.online &= ~(1u << slot);
        return true;
    }, true);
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

bool Compositor::startRecording(const RecordingConfig& config, WatermarkSource source, SegmentWriter::Finalized finalized) {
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
    if (!encoder || !encoder->start(*writer, source, resume)) {
        fault_->record(encoder ? RecordingStage::Present : RecordingStage::Capture, lastError());
        if (encoder) {
            encoder->stop();
            releaseInputs(*encoder);
        }
        writer->interrupt();
        writer->stop(2000);
        relayError(fault_->message());
        return false;
    }
    return invoke([this, &writer, &encoder, start](Renderer&) {
        writer_ = std::move(writer);
        encoder_ = std::move(encoder);
        startNs_ = start;
        counters_.requested = counters_.dropped = 0;
        counters_.recording = true;
        return true;
    });
}

void Compositor::releaseInputs(EncoderSurface& encoder) {
    invoke([&encoder](Renderer&) {
        encoder.releaseInputs();
        return true;
    });
}

std::string Compositor::recordingError() const {
    return fault_ ? fault_->message() : lastError();
}

std::unique_ptr<RetiringRecording> Compositor::detachRecording() {
    if (!writer_) return nullptr;
    auto retired = std::make_unique<RetiringRecording>();
    retired->stoppedNs = nowNs();
    // No further draw can borrow these pointers after this barrier, even if
    // the looper has already exited. A cancelled service still owns the joins.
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
    releaseInputs(*retired.encoder);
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

void Compositor::run(JavaVM* vm) {
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamRender"), nullptr};
    if (vm->AttachCurrentThread(&env, &args) != JNI_OK) {
        setError("Cannot attach EGL thread to the VM");
        std::scoped_lock lock(mutex_);
        commandError_ = lastError();
        initialized_ = true;
        wake_.notify_one();
        return;
    }
    pthread_setname_np(pthread_self(), "EVCamRender");
    setpriority(PRIO_PROCESS, 0, -4);  // Android THREAD_PRIORITY_DISPLAY
    {
        RenderLoop loop(env);
        Renderer renderer;
        const bool ready = loop.looper() && renderer.initialize();
        if (!loop.looper()) setError("Cannot initialize EGL input Looper");
        {
            std::scoped_lock lock(mutex_);
            if (ready) loop_ = &loop;
            else commandError_ = lastError();
            initialized_ = true;
            ready_ = ready;
            wake_.notify_one();
        }
        if (ready) {
            loop.run([this, &renderer] { return dispatch(renderer); });
            std::scoped_lock lock(mutex_);
            loop_ = nullptr;
            if (!stopping_) {
                setError("EGL input Looper exited unexpectedly");
                commandError_ = lastError();
                result_ = false;
                command_ = nullptr;
                wake_.notify_one();
            }
        }
    }
    vm->DetachCurrentThread();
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
    if (redraw || pending_.dirty || encoderReady_ || now >= inputDeadline_) {
        const Inputs inputs = pending_;
        pending_.dirty = 0;
        encoderReady_ = false;
        lock.unlock();
        draw(renderer, inputs, redraw, now);
        lock.lock();
        if (counters_.composite != published_.composite) lastPreview_ = now;
        published_ = counters_;
    }
    loop_->arm(inputDeadline_);
    return true;
}

void Compositor::draw(Renderer& renderer, const Inputs& inputs, bool redraw, Clock::time_point now) {
    MosaicClock::Captures captures{};
    unsigned online = 0, previews = 0;
    inputDeadline_ = Clock::time_point::max();
    for (int i = 0; i < kCameraCount; ++i) {
        const unsigned bit = 1u << i;
        if (inputs.dirty & bit) {
            captures[i] = renderer.latch(i, inputs.arrivalNs[i]);
            if (captures[i]) ++counters_.latched[i];
        }
        const bool expired = renderer.expireInput(i, now);
        if (expired) mosaic_.forget(i);
        const auto deadline = renderer.inputDeadline(i);
        inputDeadline_ = std::min(inputDeadline_, deadline);
        if (deadline != Clock::time_point::max()) online |= bit;
        if ((captures[i] || redraw || expired) && renderer.hasPreview(i)) previews |= bit;
    }
    const bool lost = (counters_.online & ~online) != 0;
    counters_.online = online;
    if (!online) mosaic_ = {};
    const auto captureNs = mosaic_.advance(captures);
    if (renderer.hasComposite() && (redraw || captureNs || lost) && renderer.renderComposite() &&
        (captureNs || !counters_.composite)) countPreview(now);

    if (counters_.recording && (writer_->failed() || encoder_->failed())) counters_.recording = false;
    if (counters_.recording && online) {
        std::optional<int64_t> input;
        if (captureNs && *captureNs >= startNs_) {
            input = *captureNs - startNs_;
            ++counters_.requested;
        }
        if (!encoder_->offer(renderer, input, *writer_, counters_.dropped)) {
            writer_->fault().record(RecordingStage::Capture, lastError());
            ++counters_.dropped;
            counters_.recording = false;
        }
    }
    // A slow auxiliary BufferQueue must not delay this tick's main surface
    // or its recording handoff. Each optional window has its own backoff.
    for (int i = 0; previews && i < kCameraCount; ++i) {
        if ((previews & (1u << i)) && renderer.renderPreview(i, redraw)) ++counters_.previews[i];
    }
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
