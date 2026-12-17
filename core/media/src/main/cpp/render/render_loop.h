#pragma once

#include <chrono>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <string>
#include <utility>

struct ALooper;

namespace evcam {

class Renderer;

// All operations use the compositor mutex. A result belongs to its caller,
// not to the slot: a subsequent loop failure must not undo a completed move.
class RenderChannel final {
public:
    using Command = std::function<bool(Renderer&)>;
    struct Request {
        const Command& command;
        bool redraw;
        bool done = false, result = false;
        std::string error{};
    };

    void waitForStart(std::unique_lock<std::mutex>& lock) {
        changed_.wait(lock, [this] { return state_ != State::Starting; });
    }

    void start() {
        state_ = State::Running;
        changed_.notify_all();
    }

    bool ready() const { return state_ == State::Running; }
    bool stopping() const { return state_ == State::Stopping; }
    Request* pending() const { return pending_; }

    bool submit(std::unique_lock<std::mutex>& lock, Request& request, auto wake) {
        changed_.wait(lock, [this] { return !pending_ || !ready(); });
        if (!ready()) return false;
        pending_ = &request;
        wake();
        // Only the render thread returns this borrow, even during shutdown.
        changed_.wait(lock, [&request] { return request.done; });
        return request.result;
    }

    void complete(bool result, std::string error = {}) {
        auto& request = *std::exchange(pending_, nullptr);
        request.result = result;
        request.error = std::move(error);
        request.done = true;
        changed_.notify_all();
    }

    void stop() {
        state_ = State::Stopping;
        changed_.notify_all();
    }

    // A failed dispatcher cannot join an encoder: it can still be starting
    // or already detached. Return every borrow, then park until owner close.
    void retire(std::unique_lock<std::mutex>& lock) {
        if (!stopping()) state_ = State::Terminal;
        if (pending_) complete(false);
        else changed_.notify_all();
        changed_.wait(lock, [this] { return stopping(); });
    }

private:
    enum class State { Starting, Running, Terminal, Stopping };
    State state_ = State::Starting;
    Request* pending_ = nullptr;
    std::condition_variable changed_;
};

// Native ALooper handles cross-thread wakes; timerfd preserves sub-ms deadlines.
class RenderLoop final {
public:
    using Time = std::chrono::steady_clock::time_point;
    RenderLoop();
    ~RenderLoop();
    RenderLoop(const RenderLoop&) = delete;
    RenderLoop& operator=(const RenderLoop&) = delete;

    bool ready() const { return ready_; }
    bool poll();
    void arm(Time deadline, bool coalesce = false);
    // Safe to call from camera listener and control threads while alive.
    void wake() const;

private:
    ALooper* queue_ = nullptr;
    int timerFd_ = -1;
    bool ready_ = false;
    std::mutex timerMutex_;
    int timerError_ = 0;
    Time armed_ = Time::max();
    bool coalesceArmed_ = false;
};

}  // namespace evcam
