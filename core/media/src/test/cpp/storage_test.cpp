#include "playback/playback_files.h"
#include "playback/recovery_file.h"
#include "playback/recovery_samples.h"
#include "playback/staging.h"
#include "recording/segment_space.h"
#include "storage/file_publication.h"
#include "storage/mp4.h"
#include "storage/storage.h"

#include <algorithm>
#include <cassert>
#include <cstdlib>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <limits>
#include <optional>
#include <set>
#include <unistd.h>

namespace fs = std::filesystem;
using evcam::cleanupStorage;
using evcam::deletePlaybackVideo;
using evcam::lockPlaybackVideo;
using evcam::scanPlayback;

namespace {

void put(const fs::path& path, const std::string& contents = "media") {
    std::ofstream out(path, std::ios::binary);
    out << contents;
    out.close();
    assert(out);
}

void testMultipleRoots(const fs::path& base) {
    const auto local = base / "internal/EVCam_Video/recordings";
    const auto usb = base / "usb/EVCam_Video/recordings";
    fs::create_directories(local);
    fs::create_directories(usb);
    const auto first = local / "20250101_000000.mp4";
    const auto second = usb / first.filename();
    put(first, "one");
    put(second, "second");
    put(second.string() + ".lock");
    put(usb / "20250101_000001.mp4.recording");
    const std::vector<std::string> dirs{local, base / "missing/EVCam_Video/recordings", usb, local};
    const std::vector<std::string> selected{second, first};
    for (bool partial : {false, true}) {
        auto files = scanPlayback(dirs, false, partial ? &selected : nullptr);
        assert(files.size() == 2 && files[0].path == first && files[1].path == second);
        assert(!files[0].locked && files[0].length == 3 && files[1].locked && files[1].length == 6);
    }
    const std::vector<std::string> onlyUsb{second};
    const auto delta = scanPlayback(dirs, false, &onlyUsb);
    assert(delta.size() == 1 && delta.front().path == second);
}

void testPlayback(const fs::path& root, const fs::path& recordings) {
    const auto legacy = root / "20240430_1200.mp4";
    const auto bare = root / "20240430_1201";
    const auto video = recordings / "20240229_235959_003.mp4";
    const auto sidecar = recordings / "20240229_235959_003.jpg";
    const auto withoutThumbnail = recordings / "20240228_173045.mp4";
    const auto linkedImage = recordings / "20240228_173045.jpg";
    const auto external = root.parent_path() / "20240430_125959.mp4";
    const auto linked = recordings / "20240430_130000.mp4";
    const auto inProgress = recordings / "20240430_120100.mp4.recording";
    const auto snapshot = root / "20240430_130001_snapshot_002.jpg";
    const auto composite = recordings / "20240430_130000_seg001_composite.mp4";
    const auto oldRootFile = root / "20240430_130001.mp4";
    for (const auto& path : {legacy, bare, video, sidecar, external, inProgress, snapshot, composite,
                             oldRootFile, withoutThumbnail}) put(path);
    put(recordings / "20240430_123000.mp4", "");
    put(recordings / "20240430_123000.jpg");
    put(recordings / "20240430_123100.recording.mp4");
    put(recordings / "20240430_123100_partial.mp4");
    put(recordings / "20240430_123100_01.mp4");
    put(recordings / "20240430_123100_0123.mp4");
    put(recordings / "20240430_123100_001.mp4.tmp");
    put(recordings / "20240431_000000.mp4");
    put(recordings / "20230229_000000.mp4");
    put(recordings / "20240401_240000.mp4");
    put(recordings / "20240401_236000.mp4");
    put(recordings / "20240401_235960.mp4");
    put(recordings / "20240401_2359.mp4");
    put(recordings / "20240401_235900_000.mp4");
    put(root / "20240401_235900_snapshot.jpg", "");
    put(root / "20240401_235900_snapshot_01.jpg");
    put(recordings / "other.mp4");
    fs::create_directory(recordings / "20240430_100000.mp4");
    fs::create_symlink(external, linked);
    fs::create_symlink(external, linkedImage);
    const std::vector<std::string> dirs{root, recordings, root};
    const auto files = scanPlayback(dirs, false);
    std::set<std::string> paths;
    for (const auto& file : files) {
        paths.insert(file.path);
        if (file.path == video) {
            assert(file.key == "20240229_235959_003" && file.length == 5);
            assert(file.thumbnailPath == sidecar && file.thumbnailModified > 0 && file.modified > 0);
        }
    }
    assert(files.size() == 2 && paths == std::set<std::string>({video, withoutThumbnail}));
    const auto photos = scanPlayback(dirs, true);
    assert(photos.size() == 1 && photos.front().path == snapshot);
    assert(fs::exists(bare) && !fs::exists(root / "20240430_1201.mp4"));

    const auto traversal = recordings / ".." / oldRootFile.filename();
    const std::vector<std::string> selected{legacy, linked, external, traversal, inProgress, bare, withoutThumbnail};
    const auto validated = scanPlayback(dirs, false, &selected);
    assert(validated.size() == 1 && validated.front().path == withoutThumbnail && validated.front().thumbnailPath.empty());
    for (const auto& path : {linked, external, traversal, inProgress, bare, snapshot, recordings / "other.mp4",
                             oldRootFile, legacy, composite}) {
        assert(!deletePlaybackVideo(dirs, path) && fs::exists(path));
        assert(!lockPlaybackVideo(dirs, path, true));
    }
    assert(!deletePlaybackVideo({root}, video));
    assert(!deletePlaybackVideo(dirs, recordings / "20240430_123000.mp4"));
    assert(fs::exists(recordings / "20240430_123000.jpg"));
    assert(!lockPlaybackVideo({root}, video, true));
    assert(lockPlaybackVideo(dirs, video, true) && fs::exists(video.string() + ".lock"));
    assert(!deletePlaybackVideo(dirs, video) && fs::exists(video) && fs::exists(sidecar));
    const std::vector<std::string> one{video};
    assert(scanPlayback(dirs, false, &one).front().locked);
    assert(lockPlaybackVideo(dirs, video, false) && !fs::exists(video.string() + ".lock"));
    assert(!scanPlayback(dirs, false, &one).front().locked);
    assert(deletePlaybackVideo(dirs, video));
    assert(!fs::exists(video) && !fs::exists(sidecar));
    const auto marker = withoutThumbnail.string() + ".lock";
    fs::create_symlink(external, marker);
    assert(!lockPlaybackVideo(dirs, withoutThumbnail, false) && fs::is_symlink(marker));
    assert(!deletePlaybackVideo(dirs, withoutThumbnail));
    fs::remove(marker);
    put(marker, "unrelated");
    assert(!lockPlaybackVideo(dirs, withoutThumbnail, false) && fs::file_size(marker) == 9);
    assert(!deletePlaybackVideo(dirs, withoutThumbnail));
    fs::remove(marker);
    assert(deletePlaybackVideo(dirs, withoutThumbnail));
    assert(fs::is_symlink(linkedImage) && fs::exists(external));
    assert(!deletePlaybackVideo(dirs, video));
    assert(fs::exists(legacy) && fs::exists(composite));
}

void testCleanup(const fs::path& root, const fs::path& recordings) {
    const auto oldRootVideo = root / "20240401_000001.mp4";
    const auto protectedFile = recordings / "20240201_000000.mp4";
    const auto protectedImage = recordings / "20240201_000000.jpg";
    const auto oldest = recordings / "20240301_000000.mp4";
    const auto thumb = recordings / "20240301_000000.jpg";
    const auto unrelatedImage = recordings / "20240301_000000.bmp";
    const auto newer = recordings / "20240301_000000_001.mp4";
    const auto later = recordings / "20240301_000100.mp4";
    const auto oldFormat = recordings / "20240301_0000.mp4";
    const auto composite = recordings / "20240301_0000_composite.mp4";
    const auto unrelated = recordings / "family.mp4";
    const auto locked = recordings / "20240101_100000.mp4";
    for (const auto& path : {oldRootVideo, protectedFile, protectedImage, oldFormat,
                             thumb, composite, unrelated, unrelatedImage}) put(path);
    constexpr int64_t megabyte = 1 << 20;
    put(oldest, std::string(4 * megabyte, 'v'));
    put(newer, std::string(2 * megabyte, 'v'));
    put(later, std::string(2 * megabyte, 'v'));
    put(locked, std::string(3 * megabyte, 'v'));
    assert(lockPlaybackVideo({recordings}, locked, true));
    const auto initial = cleanupStorage(recordings, 0);
    assert(initial.count == 0 && initial.available > 0);
    assert(cleanupStorage(recordings, 1).count == 0);
    constexpr auto high = std::numeric_limits<int64_t>::max();
    assert(cleanupStorage(root, high).count == 0 && fs::exists(oldRootVideo));

    // Counting the locked video toward the budget would destroy the rest in vain.
    assert(cleanupStorage(recordings, initial.available + 9 * megabyte, protectedFile).count == 0);
    assert(fs::exists(oldest) && fs::exists(newer) && fs::exists(later));
    // A mux-side recheck on a stale plan cannot walk or reclaim the library.
    assert(!evcam::writer::checkSpace(recordings, initial.available + megabyte, false, protectedFile));
    assert(fs::exists(oldest) && fs::exists(thumb));
    // Freeing the first eligible video satisfies the actual filesystem reserve.
    const auto first = cleanupStorage(recordings, initial.available + megabyte, protectedFile);
    assert(first.count == 1 && first.bytes == 4 * megabyte + 5);
    assert(first.available >= initial.available + megabyte);
    assert(!fs::exists(oldest) && !fs::exists(thumb) && fs::exists(newer) && fs::exists(later));
    assert(fs::exists(locked) && fs::exists(locked.string() + ".lock"));
    assert(cleanupStorage(recordings, high, protectedFile).count == 0);
    // Cold start: the latest valid video is protected even without a callback path.
    assert(lockPlaybackVideo({recordings}, protectedFile, true));
    const auto available = cleanupStorage(recordings, 0).available;
    assert(cleanupStorage(recordings, available + 3 * megabyte).count == 0);
    const auto rest = cleanupStorage(recordings, available + megabyte);
    assert(rest.count == 1 && rest.bytes == 2 * megabyte);
    assert(!fs::exists(newer) && fs::exists(later));
    std::vector<std::string> removed;
    assert(evcam::takeRemovedVideos(removed) && removed == std::vector<std::string>({oldest, newer}));
    assert(evcam::takeRemovedVideos(removed) && removed.empty());
    for (const auto& path : {protectedFile, protectedImage, oldFormat, composite, unrelated, unrelatedImage,
                             recordings / "20240430_120100.mp4.recording", recordings / "20240430_130000.mp4"})
        assert(fs::exists(path));

    const auto other = root.parent_path() / "alias" / "EVCam_Video";
    fs::create_directories(other);
    const auto redirect = other / "recordings";
    fs::create_directory_symlink(recordings, redirect);
    assert(cleanupStorage(redirect, high).count == 0);
    assert(!deletePlaybackVideo({redirect}, redirect / protectedFile.filename()));
    assert(fs::exists(protectedFile));
}

std::string word(uint32_t value) {
    return {static_cast<char>(value >> 24), static_cast<char>(value >> 16),
            static_cast<char>(value >> 8), static_cast<char>(value)};
}

std::string box(const std::string& type, const std::string& payload) {
    return word(8 + payload.size()) + type + payload;
}

std::string completeMovie() {
    const auto ftyp = box("ftyp", "isom" + word(0));
    const auto sizes = box("stsz", word(0) + word(0) + word(2) + word(7) + word(8));
    const auto movie = box("moov", box("trak", box("mdia", box("minf", box("stbl", sizes)))));
    return ftyp + movie + box("mdat", "123456712345678");
}

void testContainer(const fs::path& scratch) {
    const auto path = scratch / "container";
    const auto inspect = [&](const std::string& bytes) {
        put(path, bytes);
        const auto fd = open(path.c_str(), O_RDONLY);
        assert(fd >= 0);
        auto layout = evcam::mp4::inspect(fd, bytes.size());
        close(fd);
        return layout;
    };
    const auto ftyp = box("ftyp", "isom" + word(0));
    const auto sizes = box("stsz", word(0) + word(0) + word(2) + word(7) + word(8));
    const auto bytes = completeMovie();
    const auto good = inspect(bytes);
    assert(good.complete && good.startsWithSync && good.samples == 2 && good.end - good.payload == 15);
    const auto syncFirst = box("stss", word(0) + word(1) + word(1));
    const auto withStss = ftyp + box("moov", box("trak", box("mdia", box("minf", box("stbl", sizes + syncFirst))))) +
                          box("mdat", "123456712345678");
    assert(inspect(withStss).complete && inspect(withStss).startsWithSync);
    const auto syncSecond = box("stss", word(0) + word(1) + word(2));
    const auto missingOpeningSync = ftyp + box("moov", box("trak", box("mdia", box("minf", box("stbl", sizes + syncSecond))))) +
                                    box("mdat", "123456712345678");
    assert(!inspect(missingOpeningSync).complete && !inspect(missingOpeningSync).startsWithSync);
    const auto twoTracks = ftyp + box("moov", box("trak", box("mdia", box("minf", box("stbl", sizes)))) +
                                      box("trak", box("mdia", box("minf", box("stbl", sizes))))) +
                           box("mdat", "123456712345678");
    assert(!inspect(twoTracks).complete);
    const auto shortRead = inspect(bytes.substr(0, bytes.size() - 3));
    assert(!shortRead.complete && shortRead.samples == 2 && shortRead.end - shortRead.payload == 12);
    const auto interrupted = inspect(ftyp + box("free", "reserved") + word(1) + "mdat" + word(0) + word(0) + "data");
    assert(!interrupted.complete && !interrupted.samples && interrupted.end - interrupted.payload == 4);
    assert(!inspect("not a movie").payload);
    assert(!inspect(ftyp + word(4) + "mdat").payload);
    assert(!inspect(ftyp + word(1) + "mdat" + word(0)).payload);
    assert(!inspect(bytes + box("mdat", "extra")).payload);
    const auto tail = inspect(bytes + "partial");
    assert(!tail.complete && tail.readable == static_cast<off_t>(bytes.size()));
    assert(!inspect(ftyp + box("moov", "bad") + box("mdat", "data")).complete);
    // Minimal synthetic movies without stsd/stts/stsc/stco must fall back rather than direct-publish.
    {
        put(path, bytes);
        const int fd = open(path.c_str(), O_RDONLY);
        assert(fd >= 0);
        assert(!evcam::mp4::verifyDirectPublish(fd, bytes.size(), good));
        close(fd);
    }
}

std::string halfWordBytes(uint16_t value) {
    return {static_cast<char>(value >> 8), static_cast<char>(value)};
}

std::string visualEntryBox(const std::string& codec, uint16_t width, uint16_t height,
                           const std::string& configBox) {
    std::string payload(78, '\0');
    payload[24] = static_cast<char>(width >> 8);
    payload[25] = static_cast<char>(width);
    payload[26] = static_cast<char>(height >> 8);
    payload[27] = static_cast<char>(height);
    payload += configBox;
    return box(codec, payload);
}

void testDirectPublishVerification(const fs::path& scratch) {
    const auto path = scratch / "direct.mp4.recording";
    const auto checkDirect = [&](const std::string& bytes) {
        put(path, bytes);
        const int fd = open(path.c_str(), O_RDONLY);
        assert(fd >= 0);
        const auto layout = evcam::mp4::inspect(fd, bytes.size());
        const bool ok = evcam::mp4::verifyDirectPublish(fd, bytes.size(), layout);
        close(fd);
        return ok;
    };

    const auto ftyp = box("ftyp", "mp42" + word(0));
    // Sample 1: two length-prefixed HEVC NALUs (IDR + slice). Sample 2: one P-slice NALU.
    const std::string s1 = word(3) + std::string("\x26\x01\xaa", 3) + word(4) + std::string("\x02\x01\xbb\xcc", 4);
    const std::string s2 = word(5) + std::string("\x02\x01\x11\x22\x33", 5);
    const std::string s3 = word(4) + std::string("\x02\x01\x44\x55", 4);
    const auto mdat = box("mdat", s1 + s2 + s3);
    const off_t mdatPayload = static_cast<off_t>(ftyp.size() + 8);

    const auto mdhd = box("mdhd", word(0) + word(0) + word(0) + word(90'000) + word(9'000) + word(0));
    const auto hvcC = box("hvcC", std::string(24, '\x01'));
    const auto stsdHevc = box("stsd", word(0) + word(1) + visualEntryBox("hvc1", 1920, 1536, hvcC));
    const auto stts = box("stts", word(0) + word(1) + word(3) + word(3'000));
    const auto stss = box("stss", word(0) + word(1) + word(1));
    // Chunk 1 holds 2 samples (s1, s2), Chunk 2 holds 1 sample (s3).
    const auto stsc = box("stsc", word(0) + word(2) +
                                  word(1) + word(2) + word(1) +
                                  word(2) + word(1) + word(1));
    const auto stsz = box("stsz", word(0) + word(0) + word(3) +
                                  word(s1.size()) + word(s2.size()) + word(s3.size()));
    const auto stco = box("stco", word(0) + word(2) +
                                  word(mdatPayload) +
                                  word(mdatPayload + s1.size() + s2.size()));
    const auto makeMovie = [&](const std::string& stblChildren, const std::string& customMdat = {}) {
        const auto& media = customMdat.empty() ? mdat : customMdat;
        const auto stbl = box("stbl", stblChildren);
        const auto mdia = box("mdia", mdhd + box("minf", stbl));
        return ftyp + media + box("moov", box("trak", mdia));
    };

    // Valid HEVC and 64-bit co64 AVC segments pass direct verification.
    assert(checkDirect(makeMovie(stsdHevc + stts + stss + stsc + stsz + stco)));
    const auto avcC = box("avcC", std::string(10, '\x01'));
    const auto stsdAvc = box("stsd", word(0) + word(1) + visualEntryBox("avc1", 1920, 1080, avcC));
    const auto co64 = box("co64", word(0) + word(2) +
                                  word(0) + word(mdatPayload) +
                                  word(0) + word(mdatPayload + s1.size() + s2.size()));
    assert(checkDirect(makeMovie(stsdAvc + stts + stss + stsc + stsz + co64)));

    // Strictly increasing ctts passes; backwards or duplicate PTS falls back to remux.
    const auto orderedCtts = box("ctts", word(0) + word(1) + word(3) + word(1'000));
    assert(checkDirect(makeMovie(stsdHevc + stts + orderedCtts + stss + stsc + stsz + stco)));
    const auto reversedCtts = box("ctts", word(0) + word(2) +
                                          word(1) + word(6'000) +
                                          word(2) + word(0));
    assert(!checkDirect(makeMovie(stsdHevc + stts + reversedCtts + stss + stsc + stsz + stco)));

    // Zero-filled unwritten fallocate blocks or corrupted NALU forbidden_zero_bit must be rejected.
    const std::string zeroTail = box("mdat", s1 + s2 + std::string(s3.size(), '\0'));
    assert(!checkDirect(makeMovie(stsdHevc + stts + stss + stsc + stsz + stco, zeroTail)));
    std::string badForbiddenBit = s3;
    badForbiddenBit[4] = static_cast<char>(0x82);
    const std::string badNaluTail = box("mdat", s1 + s2 + badForbiddenBit);
    assert(!checkDirect(makeMovie(stsdHevc + stts + stss + stsc + stsz + stco, badNaluTail)));

    // Overlapping chunks, out-of-bounds chunk offsets, and missing codec CSD must be rejected.
    const auto overlappingStco = box("stco", word(0) + word(2) +
                                             word(mdatPayload) +
                                             word(mdatPayload + s1.size()));
    assert(!checkDirect(makeMovie(stsdHevc + stts + stss + stsc + stsz + overlappingStco)));
    const auto outOfBoundsStco = box("stco", word(0) + word(2) +
                                             word(mdatPayload) +
                                             word(mdatPayload + s1.size() + s2.size() + 1));
    assert(!checkDirect(makeMovie(stsdHevc + stts + stss + stsc + stsz + outOfBoundsStco)));
    const auto missingCsd = box("stsd", word(0) + word(1) + visualEntryBox("hvc1", 1920, 1536, ""));
    assert(!checkDirect(makeMovie(missingCsd + stts + stss + stsc + stsz + stco)));
    (void)halfWordBytes;
}

void testStaging(const fs::path& scratch) {
    const auto root = scratch / "EVCam_Video";
    const auto recordings = root / "recordings";
    fs::create_directories(recordings);
    const auto target = recordings / "20260228_235900.mp4";
    const auto stage = target.string() + ".recording";
    const auto unrelated = scratch / "unrelated";
    put(unrelated);
    put(stage, "staged");
    put(root / "20260101_000000.mp4.recording");
    put(recordings / "20260229_120000.mp4.recording");
    put(recordings / "20260228_1200.mp4.recording");
    put(recordings / "20260228_120000.mp4.recording", "");
    put(recordings / "20260228_120001.mp4.recording.idx");
    put(recordings / "other.mp4.recording");
    fs::create_symlink(unrelated, recordings / "20260228_120002.mp4.recording");
    fs::create_hard_link(unrelated, recordings / "20260228_120003.mp4.recording");
    const auto alias = scratch / "alias" / "EVCam_Video";
    fs::create_directories(alias);
    fs::create_directory_symlink(recordings, alias / "recordings");
    const std::vector<std::string> dirs{root, recordings, alias / "recordings"};
    assert(evcam::activateStaging(target));
    assert(!evcam::activateStaging(target));
    assert(!lockPlaybackVideo(dirs, target, true));
    const auto marker = target.string() + ".lock";
    assert(!fs::exists(marker));
    put(marker, "");  // A prior installation protected this unfinished clip.
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    evcam::retireStaging(target);
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        assert(file.name == "20260228_235900.mp4");
        // A collision created after validation must survive unchanged.
        const int fd = openat(file.directory, file.name.c_str(), O_WRONLY | O_CREAT | O_EXCL, 0600);
        assert(fd >= 0 && write(fd, "new", 3) == 3);
        close(fd);
        assert(!file.publish(file.source));
    });
    assert(fs::file_size(target) == 3 && fs::file_size(stage) == 6);
    assert(!lockPlaybackVideo(dirs, target, false) && fs::exists(marker));
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    fs::remove(target);
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        const auto path = file.name + ".recording";
        const int fd = openat(file.directory, path.c_str(), O_WRONLY | O_APPEND);
        assert(fd >= 0 && write(fd, "!", 1) == 1);
        close(fd);
        assert(!file.publish(file.source));
    });
    assert(!fs::exists(target) && fs::file_size(stage) == 7);
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) { assert(file.publish(file.source)); });
    assert(fs::file_size(target) == 7 && !fs::exists(stage) && fs::exists(marker));
    assert(!deletePlaybackVideo(dirs, target) && fs::exists(target));
    assert(lockPlaybackVideo(dirs, target, false) && deletePlaybackVideo(dirs, target));
    assert(fs::file_size(unrelated) == 5 && fs::is_symlink(recordings / "20260228_120002.mp4.recording"));
}

