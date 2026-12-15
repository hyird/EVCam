#pragma once

#include <atomic>

namespace evcam::recovery {

// Writers never wait for recovery. A retiring writer can still own a file while
// another starts, so only the last owner makes recovery eligible again.
class Pause {
public:
    Pause() { ++writers_; }
    Pause(const Pause&) = delete;
    Pause& operator=(const Pause&) = delete;
    ~Pause() { --writers_; }

    static bool active() { return writers_.load() != 0; }

private:
    static inline std::atomic<unsigned> writers_{0};
};

}  // namespace evcam::recovery
