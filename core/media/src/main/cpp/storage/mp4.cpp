#include "mp4.h"

#include "recovery_index.h"

#include <algorithm>
#include <cerrno>
#include <initializer_list>
#include <limits>
#include <string_view>
#include <unistd.h>
#include <utility>
#include <vector>

namespace evcam::mp4 {

bool readAt(int fd, void* destination, size_t size, off_t offset) {
    auto* next = static_cast<uint8_t*>(destination);
    while (size) {
        const auto count = TEMP_FAILURE_RETRY(pread(fd, next, size, offset));
        if (count <= 0) return false;
        next += count;
        offset += count;
        size -= count;
    }
    return true;
}

namespace {

uint32_t word(const uint8_t* data) {
    return (uint32_t{data[0]} << 24) | (uint32_t{data[1]} << 16) | (uint32_t{data[2]} << 8) | data[3];
}

uint16_t halfWord(const uint8_t* data) {
    return static_cast<uint16_t>((uint16_t{data[0]} << 8) | data[1]);
}

uint64_t dword(const uint8_t* data) {
    return (uint64_t{word(data)} << 32) | word(data + 4);
}

// 只在确认字段位于文件范围内后才读取。此时短读或系统错误都不能
// 当作缺失 moov 或损坏的尾部 box，避免错误降级到索引恢复。
struct Reader {
    int fd;
    bool (*cancelled)();
    bool failed = false;

    bool read(void* data, size_t size, off_t offset) {
        if ((cancelled && cancelled()) || !readAt(fd, data, size, offset)) failed = true;
        return !failed;
    }
};

struct Box {
    uint8_t header[16];
    off_t payload;
    off_t end;
    bool truncated;

    std::string_view type() const { return {reinterpret_cast<const char*>(header + 4), 4}; }

    bool read(Reader& reader, off_t start, off_t limit) {
        if (limit - start < 8 || !reader.read(header, 8, start)) return false;
        uint64_t size = word(header);
        payload = start + 8;
        if (size == 1) {
            if (limit - payload < 8 || !reader.read(header + 8, 8, payload)) return false;
            size = (uint64_t{word(header + 8)} << 32) | word(header + 12);
            payload += 8;
        }
        // Android leaves the extended mdat size at zero until muxer.stop().
        truncated = !size || size > static_cast<uint64_t>(limit - start);
        if (truncated && type() != "mdat") return false;
        end = truncated ? limit : start + static_cast<off_t>(size);
        return end >= payload;
    }
};

struct TrackTable {
    uint32_t samples = 0;
    bool startsWithSync = false;
    uint32_t fixedSize = 0;
    off_t sizes = 0;
};

// 单轨 mdat 的样本连续存放。只在 mdat 确实被截断时按 stsz 计算
// 仍然完整的样本数，不依靠 MediaExtractor 含义不明的提前结束信号。
uint32_t completePrefix(Reader& reader, const TrackTable& table, off_t remaining) {
    if (table.fixedSize) return std::min<off_t>(table.samples, remaining / table.fixedSize);
    uint8_t sizes[1024];
    uint32_t count = 0;
    while (count < table.samples) {
        const auto entries = std::min<uint32_t>(table.samples - count, sizeof(sizes) / 4);
        if (!reader.read(sizes, entries * 4, table.sizes + static_cast<off_t>(count) * 4)) return 0;
        for (uint32_t i = 0; i < entries; ++i) {
            const auto size = word(sizes + i * 4);
            if (!size || size > remaining) return count;
            remaining -= size;
            ++count;
        }
    }
    return count;
}

// MediaExtractor reports the same end condition for a truncated sample and
// clean EOS. Read the single video track's declared sample count and sync table
// directly in-process without a Binder round-trip to media.extractor.
TrackTable inspectMovie(Reader& reader, off_t start, off_t end) {
    off_t trakStart = 0, trakEnd = 0;
    unsigned tracks = 0;
    for (unsigned i = 0; start < end; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, start, end)) return {};
        if (child.type() == "trak") {
            if (++tracks > 1) return {};
            trakStart = child.payload;
            trakEnd = child.end;
        }
        start = child.end;
    }
    if (tracks != 1) return {};
    for (const auto wanted : {"mdia", "minf", "stbl"}) {
        Box child;
        for (unsigned i = 0; ; ++i) {
            if (i == 1024 || !child.read(reader, trakStart, trakEnd)) return {};
            if (child.type() == wanted) break;
            trakStart = child.end;
        }
        trakStart = child.payload;
        trakEnd = child.end;
    }
    TrackTable table;
    bool foundStsz = false, foundStss = false;
    for (unsigned i = 0; trakStart < trakEnd; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, trakStart, trakEnd)) return {};
        if (child.type() == "stsz") {
            if (foundStsz) return {};
            uint8_t fields[12];
            if (child.end - child.payload < 12 || !reader.read(fields, sizeof(fields), child.payload)) return {};
            table.samples = word(fields + 8);
            table.fixedSize = word(fields + 4);
            table.sizes = child.payload + 12;
            if (!table.fixedSize && table.samples > (child.end - table.sizes) / 4) return {};
            foundStsz = true;
        } else if (child.type() == "stss") {
            if (foundStss) return {};
            uint8_t fields[12];
            if (child.end - child.payload < 8 || !reader.read(fields, 8, child.payload)) return {};
            const auto entries = word(fields + 4);
            if (entries > (child.end - child.payload - 8) / 4) return {};
            if (entries >= 1) {
                if (!reader.read(fields + 8, 4, child.payload + 8)) return {};
                table.startsWithSync = word(fields + 8) == 1;
            }
            foundStss = true;
        }
        trakStart = child.end;
    }
    if (!foundStsz || !table.samples) return {};
    if (!foundStss) table.startsWithSync = true;
    return table;
}

}  // namespace