void testPreemptedRecovery(const fs::path& scratch) {
    using evcam::recovery::Descriptor;
    using evcam::recovery::Pause;
    using evcam::recovery::RepairFile;
    const auto dir = scratch / "EVCam_Video" / "recordings";
    fs::create_directories(dir);
    const std::vector<std::string> dirs{dir};
    const auto target = (dir / "20260228_235910.mp4").string();
    const auto stage = target + ".recording";
    const auto index = stage + ".idx";
    const auto finalized = dir / "20260228_235909.mp4";
    put(finalized, completeMovie());
    // One-byte NALs have the same four-byte prefix in MP4 and Annex B.
    const uint8_t sample[] = {0, 0, 0, 1, 0x65};
    const std::string bytes(reinterpret_cast<const char*>(sample), sizeof(sample));
    put(stage, "x" + bytes + bytes);
    put(target + ".lock", "");
    {
        Descriptor journal(open(index.c_str(), O_WRONLY | O_CREAT | O_EXCL, 0600));
        assert(evcam::writer::writeRecoverySample(journal.fd, 0, true, sample, sizeof(sample)));
        assert(evcam::writer::writeRecoverySample(journal.fd, 1000, true, sample, sizeof(sample)));
    }
    {
        Pause retiring;
        {
            Pause starting;
            Descriptor video(open(finalized.c_str(), O_RDONLY));
            assert(!evcam::mp4::inspect(video.fd, fs::file_size(finalized), Pause::active).payload);
            // Writer validation and foreground scans remain available.
            assert(evcam::mp4::inspect(video.fd, fs::file_size(finalized)).complete);
            const auto files = scanPlayback(dirs, false);
            assert(files.size() == 1 && files.front().path == finalized);
        }
        evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    }

    struct Aborted {};
    try {
        evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
            const auto path = file.root + '/' + file.name;
            assert(!evcam::activateStaging(path));
            Descriptor journal(open((path + ".recording.idx").c_str(), O_RDONLY));
            evcam::mp4::Layout layout;
            layout.payload = 1;
            layout.end = file.original.st_size;
            std::optional<Pause> writer;
            RepairFile output(file);
            assert(output.fd() >= 0);
            const auto count = evcam::recovery::replaySamples(file.source, layout, journal.fd,
                [&](const uint8_t* data, const evcam::writer::RecoverySample& record) {
                    assert(!writer);
                    assert(write(output.fd(), data, record.size) == static_cast<ssize_t>(record.size));
                    writer.emplace();  // Start while this file is already being remuxed.
                    return true;
                });
            assert(count == 0 && writer);
            assert(output.publish().error == ECANCELED);
            assert(file.publish(file.source).error == ECANCELED);
            throw Aborted{};
        });
        assert(false);
    } catch (const Aborted&) {
        assert(!fs::exists(target) && fs::file_size(stage) == 1 + 2 * sizeof(sample));
        assert(fs::file_size(index) == 2 * evcam::writer::kRecoverySampleRecordBytes);
        for (const auto& item : fs::directory_iterator(dir))
            assert(item.path().string().find(".repair-") == std::string::npos);
    }

    // An interrupted visitor must release the claim. Retry from the original
    // journal rather than accepting the partial output as a completed segment.
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        Descriptor journal(openat(file.directory, (file.name + ".recording.idx").c_str(), O_RDONLY));
        evcam::mp4::Layout layout;
        layout.payload = 1;
        layout.end = file.original.st_size;
        RepairFile output(file);
        const auto count = evcam::recovery::replaySamples(file.source, layout, journal.fd,
            [&](const uint8_t* data, const evcam::writer::RecoverySample& record) {
                return write(output.fd(), data, record.size) == static_cast<ssize_t>(record.size);
            });
        assert(count == 2 && output.publish());
    });
    assert(!fs::exists(stage) && fs::file_size(target) == 2 * sizeof(sample));
    assert(fs::exists(target + ".lock"));
}

