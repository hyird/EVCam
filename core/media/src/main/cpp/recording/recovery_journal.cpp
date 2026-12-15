#include "recovery_journal.h"

#include <utility>

namespace evcam::writer {

bool RecoveryJournal::begin(int fd, bool hevc, int width, int height,
                            std::span<const uint8_t> csd0, std::span<const uint8_t> csd1) {
    fd_ = fd;
    return writeRecoveryHeader(fd_, hevc, width, height, csd0.data(), csd0.size(), csd1.data(), csd1.size());
}

bool RecoveryJournal::append(int64_t ptsUs, bool sync, std::span<const uint8_t> payload) {
    if (count_ == kRecords && !flush()) return false;
    if (!encodeRecoverySample(records_[count_], ptsUs, sync, payload.data(), payload.size())) return false;
    ++count_;
    return true;
}

bool RecoveryJournal::flush() {
    if (!pending()) return true;
    const auto bytes = std::exchange(count_, 0) * kRecoverySampleRecordBytes;
    return index::writeAll(fd_, records_, bytes);
}

}  // namespace evcam::writer