Layout inspect(int fd, off_t length, bool (*cancelled)()) {
    Reader reader{fd, cancelled};
    Box box;
    if (!box.read(reader, 0, length) || box.type() != "ftyp" || box.end - box.payload < 8) return {};
    Layout layout;
    TrackTable table;
    bool truncated = false;
    for (unsigned i = 0; box.end < length; ++i) {
        if (i == 1024 || !box.read(reader, box.end, length)) return reader.failed ? Layout{} : layout;
        layout.readable = box.end;
        if (box.type() == "mdat") {
            if (layout.payload || box.payload == box.end) return {};
            layout.payload = box.payload;
            layout.end = box.end;
            truncated = box.truncated;
        } else if (box.type() == "moov") {
            if (layout.samples) return {};
            table = inspectMovie(reader, box.payload, box.end);
            if (reader.failed) return {};
            layout.readableSamples = layout.samples = table.samples;
            layout.startsWithSync = table.startsWithSync;
        } else if (box.type() == "moof" || box.type() == "ftyp") {
            return {};
        }
    }
    if (truncated && layout.samples) {
        layout.readableSamples = completePrefix(reader, table, layout.end - layout.payload);
        if (reader.failed) return {};
    }
    layout.complete = layout.payload && layout.samples && layout.startsWithSync && !truncated;
    return layout;
}

