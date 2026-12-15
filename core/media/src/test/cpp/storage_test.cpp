#include "playback/mp4.h"
#include "playback/playback_files.h"
#include "playback/storage.h"
#include "playback/staging.h"
#include "recording/segment_space.h"

#include <algorithm>
#include <cassert>
#include <cstdlib>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <limits>
#include <set>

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
    testCleanup(root, recordings);
    testContainer(temp);
    testStaging(fs::path(temp) / "recovery");
    testPublicationProbe(fs::path(temp) / "probe");
    testInterruptedReservation(fs::path(temp) / "reservation");
    testLockedReservation(fs::path(temp) / "locked-reservation");
    fs::remove_all(temp);
}
