#include "log.h"
#include "log_channel.h"

#include <android/log.h>
#include <jni.h>

#include <array>
#include <cstdarg>
#include <cstdio>
#include <cstring>

namespace evcam {
namespace {
constexpr auto kTag = "EVCamMedia";
// Errors are returned to the immediate caller. Cross-thread owners explicitly
// relay their own result instead of racing an unrelated camera or UI operation.
thread_local std::string diagnostic;
LogChannel channel;

void emit(int priority, char level, const char* format, va_list args) {
    const int saved = errno;
    // A single bounded packet, including the 13-byte header, fits in the reader.
    std::array<char, 2035> message;
    const int count = std::vsnprintf(message.data(), message.size(), format, args);
    if (count < 0) message[0] = '\0';
    else if (static_cast<size_t>(count) >= message.size())
        std::memcpy(message.data() + message.size() - 4, "...", 4);
    if (priority == ANDROID_LOG_ERROR) diagnostic = message.data();
    channel.send(level, message.data(), std::strlen(message.data()));
    __android_log_write(priority, kTag, message.data());
    errno = saved;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_github_hyird_evcam_media_jni_GlesNative_openLogReader(JNIEnv*, jobject) {
    return channel.openReader();
}

void setError(const char* format, ...) {
    va_list args;
    va_start(args, format);
    emit(ANDROID_LOG_ERROR, 'E', format, args);
    va_end(args);
}

void logWarn(const char* format, ...) {
    va_list args;
    va_start(args, format);
    emit(ANDROID_LOG_WARN, 'W', format, args);
    va_end(args);
}

void logInfo(const char* format, ...) {
    va_list args;
    va_start(args, format);
    emit(ANDROID_LOG_INFO, 'I', format, args);
    va_end(args);
}

std::string lastError() { return diagnostic; }
void relayError(const std::string& message) { diagnostic = message; }
}  // namespace evcam
