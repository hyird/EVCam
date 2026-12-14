#pragma once

#include <string>
#include <sys/stat.h>
#include <vector>

namespace evcam {

// The directory and source descriptors are borrowed for the duration of the visit.
struct StagedVideo {
    int directory;
    int source;
    const std::string& name;
    struct stat original;

    // Install the validated original, or a freshly validated remux in the same
    // directory. A changed source or an occupied destination aborts publication.
    bool publish(int output, const char* replacement = nullptr) const;
};

void visitStaging(const std::vector<std::string>& directories, void (*visit)(const StagedVideo&));
void recoverRecordings(const std::vector<std::string>& directories);

}  // namespace evcam
