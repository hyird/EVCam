#pragma once

#include "storage/recovery_index.h"

#include <cstddef>
#include <cstdint>
#include <span>

namespace evcam::writer {

// The active SegmentFile owns the descriptor. A failed write may have
// appended a partial record, so the same batch must never be replayed.
class RecoveryJournal {
public:
    bool begin(int fd, bool hevc, int width, int height,
               std::span<const uint8_t> csd0, std::span<const uint8_t> csd1);
    bool append(int64_t ptsUs, bool sync, std::span<const uint8_t> payload);
    bool pending() const { return count_ != 0; }
    bool flush();

private:
    static constexpr std::size_t kRecords = 4096 / kRecoverySampleRecordBytes;
    uint8_t records_[kRecords][kRecoverySampleRecordBytes];
    std::size_t count_ = 0;
    int fd_ = -1;
};

}  // namespace evcam::writer
