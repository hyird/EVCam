#pragma once

#include "recording/segment_file.h"

#include <string>
#include <sys/stat.h>
#include <vector>

namespace evcam {

// 描述符、路径和占位文件信息仅在本次访问期间有效。
struct StagedVideo {
    int directory;
    int source;
    const std::string& name;  // 始终使用原名定位暂存文件和索引。
    struct stat original;
    const std::string& root;
    const struct stat* placeholder;

    // 发布已验证的原片或重封装文件。仅扫描时已存在的空占位允许改用后缀。
    writer::Publication publish(int output, const char* replacement = nullptr) const;
};

void visitStaging(const std::vector<std::string>& directories, void (*visit)(const StagedVideo&));
void recoverRecordings(const std::vector<std::string>& directories);

}  // namespace evcam