namespace {

constexpr uint32_t kMaxDirectSamples = 1'000'000;

struct BoxSpan {
    off_t payload = 0;
    off_t end = 0;
    bool present() const { return end > payload; }
    off_t size() const { return end - payload; }
};

bool verifyVisualSampleEntry(Reader& reader, const BoxSpan& stsd) {
    uint8_t header[8];
    if (stsd.size() < 16 || !reader.read(header, sizeof(header), stsd.payload)) return false;
    if (word(header + 4) != 1) return false;  // Single unencrypted video description.
    Box entry;
    if (!entry.read(reader, stsd.payload + 8, stsd.end) || entry.end != stsd.end) return false;
    const auto codec = entry.type();
    const bool avc = codec == "avc1";
    const bool hevc = codec == "hvc1" || codec == "hev1";
    if ((!avc && !hevc) || entry.end - entry.payload < 78) return false;

    uint8_t visual[28];
    if (!reader.read(visual, sizeof(visual), entry.payload)) return false;
    const uint16_t width = halfWord(visual + 24);
    const uint16_t height = halfWord(visual + 26);
    if (width == 0 || height == 0) return false;

    const std::string_view wantedConfig = avc ? "avcC" : "hvcC";
    const off_t minConfigBytes = avc ? 7 : 23;
    bool hasConfig = false;
    off_t cursor = entry.payload + 78;
    for (unsigned i = 0; cursor < entry.end; ++i) {
        Box child;
        if (i == 64 || !child.read(reader, cursor, entry.end)) return false;
        if (child.type() == wantedConfig) {
            if (child.end - child.payload < minConfigBytes) return false;
            hasConfig = true;
        }
        cursor = child.end;
    }
    return hasConfig;
}

uint32_t readMediaTimescale(Reader& reader, const BoxSpan& mdhd) {
    uint8_t buf[24];
    if (mdhd.size() < 20 || !reader.read(buf, 4, mdhd.payload)) return 0;
    const uint8_t version = buf[0];
    if (version == 0) {
        if (mdhd.size() < 24 || !reader.read(buf, 16, mdhd.payload + 4)) return 0;
        return word(buf + 8);
    }
    if (version == 1) {
        if (mdhd.size() < 36 || !reader.read(buf, 20, mdhd.payload + 4)) return 0;
        return word(buf + 16);
    }
    return 0;
}

bool verifySampleTimestamps(Reader& reader, uint32_t samples, uint32_t timescale,
                            const BoxSpan& stts, const BoxSpan& ctts) {
    if (timescale == 0 || stts.size() < 8) return false;
    uint8_t head[8];
    if (!reader.read(head, sizeof(head), stts.payload)) return false;
    const uint32_t sttsEntries = word(head + 4);
    if (sttsEntries == 0 || sttsEntries > kMaxDirectSamples ||
        static_cast<off_t>(sttsEntries) * 8 > stts.size() - 8) return false;

    uint8_t cttsVersion = 0;
    uint32_t cttsEntries = 0;
    if (ctts.present()) {
        if (ctts.size() < 8 || !reader.read(head, sizeof(head), ctts.payload)) return false;
        cttsVersion = head[0];
        if (cttsVersion > 1) return false;
        cttsEntries = word(head + 4);
        if (cttsEntries > kMaxDirectSamples ||
            static_cast<off_t>(cttsEntries) * 8 > ctts.size() - 8) return false;
    }

    if (cttsEntries == 0) {
        // Fast path when no composition offsets exist (max-bframes = 0): verify sample
        // count matches and microsecond PTS strictly increases across every step.
        uint8_t buf[1024];
        uint32_t processed = 0, idx = 0;
        int64_t dts = 0, prevPtsUs = -1;
        while (idx < sttsEntries) {
            const uint32_t batch = std::min<uint32_t>(sttsEntries - idx, sizeof(buf) / 8);
            if (!reader.read(buf, batch * 8, stts.payload + 8 + static_cast<off_t>(idx) * 8)) return false;
            for (uint32_t i = 0; i < batch; ++i) {
                const uint32_t count = word(buf + i * 8);
                const uint32_t delta = word(buf + i * 8 + 4);
                if (count == 0 || count > samples - processed) return false;
                if (delta == 0 && (count > 1 || processed + count < samples)) return false;
                for (uint32_t s = 0; s < count; ++s) {
                    const int64_t ptsUs = static_cast<int64_t>(
                        (static_cast<__int128>(dts) * 1'000'000) / timescale);
                    if (ptsUs <= prevPtsUs) return false;
                    prevPtsUs = ptsUs;
                    dts += delta;
                }
                processed += count;
            }
            idx += batch;
        }
        return processed == samples;
    }

    // Stream stts and ctts in lockstep to verify non-negative strictly ordered PTS.
    uint32_t sttsIdx = 0, sttsRem = 0, sttsDelta = 0;
    uint32_t cttsIdx = 0, cttsRem = 0;
    int64_t cttsOffset = 0, dts = 0, prevPtsUs = -1;
    uint8_t pair[8];
    for (uint32_t s = 0; s < samples; ++s) {
        while (sttsRem == 0) {
            if (sttsIdx >= sttsEntries ||
                !reader.read(pair, 8, stts.payload + 8 + static_cast<off_t>(sttsIdx++) * 8)) return false;
            sttsRem = word(pair);
            sttsDelta = word(pair + 4);
        }
        while (cttsRem == 0) {
            if (cttsIdx >= cttsEntries ||
                !reader.read(pair, 8, ctts.payload + 8 + static_cast<off_t>(cttsIdx++) * 8)) return false;
            cttsRem = word(pair);
            const uint32_t rawOffset = word(pair + 4);
            cttsOffset = cttsVersion == 0 ? static_cast<int64_t>(rawOffset)
                                          : static_cast<int64_t>(static_cast<int32_t>(rawOffset));
        }
        const int64_t ptsTicks = dts + cttsOffset;
        if (ptsTicks < 0) return false;
        const int64_t ptsUs = static_cast<int64_t>((static_cast<__int128>(ptsTicks) * 1'000'000) / timescale);
        if (ptsUs <= prevPtsUs) return false;
        prevPtsUs = ptsUs;
        dts += sttsDelta;
        --sttsRem;
        --cttsRem;
    }
    return sttsRem == 0 && sttsIdx == sttsEntries && cttsRem == 0 && cttsIdx == cttsEntries;
}

struct SampleExtent {
    off_t offset = 0;
    uint32_t size = 0;
};

bool verifyLengthPrefixedNalus(Reader& reader, SampleExtent sample) {
    if (sample.size <= 4 || sample.size > writer::index::kMaxSample) return false;
    std::vector<uint8_t> bytes(sample.size);
    if (!reader.read(bytes.data(), bytes.size(), sample.offset)) return false;
    size_t pos = 0;
    unsigned nalCount = 0;
    while (pos < bytes.size()) {
        if (bytes.size() - pos <= 4) return false;
        const uint32_t nalLen = word(bytes.data() + pos);
        pos += 4;
        if (nalLen == 0 || nalLen > bytes.size() - pos) return false;
        // Both H.264 and H.265 forbid bit 7 in the first NALU header byte.
        if ((bytes[pos] & 0x80u) != 0) return false;
        pos += nalLen;
        ++nalCount;
    }
    return nalCount > 0 && pos == bytes.size();
}

bool verifyChunkAndSampleExtents(Reader& reader, const Layout& layout,
                                 const BoxSpan& stsz, const BoxSpan& stsc,
                                 const BoxSpan& chunkOffsets, bool co64,
                                 SampleExtent& firstSample, SampleExtent& lastSample) {
    uint8_t head[12];
    if (stsz.size() < 12 || stsc.size() < 8 || chunkOffsets.size() < 8) return false;
    if (!reader.read(head, 12, stsz.payload)) return false;
    const uint32_t fixedSize = word(head + 4);
    const uint32_t samples = word(head + 8);
    if (samples != layout.samples || samples == 0 || samples > kMaxDirectSamples) return false;
    if (!fixedSize && stsz.size() - 12 < static_cast<off_t>(samples) * 4) return false;
    if (fixedSize && (fixedSize <= 4 || fixedSize > writer::index::kMaxSample)) return false;

    if (!reader.read(head, 8, stsc.payload)) return false;
    const uint32_t stscCount = word(head + 4);
    if (stscCount == 0 || stscCount > samples ||
        stsc.size() - 8 < static_cast<off_t>(stscCount) * 12) return false;

    if (!reader.read(head, 8, chunkOffsets.payload)) return false;
    const uint32_t chunkCount = word(head + 4);
    const off_t offsetStride = co64 ? 8 : 4;
    if (chunkCount == 0 || chunkCount > samples ||
        chunkOffsets.size() - 8 < static_cast<off_t>(chunkCount) * offsetStride) return false;

    struct StscRun {
        uint32_t firstChunk;
        uint32_t samplesPerChunk;
    };
    std::vector<StscRun> runs(stscCount);
    {
        uint8_t buf[12 * 128];
        uint32_t idx = 0;
        while (idx < stscCount) {
            const uint32_t batch = std::min<uint32_t>(stscCount - idx, 128);
            if (!reader.read(buf, batch * 12, stsc.payload + 8 + static_cast<off_t>(idx) * 12)) return false;
            for (uint32_t i = 0; i < batch; ++i) {
                const uint32_t first = word(buf + i * 12);
                const uint32_t perChunk = word(buf + i * 12 + 4);
                const uint32_t descIdx = word(buf + i * 12 + 8);
                if (first == 0 || first > chunkCount || perChunk == 0 || perChunk > samples || descIdx != 1)
                    return false;
                if ((idx + i == 0 && first != 1) || (idx + i > 0 && first <= runs[idx + i - 1].firstChunk))
                    return false;
                runs[idx + i] = {first, perChunk};
            }
            idx += batch;
        }
    }

    std::vector<uint32_t> sizes;
    if (!fixedSize) {
        sizes.resize(samples);
        uint8_t buf[1024];
        uint32_t idx = 0;
        while (idx < samples) {
            const uint32_t batch = std::min<uint32_t>(samples - idx, sizeof(buf) / 4);
            if (!reader.read(buf, batch * 4, stsz.payload + 12 + static_cast<off_t>(idx) * 4)) return false;
            for (uint32_t i = 0; i < batch; ++i) {
                const uint32_t sz = word(buf + i * 4);
                if (sz <= 4 || sz > writer::index::kMaxSample) return false;
                sizes[idx + i] = sz;
            }
            idx += batch;
        }
    }

    std::vector<std::pair<off_t, off_t>> chunkSpans;
    chunkSpans.reserve(chunkCount);
    bool monotonicChunks = true;
    off_t prevChunkEnd = layout.payload;
    uint32_t sampleIdx = 0, runIdx = 0;
    uint8_t offBuf[1024];
    uint32_t chunkIdx = 0;
    while (chunkIdx < chunkCount) {
        const uint32_t batch = std::min<uint32_t>(chunkCount - chunkIdx, sizeof(offBuf) / offsetStride);
        if (!reader.read(offBuf, batch * offsetStride,
                         chunkOffsets.payload + 8 + static_cast<off_t>(chunkIdx) * offsetStride))
            return false;
        for (uint32_t i = 0; i < batch; ++i) {
            const uint32_t oneBasedChunk = chunkIdx + i + 1;
            while (runIdx + 1 < runs.size() && oneBasedChunk >= runs[runIdx + 1].firstChunk) ++runIdx;
            const uint32_t perChunk = runs[runIdx].samplesPerChunk;
            if (perChunk > samples - sampleIdx) return false;

            const uint64_t rawOffset = co64 ? dword(offBuf + i * 8) : word(offBuf + i * 4);
            if (rawOffset > static_cast<uint64_t>(std::numeric_limits<off_t>::max())) return false;
            const off_t startOffset = static_cast<off_t>(rawOffset);
            if (startOffset < layout.payload || startOffset >= layout.end) return false;

            off_t cursor = startOffset;
            for (uint32_t s = 0; s < perChunk; ++s) {
                const uint32_t sz = fixedSize ? fixedSize : sizes[sampleIdx];
                if (sz > layout.end - cursor) return false;
                if (sampleIdx == 0) firstSample = {cursor, sz};
                if (sampleIdx + 1 == samples) lastSample = {cursor, sz};
                cursor += sz;
                ++sampleIdx;
            }
            if (startOffset < prevChunkEnd) monotonicChunks = false;
            prevChunkEnd = cursor;
            chunkSpans.emplace_back(startOffset, cursor);
        }
        chunkIdx += batch;
    }
    if (sampleIdx != samples) return false;
    if (!monotonicChunks) {
        std::sort(chunkSpans.begin(), chunkSpans.end());
        for (size_t i = 1; i < chunkSpans.size(); ++i) {
            if (chunkSpans[i].first < chunkSpans[i - 1].second) return false;
        }
    }
    return true;
}

}  // namespace

