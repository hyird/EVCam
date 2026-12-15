#pragma once

#include <string>

namespace evcam {

int openLogReader();
void setError(const char* format, ...) __attribute__((format(printf, 1, 2)));
void logWarn(const char* format, ...) __attribute__((format(printf, 1, 2)));
void logInfo(const char* format, ...) __attribute__((format(printf, 1, 2)));
std::string lastError();
void relayError(const std::string& message);

}  // namespace evcam
