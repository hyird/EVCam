#include "segment_writer.h"

#include "codec_drain.h"
#include "diagnostics/log.h"
#include "mux_input.h"
#include "storage/recovery_gate.h"

#include <pthread.h>
#include <sys/resource.h>

#include <atomic>
#include <system_error>
#include <thread>
#include <utility>

namespace evcam {
namespace {
using Stage = RecordingStage;
constexpr int64_t kDefaultDrainMs = 2'000;
}  // namespace

struct SegmentWriter::Impl {
    Impl(const RecordingConfig& config, Finalized finalized, const std::shared_ptr<RecordingFault>& fault)
        : fault(fault), drain(config, queue), muxer(config, std::move(finalized), activity),
          input(config, activity, muxer) {}

    ~Impl() { stop(kDefaultDrainMs); }

    // Construct before codec setup, release after all muxer/worker teardown,
    // including failed startup and destruction without an explicit stop.
    recovery::Pause pauseRecovery;
    const std::shared_ptr<RecordingFault> fault;
    std::atomic<bool> failed{false};
    MuxActivity activity;
    writer::MuxQueue<writer::Format> queue;
    writer::CodecDrain drain;
    writer::SegmentMuxer muxer;
    writer::MuxInput input;
    std::thread drainWorker, muxWorker;
    int64_t storageDrops = 0;  // Render only, sampled after detach.

    bool start(const RecordingConfig& config) {
        if (!drain.start(config)) return false;
        try {
            muxWorker = std::thread(&Impl::runMux, this);
            drainWorker = std::thread(&Impl::runDrain, this);
        } catch (const std::system_error& error) {
            setError("Cannot start recording workers: %s", error.what());
            fail(Stage::Codec);
            queue.close();
            if (muxWorker.joinable()) muxWorker.join();
            return false;
        }
        return true;
    }

    bool stop(int64_t timeoutMs) {
        if (drainWorker.joinable()) {
            drain.requestEos(timeoutMs > 0 ? timeoutMs : kDefaultDrainMs);
            drainWorker.join();
            muxWorker.join();
            drain.release();
            logInfo("Recording storage backpressure: rejected=%lld", static_cast<long long>(storageDrops));
        }
        return !failed.load();
    }

    void fail(Stage stage) {
        fault->record(stage, lastError());
        failed.store(true);
    }

    void runDrain() {
        pthread_setname_np(pthread_self(), "EVCamDrain");
        setpriority(PRIO_PROCESS, 0, -2);
        try {
            if (!drain.run()) fail(drain.stage());
        } catch (const std::exception& error) {
            setError("Encoder drain: %s", error.what());
            fail(drain.stage());
        }
        // The codec never waits for a filesystem call to unblock a stuck EGL
        // producer. A failed drain still leaves the ordered prefix to the muxer.
        if (!drain.stop(*fault)) failed.store(true);
        queue.close();
    }

    void runMux() {
        pthread_setname_np(pthread_self(), "EVCamMux");
        try {
            if (!input.run(queue, drain)) fail(activity.operation());
        } catch (const std::exception& error) {
            setError("Recording output: %s", error.what());
            fail(activity.operation());
        }
        if (failed.load()) drain.interrupt();
        if (!input.finish()) fail(activity.operation());
        if (!failed.load() && !muxer.hasSamples()) {
            setError("Recording ended without a video sync sample");
            fail(Stage::Keyframe);
        }
        activity.enter(Stage::None);
    }
};

std::unique_ptr<SegmentWriter> SegmentWriter::start(const RecordingConfig& config, Finalized finalized,
                                                     const std::shared_ptr<RecordingFault>& fault) {
    if (config.width <= 0 || config.height <= 0 || config.bitrate <= 0 || config.rateHint <= 0 ||
        config.segmentDurationMs <= 0 || config.startWallMs < 0 || config.reservedBytes < 0) {
        setError("Invalid recording configuration");
        fault->record(Stage::Codec, lastError());
        return nullptr;
    }
    auto impl = std::make_unique<Impl>(config, std::move(finalized), fault);
    // The storage task has prepared the initial directory. Revalidate on the
    // mux thread at the first sync sample, not on the camera command lane.
    if (!impl->start(config)) {
        fault->record(Stage::Codec, lastError());
        return nullptr;
    }
    return std::unique_ptr<SegmentWriter>(new SegmentWriter(std::move(impl)));
}

SegmentWriter::SegmentWriter(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}
SegmentWriter::~SegmentWriter() = default;

ANativeWindow* SegmentWriter::window(int lane) const { return impl_->drain.window(lane); }
int SegmentWriter::submitInput(int64_t ptsNs) { return impl_->drain.submitInput(ptsNs / 1000); }
bool SegmentWriter::takeThumbnailRequest() { return impl_->muxer.takeThumbnailRequest(); }
void SegmentWriter::setThumbnail(std::vector<uint8_t> rgba) {
    if (rgba.size() == kThumbnailBytes) impl_->muxer.setThumbnail(std::move(rgba));
}
int64_t SegmentWriter::dequeuedSamples() const { return impl_->drain.dequeuedSamples(); }
bool SegmentWriter::canSubmit() const { return impl_->drain.canSubmit(); }
bool SegmentWriter::storageBackedUp() const {
    if (!impl_->queue.pressured()) return false;
    ++impl_->storageDrops;
    return true;
}
bool SegmentWriter::failed() const { return impl_->failed.load(); }
RecordingFault& SegmentWriter::fault() const { return *impl_->fault; }

WriterProgress SegmentWriter::progress() const {
    WriterProgress progress;
    progress.stage = impl_->activity.reported();
    // Sample downstream first: a concurrent write cannot appear to precede
    // the dequeue that supplied it.
    impl_->muxer.report(progress);
    impl_->input.report(progress);
    impl_->drain.report(progress);
    return progress;
}

void SegmentWriter::interrupt() { impl_->drain.interrupt(); }
void SegmentWriter::requestBitrate(int bitrate) { impl_->drain.requestBitrate(bitrate); }
void SegmentWriter::configureNext(SegmentOptions options) { impl_->muxer.configureNext(std::move(options)); }
bool SegmentWriter::usingDirectory(const std::string& directory) const { return impl_->muxer.usingDirectory(directory); }
bool SegmentWriter::stop(int64_t timeoutMs) { return impl_->stop(timeoutMs); }

}  // namespace evcam
