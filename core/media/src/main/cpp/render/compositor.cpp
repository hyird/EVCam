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
}

Compositor::~Compositor() {
    if (writer_) stopRecording(2000);
    {
        std::scoped_lock lock(mutex_);
        stopping_ = true;
        if (loop_) loop_->wake();
    }
    thread_.join();
}

bool Compositor::invoke(const Command& command, bool redraw) {
    std::unique_lock lock(mutex_);
    if (!loop_) return false;
    command_ = &command;
    commandRedraw_ = redraw;
    loop_->wake();
    // The caller may be lending an ANativeWindow or a stack reference.
    wake_.wait(lock, [this] { return command_ == nullptr; });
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
        counters_.online &= ~(1u << slot);
        return true;
    }, true);
}

Metrics Compositor::snapshot() {
    Metrics result;
    {
        std::scoped_lock lock(mutex_);
        result = published_;
        if (Clock::now() - lastPreview_ > 1s) result.fpsMilli = 0;
    }
    // Drain activity need not coincide with a render tick, especially after
    // the last input goes offline. Never take a storage lock on the EGL thread.
    result.storageFailed = storageFailed_;
    if (writer_) {
        result.recording &= !writer_->failed() && !encoder_->failed();
        result.rendered = encoder_->presented();
        result.encoded = writer_->encodedSamples();
        result.segment = writer_->segmentIndex();
        result.bytes = writer_->bytesWritten();
        result.bitrate = writer_->bitrate();
        result.locked = writer_->locked();
        result.storageFailed = writer_->storageFailed();
    }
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

bool Compositor::lockRecording() {
    return writer_ && writer_->lockCurrent();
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
    storageFailed_ = false;
    const auto start = nowNs();
    auto writer = SegmentWriter::start(config, std::move(finalized), storageFailed_);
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
    if (!encoder || !encoder->start(writer->window(), source, resume)) {
        const auto error = lastError();
        if (encoder) {
            encoder->stop();
            releaseInputs(*encoder);
        }
        writer->stop(2000);
        setError("%s", error.c_str());
        return false;
    }
    return invoke([this, &writer, &encoder, start](Renderer&) {
        writer_ = std::move(writer);
        encoder_ = std::move(encoder);
        startNs_ = start;
        counters_.requested = counters_.rendered = counters_.dropped = 0;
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

bool Compositor::stopRecording(int64_t timeoutMs) {
    std::unique_ptr<EncoderSurface> encoder;
    std::unique_ptr<SegmentWriter> writer;
    invoke([this, &encoder, &writer](Renderer&) {
        counters_.recording = false;
        encoder = std::move(encoder_);
        writer = std::move(writer_);
        return true;
    });
    if (!encoder) return true;
    const bool presented = encoder->stop([&writer] { writer->interrupt(); });
    releaseInputs(*encoder);
    const bool finalized = writer->stop(timeoutMs);
    storageFailed_ = writer->storageFailed();
    return finalized && presented;
}

void Compositor::run(JavaVM* vm) {
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("EVCamRender"), nullptr};
    if (vm->AttachCurrentThread(&env, &args) != JNI_OK) {
        setError("Cannot attach EGL thread to the VM");
        std::scoped_lock lock(mutex_);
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
    unsigned changed = 0, online = 0;
    int64_t captureNs = 0;
    inputDeadline_ = Clock::time_point::max();
    for (int i = 0; i < kCameraCount; ++i) {
        const unsigned bit = 1u << i;
        if (inputs.dirty & bit) {
            if (auto timestamp = renderer.latch(i, inputs.arrivalNs[i])) {
                changed |= bit;
                ++counters_.latched[i];
                captureNs = std::max(captureNs, *timestamp);
            }
        }
        const bool expired = renderer.expireInput(i, now);
        const auto deadline = renderer.inputDeadline(i);
        inputDeadline_ = std::min(inputDeadline_, deadline);
        if (deadline != Clock::time_point::max()) online |= bit;
        if (((changed & bit) || redraw || expired) && renderer.hasPreview(i) && renderer.renderPreview(i)) {
            ++counters_.previews[i];
        }
    }
    const bool lost = (counters_.online & ~online) != 0;
    counters_.online = online;
    if (!online) mosaic_ = {};
    const bool fresh = mosaic_.advance(changed & online, captureNs);
    if (renderer.hasComposite() && (redraw || fresh || lost) && renderer.renderComposite() &&
        (fresh || !counters_.composite)) countPreview(now);

    if (!counters_.recording) return;
    if (writer_->failed() || encoder_->failed()) {
        counters_.recording = false;
        return;
    }
    if (!online) return;
    std::optional<int64_t> input;
    if (fresh && captureNs >= startNs_) {
        input = captureNs - startNs_;
        ++counters_.requested;
    }
    if (!encoder_->offer(renderer, input, writer_->encodedSamples(), counters_.dropped)) {
        ++counters_.dropped;
        counters_.recording = false;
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
