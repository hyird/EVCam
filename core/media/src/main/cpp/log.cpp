#include "log.h"

#include <android/log.h>

#include <array>
#include <cstdarg>
#include <cstdio>
#include <mutex>

namespace evcam {
namespace {
constexpr auto kTag = "EVCamMedia";
std::mutex errorLock;
std::array<char, 512> diagnostic{};
}  // namespace

void setError(const char* format, ...) {
    std::array<char, 512> message{};
    va_list args;
    va_start(args, format);
    std::vsnprintf(message.data(), message.size(), format, args);
    va_end(args);
    {
        std::scoped_lock lock(errorLock);
        diagnostic = message;
    }
    __android_log_write(ANDROID_LOG_ERROR, kTag, message.data());
}

void logInfo(const char* format, ...) {
    va_list args;
    va_start(args, format);
    __android_log_vprint(ANDROID_LOG_INFO, kTag, format, args);
    va_end(args);
}

std::string lastError() {
    std::scoped_lock lock(errorLock);
    return diagnostic.data();
}
}  // namespace evcam
