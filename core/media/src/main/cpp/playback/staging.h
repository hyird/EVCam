#pragma once

#include "storage/staged_video.h"

#include <string>
#include <vector>

namespace evcam {

void visitStaging(const std::vector<std::string>& directories, void (*visit)(const StagedVideo&));
void recoverRecordings(const std::vector<std::string>& directories);

}  // namespace evcam
