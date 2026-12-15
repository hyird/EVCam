#pragma once

#ifdef __ANDROID__
#include <android/trace.h>
#endif

namespace evcam {

class ScopedTrace {
public:
    explicit ScopedTrace(const char* name) {
#ifdef __ANDROID__
        if (ATrace_isEnabled()) {
            ATrace_beginSection(name);
            active_ = true;
        }
#else
        (void)name;
#endif
    }

    ~ScopedTrace() {
#ifdef __ANDROID__
        if (active_) ATrace_endSection();
#endif
    }

    ScopedTrace(const ScopedTrace&) = delete;
    ScopedTrace& operator=(const ScopedTrace&) = delete;

private:
#ifdef __ANDROID__
    bool active_ = false;
#endif
};

}  // namespace evcam
