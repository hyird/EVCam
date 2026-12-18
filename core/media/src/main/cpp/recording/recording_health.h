#pragma once

#include "control_events.h"

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>

namespace evcam {

// Stable JNI codes. The active mux operation is not itself a failure.
enum class RecordingStage : int64_t {
#define STAGE(name, kotlin, code, storage) name = code,
#include "jni/recording_stage.def"
#undef STAGE
};

// 只有封装线程改变操作和等待状态。等样本时仍可处于等 IDR 状态。
class MuxActivity {
public:
    explicit MuxActivity(const ControlEvents* events = nullptr) : events_(events) {}
    void segmentStarted() const { if (events_) events_->notify(); }

    void enter(RecordingStage operation) {
        operation_ = operation;
        const bool waiting = waitingForIdr_ && operation == RecordingStage::Codec;
        reported_.store(waiting ? RecordingStage::Keyframe : operation, std::memory_order_relaxed);
    }

    void waitForIdr(bool waiting) {
        if (waitingForIdr_ == waiting) return;
        waitingForIdr_ = waiting;
        enter(operation_);
    }

    RecordingStage operation() const { return operation_; }
    RecordingStage reported() const { return reported_.load(std::memory_order_relaxed); }

private:
    const ControlEvents* const events_;
    RecordingStage operation_ = RecordingStage::Codec;
    bool waitingForIdr_ = false;
    std::atomic<RecordingStage> reported_{RecordingStage::Codec};
};

// One recording generation across all workers. Publish the message once,
// before the stage: cleanup errors must not overwrite the initiating fault.
class RecordingFault {
public:
    explicit RecordingFault(const std::shared_ptr<ControlEvents>& events = {}) : events_(events) {}
    const ControlEvents* events() const { return events_.get(); }

    void record(RecordingStage stage, const std::string& message) {
        std::scoped_lock lock(mutex_);
        if (stage_.load(std::memory_order_relaxed) != RecordingStage::None) return;
        message_ = message;
        stage_.store(stage, std::memory_order_release);
        if (events_) events_->notify();
    }

    RecordingStage stage() const { return stage_.load(std::memory_order_acquire); }
    std::string message() const { return stage() == RecordingStage::None ? std::string{} : message_; }

private:
    // A detached file may finish after the compositor and its subscription are gone.
    const std::shared_ptr<ControlEvents> events_;
    std::mutex mutex_;
    std::atomic<RecordingStage> stage_{RecordingStage::None};
    std::string message_;
};

struct WriterProgress {
    RecordingStage stage = RecordingStage::None;
    int64_t dequeued = 0, written = 0, bytes = 0, segment = 0, bitrate = 0;
    int64_t ioUs = 0, syncUs = 0, rotationUs = 0;
    int64_t remainingMs = -1, observedBytesPerSecond = 0;
    int64_t lastWrittenPtsUs = -1;
    // The attempt may fault before the first sync sample commits its destination.
    int64_t destinationId = -1, attemptId = 0;
};

}  // namespace evcam