void testPublicationProbe(const fs::path& scratch) {
    const auto dir = scratch / "recordings";
    const auto alias = scratch / "alias";
    fs::create_directories(dir);
    fs::create_directory_symlink(dir, alias);
    const auto unrelated = dir / ".evcam-other.tmp";
    put(unrelated, "unrelated");
    assert(evcam::writer::probePublication(dir.c_str()));
    assert(!evcam::writer::probePublication(alias.c_str()));
    assert(!evcam::writer::probePublication((scratch / "missing").c_str()) && errno == ENOENT);
    assert(fs::file_size(unrelated) == 9 && fs::remove(unrelated));
    assert(fs::is_empty(dir));
}

void testInterruptedReservation(const fs::path& scratch) {
    const auto recordings = scratch / "EVCam_Video" / "recordings";
    fs::create_directories(recordings);
    const std::vector<std::string> dirs{recordings};
    const auto stem = (recordings / "20260228_231500").string();
    const auto target = stem + "_999.mp4";
    const auto stage = target + ".recording";
    const auto index = stage + ".idx";
    const auto bytes = completeMovie();
    put(target, "");
    put(stage, bytes);
    put(index, "index");
    put(stem + "_001.mp4", "finished");
    put(stem + "_002.mp4.lock", "");
    put(stem + "_003.mp4.recording", "");
    put(stem + "_004.mp4.recording.idx", "journal");
    put(stem + "_005.jpg", "thumbnail");
    const auto active = stem + "_006.mp4";
    assert(evcam::activateStaging(active));
    put(stem + "_007.mp4", "");
    fs::create_symlink(target, stem + "_008.mp4");
    const auto recovered = stem + "_009.mp4";

    // 在写录像即使已产生空占位，也不能被恢复线程抢走。
    assert(evcam::activateStaging(target));
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    evcam::retireStaging(target);
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        assert(file.name == "20260228_231500_999.mp4");
        assert(evcam::mp4::inspect(file.source, file.original.st_size).complete);
        assert(file.publish(file.source));
        assert(file.name == "20260228_231500_999.mp4");
    });
    evcam::retireStaging(active);
    assert(!fs::exists(stage) && fs::file_size(index) == 5 && fs::file_size(target) == 0);
    assert(fs::file_size(stem + "_001.mp4") == 8 && fs::file_size(stem + "_002.mp4.lock") == 0);
    assert(fs::file_size(stem + "_003.mp4.recording") == 0 && fs::file_size(stem + "_004.mp4.recording.idx") == 7);
    assert(fs::file_size(stem + "_005.jpg") == 9 && !fs::exists(active));
    assert(fs::file_size(stem + "_007.mp4") == 0 && fs::is_symlink(stem + "_008.mp4"));
    const std::vector<std::string> selected{target, recovered};
    const auto files = scanPlayback(dirs, false, &selected);
    assert(files.size() == 1 && files.front().path == recovered && !files.front().locked);
    assert(fs::file_size(recovered) == bytes.size() && deletePlaybackVideo(dirs, recovered));
    assert(!deletePlaybackVideo(dirs, target) && !lockPlaybackVideo(dirs, target, true));
}

