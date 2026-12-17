#pragma once

#include "file_publication.h"

#include <string>

namespace evcam {

// 描述符、路径和占位文件信息仅在本次访问期间有效。
struct StagedVideo {
    int directory;
    int source;
    const std::string& name;  // 始终使用原名定位暂存文件和索引。
    const struct stat& original;
    const std::string& root;
    const struct stat* placeholder;
    // 非空时 source 已是待确认的成片，只能验证并完成这次安装，不能再次重封装。
    writer::PendingInstall* pending = nullptr;
    const struct stat* journal = nullptr;

    // 发布已验证的原片或重封装文件。仅扫描时已存在的空占位允许改用后缀。
    writer::Publication publish(int output, const char* replacement = nullptr) const;
};

namespace storage {

// 和录制端共用路径登记，验证期间保护原名，改名发布期间保护候选名。
class StagingClaim {
public:
    explicit StagingClaim(std::string path);
    StagingClaim(const StagingClaim&) = delete;
    StagingClaim& operator=(const StagingClaim&) = delete;
    explicit operator bool() const { return !path_.empty(); }
    ~StagingClaim();

private:
    std::string path_;
};

}  // namespace storage
}  // namespace evcam
