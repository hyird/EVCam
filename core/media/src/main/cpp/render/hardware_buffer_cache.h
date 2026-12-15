#pragma once

#include <array>
#include <cstddef>
#include <cstdint>

namespace evcam {

// Keys are AHardwareBuffer addresses within one AImageReader session. Sixteen
// slots cover the eight acquired images plus producer/consumer slack.
template <typename Value, std::size_t Capacity = 16>
class HardwareBufferCache {
public:
    static_assert(Capacity > 0);

    template <typename Factory>
    Value findOrCreate(const void* key, Factory&& create) {
        if (!key) return {};
        auto* target = &entries_.front();
        for (auto& entry : entries_) {
            if (entry.key == key) {
                entry.lastUsed = ++tick_;
                ++hits_;
                return entry.value;
            }
            if (entry.lastUsed < target->lastUsed) target = &entry;
        }
        Value created = create();
        if (!created) return {};
        ++misses_;
        *target = Entry{key, ++tick_, created};
        return created;
    }

    void clear() noexcept {
        entries_ = {};
        tick_ = hits_ = misses_ = 0;
    }

    uint64_t hits() const noexcept { return hits_; }
    uint64_t misses() const noexcept { return misses_; }

private:
    struct Entry {
        const void* key = nullptr;
        uint64_t lastUsed = 0;
        Value value{};
    };
    std::array<Entry, Capacity> entries_{};
    uint64_t tick_ = 0, hits_ = 0, misses_ = 0;
};

}  // namespace evcam