void testLockedReservation(const fs::path& scratch) {
    const auto recordings = scratch / "EVCam_Video" / "recordings";
    fs::create_directories(recordings);
    const std::vector<std::string> dirs{recordings};
    const auto stem = (recordings / "20260228_234500").string();
    const auto target = stem + ".mp4";
    const auto stage = target + ".recording";
    const auto marker = target + ".lock";
    const auto recovered = stem + "_001.mp4";
    put(target, "");
    put(stage, "unfinished");
    put(marker, "");

    // 链接不能被当作发布中断的空占位。
    fs::create_hard_link(target, scratch / "linked");
    fs::create_symlink(target, stem + "_002.mp4");
    put(stem + "_002.mp4.recording", "other");
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    fs::remove(scratch / "linked");

    // 验证期间原目标变成成片时，既不发布，也不遗留后缀锁。
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        const int fd = openat(file.directory, file.name.c_str(), O_WRONLY);
        assert(fd >= 0 && write(fd, "new", 3) == 3);
        close(fd);
        assert(!file.publish(file.source));
    });
    assert(fs::file_size(target) == 3 && fs::file_size(stage) == 10 && fs::exists(marker));
    assert(!fs::exists(recovered) && !fs::exists(recovered + ".lock"));
    put(target, "");

    // 重封装成功后，锁定状态跟随新成片；原名仍可用于索引清理。
    const auto repair = target + ".repair";
    const auto bytes = completeMovie();
    put(repair, bytes);
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        const auto path = file.name + ".repair";
        const int output = openat(file.directory, path.c_str(), O_RDWR);
        assert(output >= 0 && file.publish(output, path.c_str()));
        close(output);
        assert(file.name == "20260228_234500.mp4");
    });
    assert(!fs::exists(repair) && !fs::exists(stage) && fs::file_size(recovered) == bytes.size());
    const auto files = scanPlayback(dirs, false);
    assert(files.size() == 1 && files.front().path == recovered && files.front().locked);
    assert(!deletePlaybackVideo(dirs, recovered));
    assert(lockPlaybackVideo(dirs, recovered, false) && deletePlaybackVideo(dirs, recovered));
    assert(fs::file_size(target) == 0 && fs::file_size(marker) == 0);
    assert(fs::is_symlink(stem + "_002.mp4") && fs::file_size(stem + "_002.mp4.recording") == 5);
}

}  // namespace

int main() {
    char scratch[] = "/dev/shm/evcam-storage-XXXXXX";
    const char* temp = mkdtemp(scratch);
    assert(temp);
    const fs::path root = fs::path(temp) / "EVCam_Video";
    const auto recordings = root / "recordings";
    fs::create_directories(recordings);
    testPlayback(root, recordings);
    testMultipleRoots(temp);
    testCleanup(root, recordings);
    testContainer(temp);
    testDirectPublishVerification(temp);
    testStaging(fs::path(temp) / "recovery");
    testPreemptedRecovery(fs::path(temp) / "preempted");
    testPublicationProbe(fs::path(temp) / "probe");
    testInterruptedReservation(fs::path(temp) / "reservation");
    testLockedReservation(fs::path(temp) / "locked-reservation");
    fs::remove_all(temp);
}
