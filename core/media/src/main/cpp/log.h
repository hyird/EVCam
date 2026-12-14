#pragma once

#include <string>

namespace evcam {

void setError(const char* format, ...) __attribute__((format(printf, 1, 2)));
void logInfo(const char* format, ...) __attribute__((format(printf, 1, 2)));
std::string lastError();

}  // namespace evcam
