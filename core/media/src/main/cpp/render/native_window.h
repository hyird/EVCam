#pragma once

#include <android/native_window.h>
#include <memory>

namespace evcam {

struct WindowRelease {
    void operator()(ANativeWindow* window) const noexcept { ANativeWindow_release(window); }
};

// Adopt the reference from ANativeWindow_fromSurface / createInputSurface.
using NativeWindow = std::unique_ptr<ANativeWindow, WindowRelease>;

inline NativeWindow retainWindow(ANativeWindow* borrowed) {
    if (borrowed) ANativeWindow_acquire(borrowed);
    return NativeWindow(borrowed);
}

}  // namespace evcam