bool verifyDirectPublish(int fd, off_t length, const Layout& layout, bool (*cancelled)()) {
    if (!layout.complete || layout.readable != length || layout.samples == 0 ||
        layout.samples > kMaxDirectSamples || !layout.startsWithSync) {
        return false;
    }
    Reader reader{fd, cancelled};
    Box top;
    if (!top.read(reader, 0, length) || top.type() != "ftyp") return false;
    BoxSpan moov;
    for (unsigned i = 0; top.end < length; ++i) {
        if (i == 1024 || !top.read(reader, top.end, length)) return false;
        if (top.type() == "moov") {
            if (moov.present()) return false;
            moov = {top.payload, top.end};
        }
    }
    if (!moov.present()) return false;

    BoxSpan trak;
    off_t cursor = moov.payload;
    for (unsigned i = 0; cursor < moov.end; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, cursor, moov.end)) return false;
        if (child.type() == "trak") {
            if (trak.present()) return false;
            trak = {child.payload, child.end};
        }
        cursor = child.end;
    }
    if (!trak.present()) return false;

    BoxSpan mdia;
    cursor = trak.payload;
    for (unsigned i = 0; cursor < trak.end; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, cursor, trak.end)) return false;
        if (child.type() == "mdia") {
            if (mdia.present()) return false;
            mdia = {child.payload, child.end};
        }
        cursor = child.end;
    }
    if (!mdia.present()) return false;

    BoxSpan mdhd, minf;
    cursor = mdia.payload;
    for (unsigned i = 0; cursor < mdia.end; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, cursor, mdia.end)) return false;
        if (child.type() == "mdhd") mdhd = {child.payload, child.end};
        else if (child.type() == "minf") minf = {child.payload, child.end};
        cursor = child.end;
    }
    const uint32_t timescale = readMediaTimescale(reader, mdhd);
    if (timescale == 0 || !minf.present()) return false;

    BoxSpan stbl;
    cursor = minf.payload;
    for (unsigned i = 0; cursor < minf.end; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, cursor, minf.end)) return false;
        if (child.type() == "stbl") {
            stbl = {child.payload, child.end};
            break;
        }
        cursor = child.end;
    }
    if (!stbl.present()) return false;

    BoxSpan stsd, stts, ctts, stsc, stsz, stco, co64;
    cursor = stbl.payload;
    for (unsigned i = 0; cursor < stbl.end; ++i) {
        Box child;
        if (i == 1024 || !child.read(reader, cursor, stbl.end)) return false;
        const auto type = child.type();
        if (type == "stsd") stsd = {child.payload, child.end};
        else if (type == "stts") stts = {child.payload, child.end};
        else if (type == "ctts") ctts = {child.payload, child.end};
        else if (type == "stsc") stsc = {child.payload, child.end};
        else if (type == "stsz") stsz = {child.payload, child.end};
        else if (type == "stco") stco = {child.payload, child.end};
        else if (type == "co64") co64 = {child.payload, child.end};
        cursor = child.end;
    }
    if (!stsd.present() || !stts.present() || !stsc.present() || !stsz.present() ||
        (stco.present() == co64.present())) {
        return false;
    }
    if (!verifyVisualSampleEntry(reader, stsd) ||
        !verifySampleTimestamps(reader, layout.samples, timescale, stts, ctts)) {
        return false;
    }
    SampleExtent firstSample{}, lastSample{};
    const bool use64 = co64.present();
    if (!verifyChunkAndSampleExtents(reader, layout, stsz, stsc, use64 ? co64 : stco, use64,
                                     firstSample, lastSample)) {
        return false;
    }
    if (!verifyLengthPrefixedNalus(reader, firstSample)) return false;
    if (layout.samples > 1 && !verifyLengthPrefixedNalus(reader, lastSample)) return false;
    return !reader.failed;
}

}  // namespace evcam::mp4
