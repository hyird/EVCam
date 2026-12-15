#pragma once

#include "segment_writer.h"

#ifdef __ANDROID__
#include <pthread.h>
#endif

#include <exception>
#include <memory>
#include <string>
#include <thread>
#include <utility>

namespace evcam::writer {

struct FinalizationResult {
    RecordingStage stage = RecordingStage::None;
    std::string message;
};

// One drain owner, at most one sealed file. Only the first failure crosses
// threads; the drain can observe it without waiting for the next rotation.
template <class Segment>
class SegmentFinalizer {
public:
    explicit SegmentFinalizer(SegmentWriter::Finalized notify) : notify_(std::move(notify)) {}
    ~SegmentFinalizer() { join(); }

    const RecordingFault& failure() const { return failure_; }

    void join() {
        if (worker_.joinable()) worker_.join();
    }

    void rotate(std::unique_ptr<Segment> segment, bool changedDirectory) {
        join();
        // Keep ownership here until the thread actually starts. If creation
        // fails, finish inline rather than discard the recording or replay it.
        pending_ = std::move(segment);
        try {
            worker_ = std::thread([this, changedDirectory] {
#ifdef __ANDROID__
                pthread_setname_np(pthread_self(), "EVCamFinalize");
#endif
                finalize(std::move(pending_), changedDirectory);
            });
        } catch (const std::exception&) {
            finalize(std::move(pending_), changedDirectory);
        }
    }

    void finish(std::unique_ptr<Segment> last) {
        join();
        // Even if the preceding file failed, salvage the current track.
        if (last) finalize(std::move(last), false);
    }

private:
    void finalize(std::unique_ptr<Segment> segment, bool changedDirectory) noexcept {
        // Never quarantine the new volume for an error on the retired one.
        const auto fail = [&](RecordingStage stage, const std::string& message) {
            failure_.record(changedDirectory ? RecordingStage::PreviousDestination : stage, message);
        };
        try {
            const auto result = segment->finalize();
            if (result.stage != RecordingStage::None) fail(result.stage, result.message);
            else if (notify_) notify_(segment->file.path(), segment->thumbnail);
        } catch (const std::exception& error) {
            fail(RecordingStage::Publish, error.what());
        } catch (...) {
            fail(RecordingStage::Publish, "Unexpected exception finalizing MP4");
        }
    }

    const SegmentWriter::Finalized notify_;
    RecordingFault failure_;
    std::unique_ptr<Segment> pending_;
    std::thread worker_;
};

}  // namespace evcam::writer
