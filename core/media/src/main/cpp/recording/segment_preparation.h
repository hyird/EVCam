#pragma once

#include "segment_space.h"
#include "segment_transaction.h"
#include "storage/segment_file.h"

#ifdef __ANDROID__
#include <pthread.h>
#endif

#include <atomic>
#include <exception>
#include <string>
#include <thread>
#include <utility>

namespace evcam::writer {

// One speculative pair, never a queue. Only the mux owner calls these methods.
// No codec data, active file, or reference to mutable settings crosses threads.
class SegmentPreparation {
public:
    ~SegmentPreparation() { stop(); }

    bool due(int64_t remainingMs) const {
        return remainingMs > 0 && remainingMs <= 3'000 && !attempted_ && state_.load() == State::Idle;
    }

    void start(SegmentIdentity id, std::string directory, int64_t wallMs, int64_t target) {
        attempted_ = true;
        id_ = id;
        join();  // A previously cancelled worker has already finished cleanup.
        state_ = State::Running;
        try {
            worker_ = std::thread([this, directory = std::move(directory), wallMs, target] {
#ifdef __ANDROID__
                pthread_setname_np(pthread_self(), "EVCamPrepare");
#endif
                try {
                    if (checkSpace(directory, target) && state_ == State::Running)
                        staged_.create(directory, wallMs);
                } catch (const std::exception&) {
                    // Only the real opening IDR can make preparation failure fatal.
                    staged_.discardUnused();
                }
                auto running = State::Running;
                if (!state_.compare_exchange_strong(running, State::Ready)) {
                    staged_.discardUnused();
                    state_ = State::Idle;
                }
            });
        } catch (const std::exception&) {
            state_ = State::Idle;
        }
    }

    // A late worker (e.g. a withdrawn USB switch) cleans up its own pair.
    // Never wait for its storage I/O to start writing to the live destination.
    SegmentFile take(SegmentIdentity id, const std::string& directory, int64_t wallMs) {
        attempted_ = false;
        auto running = State::Running;
        if (state_.compare_exchange_strong(running, State::Cancelled) || running != State::Ready) return {};
        join();
        state_ = State::Idle;
        if (id == id_ && staged_.reusable(directory, wallMs)) return std::move(staged_);
        staged_.discardUnused();
        return {};
    }

    void join() {
        if (worker_.joinable()) worker_.join();
    }

    void stop() {
        state_ = State::Cancelled;
        join();
        staged_.discardUnused();
    }

private:
    enum class State { Idle, Running, Ready, Cancelled };
    bool attempted_ = false;
    std::atomic<State> state_{State::Idle};
    SegmentIdentity id_{};
    SegmentFile staged_;
    std::thread worker_;
};

}  // namespace evcam::writer
