#include "log.h"

#include <android/log.h>

#include <array>
#include <cstdarg>
#include <cstdio>

namespace evcam {
namespace {
constexpr auto kTag = "EVCamMedia";
// Errors are returned to the immediate caller. Cross-thread owners explicitly
// relay their own result instead of racing an unrelated camera or UI operation.
thread_local std::string diagnostic;
}  // namespace

void setError(const char* format, ...) {
    std::array<char, 512> message{};
    va_list args;
    va_start(args, format);
    std::vsnprintf(message.data(), message.size(), format, args);
    va_end(args);
    diagnostic = message.data();
    __android_log_write(ANDROID_LOG_ERROR, kTag, message.data());
}

void logWarn(const char* format, ...) {
    va_list args;
    va_start(args, format);
    __android_log_vprint(ANDROID_LOG_WARN, kTag, format, args);
    va_end(args);
}

void logInfo(const char* format, ...) {
    va_list args;
    va_start(args, format);
    __android_log_vprint(ANDROID_LOG_INFO, kTag, format, args);
    va_end(args);
}

std::string lastError() { return diagnostic; }
void relayError(const std::string& message) { diagnostic = message; }
}  // namespace evcam
