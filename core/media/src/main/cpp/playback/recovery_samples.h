#pragma once

#include "storage/mp4.h"
#include "storage/recovery_gate.h"
#include "storage/recovery_index.h"

#include <memory>
#include <new>

namespace evcam::recovery {

// 恢复时只保留一个有上限的样本缓冲，不映射整段录像。
class SampleBuffer {
public:
    uint8_t* reserve(size_t size) {
        if (!size || size > writer::index::kMaxSample) return nullptr;
        if (size > capacity_) {
            bytes_.reset(new (std::nothrow) uint8_t[size]);
            capacity_ = bytes_ ? size : 0;
        }
        return bytes_.get();
    }

private:
    std::unique_ptr<uint8_t[]> bytes_;
    size_t capacity_ = 0;
};

// 只有索引结束、坏尾或样本确实越过文件边界时才允许保留前缀。
// 范围内的短读也算失败，不能用已写帧数授权发布。
template <class Write>
uint32_t replaySamples(int source, const mp4::Layout& layout, int index, Write&& write) {
    SampleBuffer buffer;
    writer::RecoverySample sample{};
    uint32_t count = 0;
    off_t offset = layout.payload;
    int64_t previous = -1;
    for (;;) {
        // A preempted run must not authorize publication of a shorter prefix.
        if (Pause::active()) return 0;
        const auto status = writer::readRecoverySample(index, sample);
        if (Pause::active() || status == writer::RecoveryRead::Error) return 0;
        if (status != writer::RecoveryRead::Ready) break;
        if (sample.ptsUs <= previous || (!count && !sample.sync) || sample.size > layout.end - offset) break;
        auto* bytes = buffer.reserve(sample.size);
        if (!bytes || !mp4::readAt(source, bytes, sample.size, offset)) return 0;
        if (Pause::active()) return 0;
        if (!writer::toAnnexB(bytes, sample)) break;
        if (Pause::active() || !write(bytes, sample)) return 0;
        offset += sample.size;
        previous = sample.ptsUs;
        ++count;
    }
    return count;
}

}  // namespace evcam::recovery
