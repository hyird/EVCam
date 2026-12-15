#pragma once

#include <string>

namespace evcam::storage {

inline constexpr int kMaxSuffix = 999;

std::string segmentName(const std::string& stem, int suffix);
bool absent(int directory, const char* name);
// A redirected publication must also avoid another segment's staging file and index.
bool targetAvailable(int directory, const char* name, bool redirected);

}  // namespace evcam::storage
