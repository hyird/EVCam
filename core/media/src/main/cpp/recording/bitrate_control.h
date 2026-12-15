#pragma once

#include <atomic>
#include <chrono>

namespace evcam::writer {

// 控制线程只发布最新目标；排空线程在两路都接受后才向上层确认。
class BitrateControl {
public:
    enum class Result { Idle, Applied, Retry, Exhausted, Partial };
    struct Change {
        Result result;
        int target;
    };

    explicit BitrateControl(int initial) : applied_(initial) {}

    void request(int target) { requested_.store(target); }
    int applied() const { return applied_.load(); }

    // 不等待定时器，正常取帧时顺带重试。按调用结束时间退避，避免慢调用后立即重试。
    template <class Prepare, class SetLane, class Now>
    Change poll(int lanes, Prepare prepare, SetLane setLane, Now now) {
        const int target = requested_.load();
        if (target <= 0) return {Result::Idle, 0};
        if (target != retryTarget_) failures_ = 0;
        if (failures_ && now() < retryAt_) return {Result::Idle, target};

        Result result = Result::Idle;
        if (target != applied()) {
            if (!prepare(target) || !setLane(0)) {
                if (++failures_ < kMaxAttempts) {
                    retryTarget_ = target;
                    retryAt_ = now() + std::chrono::milliseconds(250 << (failures_ - 1));
                    return {Result::Retry, target};
                }
                result = Result::Exhausted;
            } else if (lanes == 2 && !setLane(1)) {
                // 第一路已经生效，不能在两路码率不一致的状态下继续写入。
                result = Result::Partial;
            } else {
                applied_.store(target);
                result = Result::Applied;
            }
        }

        failures_ = 0;
        // 驱动调用期间可能已收到新目标，旧目标的耗尽也不应中断新请求。
        int expected = target;
        if (!requested_.compare_exchange_strong(expected, 0) && result == Result::Exhausted)
            result = Result::Idle;
        return {result, target};
    }

private:
    static constexpr int kMaxAttempts = 4;
    std::atomic<int> applied_, requested_{0};
    int retryTarget_ = 0, failures_ = 0;
    std::chrono::steady_clock::time_point retryAt_{};
};

}  // namespace evcam::writer
