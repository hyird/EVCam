#pragma once

#include "segment_writer.h"

#ifdef __ANDROID__
#include <pthread.h>
#endif

#include <atomic>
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

// One sealed file at a time. Deliver *every* transaction in opening order,
// even though only the first recording fault is allowed to stop the writer.
template <class Segment>
class SegmentFinalizer {
public:
    SegmentFinalizer(RecordingFault& fault, SegmentWriter::Finalized notify)
        : fault_(fault), notify_(std::move(notify)) {}
    ~SegmentFinalizer() { join(); }

    const RecordingFault* failure() const { return failed_.load() ? &fault_ : nullptr; }

    void join() {
        if (worker_.joinable()) worker_.join();
    }

    void rotate(std::unique_ptr<Segment> segment, int64_t nextDestination) {
        join();
        // Retain ownership until the worker starts. If thread creation fails,
        // complete inline rather than lose or replay the transaction.
        pending_ = std::move(segment);
        try {
            worker_ = std::thread([this, nextDestination] {
#ifdef __ANDROID__
                pthread_setname_np(pthread_self(), "EVCamFinalize");
#endif
                finalize(std::move(pending_), nextDestination);
            });
        } catch (const std::exception&) {
            finalize(std::move(pending_), nextDestination);
        }
    }

    void finish(std::unique_ptr<Segment> last, int64_t destination) {
        join();
        if (last) finalize(std::move(last), destination);
    }

    // A failed open never took ownership of a muxer. The preceding file has
    // already been retired by finish(), so this cannot overtake its callback.
    void rejected(const SegmentTransaction& transaction) noexcept { deliver(transaction, nullptr); }

private:
    void deliver(const SegmentTransaction& transaction, const PublishedSegment* published) noexcept {
        try {
            notify_(transaction, published);
        } catch (...) {
            // A delivery error cannot supersede an actual storage failure,
            // roll back a commit or cause a second publication attempt.
            if (published) {
                fault_.record(RecordingStage::Configuration, "Segment result delivery failed");
                failed_.store(true);
            }
        }
    }

    void finalize(std::unique_ptr<Segment> segment, int64_t destination) noexcept {
        auto& transaction = segment->transaction;
        FinalizationResult result;
        try {
            result = segment->finalize();
        } catch (const std::exception& error) {
            result = {RecordingStage::Publish, error.what()};
        } catch (...) {
            result = {RecordingStage::Publish, "Unexpected exception finalizing MP4"};
        }
        if (result.stage != RecordingStage::None) {
            transaction.fault = result.stage;
            deliver(transaction, nullptr);
            const auto stage = transaction.id.destinationId == destination
                ? result.stage : RecordingStage::PreviousDestination;
            fault_.record(stage, result.message);
            failed_.store(true);
            return;
        }
        transaction.phase = SegmentPhase::Published;
        const PublishedSegment published{segment->file.path(), segment->thumbnail, segment->file.publishedIdentity()};
        deliver(transaction, &published);
    }

    RecordingFault& fault_;
    const SegmentWriter::Finalized notify_;
    std::atomic<bool> failed_{false};
    std::unique_ptr<Segment> pending_;
    std::thread worker_;
};

}  // namespace evcam::writer
