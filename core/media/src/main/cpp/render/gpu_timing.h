#pragma once

#include "gl.h"
#include "diagnostics/timing.h"

#include <cinttypes>

namespace evcam {

// Context-local elapsed time, not CPU submission time. Use one query object and
// probe only every eighth draw. Never ask for an unavailable result or flush GL.
class GpuTiming {
public:
    void initialize(const char* target) {
        target_ = target;
        if (hasExtension(reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS)),
                         "GL_EXT_disjoint_timer_query")) {
            const auto bits = reinterpret_cast<PFNGLGETQUERYIVEXTPROC>(eglGetProcAddress("glGetQueryivEXT"));
            const auto gen = reinterpret_cast<PFNGLGENQUERIESEXTPROC>(eglGetProcAddress("glGenQueriesEXT"));
            remove_ = reinterpret_cast<PFNGLDELETEQUERIESEXTPROC>(eglGetProcAddress("glDeleteQueriesEXT"));
            begin_ = reinterpret_cast<PFNGLBEGINQUERYEXTPROC>(eglGetProcAddress("glBeginQueryEXT"));
            end_ = reinterpret_cast<PFNGLENDQUERYEXTPROC>(eglGetProcAddress("glEndQueryEXT"));
            available_ = reinterpret_cast<PFNGLGETQUERYOBJECTUIVEXTPROC>(eglGetProcAddress("glGetQueryObjectuivEXT"));
            result_ = reinterpret_cast<PFNGLGETQUERYOBJECTUI64VEXTPROC>(eglGetProcAddress("glGetQueryObjectui64vEXT"));
            GLint width = 0;
            if (bits && gen && remove_ && begin_ && end_ && available_ && result_) {
                bits(GL_TIME_ELAPSED_EXT, GL_QUERY_COUNTER_BITS_EXT, &width);
                if (width > 0) gen(1, &query_);
            }
        }
        logInfo("GPU timer %s: %s", target, query_ ? "EXT_disjoint_timer_query 1/8" : "unavailable");
    }

    void release() {
        if (query_) remove_(1, &query_);
        query_ = 0;
    }

    template<class Draw>
    void measure(Draw draw) {
        if (!query_ || (draws_++ & 7u) || !collect()) {
            draw();
            return;
        }
        begin_(GL_TIME_ELAPSED_EXT, query_);
        draw();
        end_(GL_TIME_ELAPSED_EXT);
        pending_ = true;
    }

private:
    bool collect() {
        if (pending_) {
            GLuint ready = GL_FALSE;
            available_(query_, GL_QUERY_RESULT_AVAILABLE_EXT, &ready);
            if (!ready) {
                samples_.skip();
                return false;
            }
        }
        GLint disjoint = GL_FALSE;
        glGetIntegerv(GL_GPU_DISJOINT_EXT, &disjoint);
        if (!pending_) return true;
        if (disjoint) {
            ++disjoint_;
            return true;
        }
        GLuint64 ns = 0;
        result_(query_, GL_QUERY_RESULT_EXT, &ns);
        if (const auto report = samples_.record(TimingWindow::Clock::now(), std::chrono::nanoseconds(ns))) {
            logInfo("GPU draw %s samples=%u busy=%u disjoint=%u p95Us=%" PRId64 " p99Us=%" PRId64 " maxUs=%" PRId64,
                    target_, report->count, report->skips, disjoint_, report->p95Us, report->p99Us, report->maxUs);
            disjoint_ = 0;
        }
        return true;
    }

    const char* target_ = nullptr;
    GLuint query_ = 0;
    unsigned draws_ = 0, disjoint_ = 0;
    bool pending_ = false;
    PFNGLDELETEQUERIESEXTPROC remove_ = nullptr;
    PFNGLBEGINQUERYEXTPROC begin_ = nullptr;
    PFNGLENDQUERYEXTPROC end_ = nullptr;
    PFNGLGETQUERYOBJECTUIVEXTPROC available_ = nullptr;
    PFNGLGETQUERYOBJECTUI64VEXTPROC result_ = nullptr;
    TimingWindow samples_;
};

}  // namespace evcam
