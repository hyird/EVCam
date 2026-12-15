#include "jni/metrics.h"

#include <cassert>

using namespace evcam;

int main() {
    using namespace metrics;
    assert(compatible(version, size));
    assert(!compatible(version + 1, size));
    assert(!compatible(version, size - 1));
    assert(!compatible(version, size + 1));

    Metrics stats;
    stats.recording = true;
    stats.fault = RecordingStage::Write;
    stats.writer.stage = RecordingStage::Drain;
    stats.writer.bytes = int64_t{7} << 32;
    stats.latched.front() = 41;
    stats.previews.back() = 27;
    std::array<int64_t, size> fields;
    pack(stats, fields);
    assert(fields[ACTIVE] == 1 && fields[BYTES] == stats.writer.bytes);
    assert(fields[FAULT] == static_cast<int64_t>(RecordingStage::Write));
    assert(fields[MUX_STAGE] == static_cast<int64_t>(RecordingStage::Drain));
    constexpr size_t first = headerSize, last = size - stride;
    assert(fields[first + LATCHED] == 41 && fields[first + PREVIEWS] == 0);
    assert(fields[last + PREVIEWS] == 27 && fields[last + LATCHED] == 0);
    pack(Metrics{}, fields);
    assert(!fields[ACTIVE] && !fields[FAULT] && !fields[last + PREVIEWS]);
    assert(fields[WRITE_LAG_MS] == -1 && fields[REMAINING_MS] == -1);
}
