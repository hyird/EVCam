// Standalone test executable: keep the file operations and assertions in release builds.
#ifdef NDEBUG
#undef NDEBUG
#endif

#include "playback/playback_files.h"
#include "playback/recovery_file.h"
#include "playback/staging.h"
#include "playback/recovery_samples.h"
#include "recording/recording_health.h"
#include "recording/sample_queue.h"
#include "recording/segment_budget.h"
#include "recording/segment_finalizer.h"
#include "recording/segment_preparation.h"
#include "recording/segment_timeline.h"
#include "storage/file_publication.h"
#include "storage/mp4.h"
#include "storage/recovery_index.h"
#include "storage/segment_file.h"

#include <cassert>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <latch>
#include <memory>
#include <stdexcept>
#include <string>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
#include <utility>
#include <vector>

// 只在指定的提交边界注入系统故障。目录项、硬链接、占位和锁均使用真实文件系统。
extern "C" int renameat2(int, const char*, int, const char*, unsigned int) noexcept {
    errno = ENOSYS;
    return -1;
}

static int linkError = ENOSYS;
static bool replaceSource = false;
enum class Interruption { None, BeforeLink, AfterLink, LostAcknowledgement };
static Interruption interruption = Interruption::None;
extern "C" int linkat(int dir, const char* source, int destination, const char* target, int flags) noexcept {
    if (interruption == Interruption::BeforeLink) _exit(42);
    if (!linkError) {
        const int result = static_cast<int>(syscall(SYS_linkat, dir, source, destination, target, flags));
        if (!result && interruption == Interruption::AfterLink) _exit(42);
        if (!result && interruption == Interruption::LostAcknowledgement) {
            errno = EIO;
            return -1;
        }
        return result;
    }
    if (replaceSource) {
        assert(renameat(dir, source, dir, "original") == 0);
        const int other = openat(dir, source, O_CREAT | O_EXCL | O_WRONLY, 0600);
        assert(other >= 0 && write(other, "X", 1) == 1 && close(other) == 0);
    }
    errno = linkError;
    return -1;
}

struct SyncFault {
    int error = 0;
    const char* installed = nullptr;
    nlink_t links = 0;
    const char* retired = nullptr;
};
static thread_local SyncFault directoryFault;

extern "C" int fsync(int fd) {
    struct stat info{};
    if (directoryFault.error && fstat(fd, &info) == 0 && S_ISDIR(info.st_mode) &&
        (!directoryFault.installed || (lstat(directoryFault.installed, &info) == 0 && info.st_size > 0 &&
                                       info.st_nlink == directoryFault.links)) &&
        (!directoryFault.retired || (lstat(directoryFault.retired, &info) != 0 && errno == ENOENT))) {
        errno = directoryFault.error;
        return -1;
    }
    return static_cast<int>(syscall(SYS_fsync, fd));
}

namespace {

using evcam::PublishedSegment;
using evcam::RecordingFault;
using evcam::RecordingStage;
using evcam::SegmentIdentity;
using evcam::SegmentPhase;
using evcam::SegmentTransaction;
using evcam::writer::SegmentFile;
using evcam::writer::SegmentPreparation;
using evcam::writer::SegmentTimeline;
using evcam::RecordingPtsUs;
using evcam::SegmentPtsUs;
using evcam::WallMs;
using namespace std::chrono_literals;
using Action = SegmentTimeline::Action;

void rotatesOnlyAtSyncWithoutDrifting() {
    SegmentTimeline timeline(WallMs{55500}, 60s, 25);
    auto sample = timeline.next(RecordingPtsUs{}, false);
    assert(sample.action == Action::Skip && sample.requestSync);
    sample = timeline.next(RecordingPtsUs{230400}, true);
    assert(sample.action == Action::Start && sample.wallMs == WallMs{55730} && sample.presentationUs == SegmentPtsUs{});
    assert(timeline.remainingMs(sample.wallMs) == 4270ms);
    assert(timeline.remainingMs(WallMs{60301}) == 0ms);

    // A keyframe just before the wall-clock boundary stays in the old file.
    sample = timeline.next(RecordingPtsUs{4460ms}, true);
    assert(sample.action == Action::Append && sample.requestSync);
    sample = timeline.next(RecordingPtsUs{4500ms}, false);
    assert(sample.action == Action::Append && sample.presentationUs == SegmentPtsUs{4269600});
    sample = timeline.next(RecordingPtsUs{4713223}, true);
    assert(sample.action == Action::Start && sample.wallMs == WallMs{60213} && sample.presentationUs == SegmentPtsUs{});
    sample = timeline.next(RecordingPtsUs{4813223}, false);
    assert(sample.presentationUs == SegmentPtsUs{100ms});
    assert(timeline.next(RecordingPtsUs{64499999}, true).action == Action::Append);
    assert(timeline.next(RecordingPtsUs{64500ms}, true).action == Action::Start);

    // A stall can skip multiple buckets; do not rotate repeatedly to catch up.
    assert(timeline.next(RecordingPtsUs{245s}, true).action == Action::Start);
    assert(timeline.next(RecordingPtsUs{246s}, true).action == Action::Append);
    timeline.requireSync();
    assert(timeline.next(RecordingPtsUs{247s}, false).action == Action::Skip);
    assert(timeline.next(RecordingPtsUs{248s}, true).action == Action::Start);
}

void presentationSurvivesMuxRoundingWithoutShiftingLaterFrames() {
    SegmentTimeline timeline(WallMs{}, 60s, 30);
    constexpr RecordingPtsUs start{123456};
    assert(timeline.next(start, true).presentationUs == SegmentPtsUs{});
    SegmentPtsUs previous{};
    // Duplicate, one microsecond apart, slightly reversed, then a real capture gap.
    for (const int64_t delta : {33333, 33333, 33334, 33289, 33410, 75201, 509300}) {
        const auto sample = timeline.next(start + std::chrono::microseconds{delta}, false);
        assert(sample.action == Action::Append);
        // Even after the muxer's duration adjustment, retain a distinct 90 kHz tick.
        const auto ticks = [](SegmentPtsUs us) { return (us.count() * 9 + 50) / 100; };
        assert(ticks(sample.presentationUs) > ticks(previous + 100us));
        if (delta >= 75201) assert(sample.presentationUs == SegmentPtsUs{delta});
        previous = sample.presentationUs;
    }
    const auto rotated = timeline.next(RecordingPtsUs{60s}, true);
    assert(rotated.action == Action::Start && rotated.presentationUs == SegmentPtsUs{});
    assert(timeline.next(RecordingPtsUs{60016240}, false).presentationUs == SegmentPtsUs{16240});
}

void durationChangesFromTheOpeningSync() {
    SegmentTimeline timeline(WallMs{58000}, 60s, 25);
    assert(timeline.next(RecordingPtsUs{}, true).action == Action::Start);
    assert(timeline.next(RecordingPtsUs{2s}, false).action == Action::Append);
    assert(timeline.next(RecordingPtsUs{2120ms}, true).action == Action::Start);
    timeline.setDurationAtStart(30s);
    assert(timeline.next(RecordingPtsUs{31999999}, true).action == Action::Append);
    assert(timeline.next(RecordingPtsUs{32s}, true).action == Action::Start);
    timeline.setDurationAtStart(120s);
    // Align to the new wall bucket, not 120 seconds after the late keyframe.
    assert(timeline.next(RecordingPtsUs{61999999}, true).action == Action::Append);
    assert(timeline.next(RecordingPtsUs{62s}, true).action == Action::Start);
    assert(timeline.next(RecordingPtsUs{122s}, true).action == Action::Append);
}

void budgetsActualRateWithoutExtrapolatingOneKeyframe() {
    using evcam::writer::observedRate;
    using evcam::writer::spaceTarget;
    const auto configured = spaceTarget(8000000, 60000, 0, 0);
    assert(configured > 60000000);  // No rolling deletion still needs room to record.
    assert(spaceTarget(8000000, 60000, 0, observedRate(5000000, 5000000)) == configured);
    assert(spaceTarget(8000000, 60000, 0, observedRate(2000000, 1000)) == configured);
    const auto rate = observedRate(10000000, 5000000);
    const auto measured = spaceTarget(8000000, 60000, 0, rate);
    assert(measured > 120000000);
    assert(spaceTarget(8000000, 60000, 0, rate, 5000) == measured + 11250000);
    assert(spaceTarget(8000000, 60000, 1LL << 32, rate) == measured + (1LL << 32));
    assert(spaceTarget(INT32_MAX, INT64_MAX, INT64_MAX, INT64_MAX, 1000000) == INT64_MAX);
}

void firstFailureBelongsToOneRecording() {
    using evcam::RecordingFault;
    using evcam::RecordingStage;
    RecordingFault storage;
    storage.record(RecordingStage::Sync, "volume removed");
    storage.record(RecordingStage::Drain, "no EOS");
    RecordingFault encoder;
    assert(encoder.stage() == RecordingStage::None && encoder.message().empty());
    encoder.record(RecordingStage::Codec, "unexpected output");
    assert(storage.stage() == RecordingStage::Sync && storage.message() == "volume removed");
    assert(encoder.stage() == RecordingStage::Codec && encoder.message() == "unexpected output");
}

void createMarker(const std::string& path, char value) {
    const int fd = open(path.c_str(), O_CREAT | O_WRONLY | O_EXCL, 0600);
    assert(fd >= 0 && write(fd, &value, 1) == 1);
    assert(close(fd) == 0);
}

void checkMarkerAndRemove(const std::string& path, char expected) {
    const int fd = open(path.c_str(), O_RDONLY);
    char bytes[2];
    assert(fd >= 0 && read(fd, bytes, sizeof(bytes)) == 1 && bytes[0] == expected);
    assert(close(fd) == 0);
    assert(unlink(path.c_str()) == 0);
}

void preservesPriorAndConcurrentRecordings() {
    char directory[] = "evcam-segments-XXXXXX";
    assert(mkdtemp(directory));
    std::tm local{};
    local.tm_year = 125;
    local.tm_mon = 2;
    local.tm_mday = 18;
    local.tm_hour = 15;
    local.tm_min = 4;
    local.tm_sec = 7;
    local.tm_isdst = -1;
    const int64_t wallMs = std::mktime(&local) * 1000LL + 990;
    const std::string stem = std::string(directory) + "/20250318_150407";
    createMarker(stem + ".mp4", 'A');
    createMarker(stem + "_001.mp4.recording", 'B');
    {
        SegmentFile current;
        assert(current.create(directory, wallMs));
        assert(current.path() == stem + "_002.mp4");
        assert(write(current.fd(), "C", 1) == 1);
        createMarker(current.path(), 'D');  // Appeared after the muxer opened.
        assert(current.publish());
        assert(current.path() == stem + "_003.mp4");
        assert(access((stem + "_002.mp4.recording").c_str(), F_OK) != 0);
        SegmentFile aborted;
        assert(aborted.create(directory, wallMs));
        assert(aborted.path() == stem + "_004.mp4");
    }
    checkMarkerAndRemove(stem + ".mp4", 'A');
    checkMarkerAndRemove(stem + "_001.mp4.recording", 'B');
    checkMarkerAndRemove(stem + "_002.mp4", 'D');
    checkMarkerAndRemove(stem + "_003.mp4", 'C');
    assert(rmdir(directory) == 0);  // No staging or final file from the aborted writer.
}

struct RecordingDirectory {
    char root[32] = "evcam-recordings-XXXXXX";
    std::string parent, directory;

    RecordingDirectory() {
        assert(mkdtemp(root));
        parent = std::string(root) + "/EVCam_Video";
        directory = parent + "/recordings";
        assert(mkdir(parent.c_str(), 0700) == 0 && mkdir(directory.c_str(), 0700) == 0);
    }

    ~RecordingDirectory() {
        assert(rmdir(directory.c_str()) == 0);
        assert(rmdir(parent.c_str()) == 0);
        assert(rmdir(root) == 0);
    }
};

constexpr int64_t kWallMs = 1742300000000;
constexpr SegmentIdentity kFirst{0x1'0000'0001LL, 0, 0};
constexpr SegmentIdentity kNext{kFirst.sessionId, 1, 0};
constexpr SegmentIdentity kSwitch{kFirst.sessionId, 1, 0x2'0000'0001LL};

void preparedPairFollowsTheOpeningIdr() {
    RecordingDirectory storage;
    SegmentFile current;
    assert(current.create(storage.directory, kWallMs - 5000));
    SegmentPreparation next;
    assert(!next.due(60000) && next.due(2500) && !next.due(0));
    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    assert(write(current.fd(), "C", 1) == 1);
    next.join();
    assert(!next.due(1000));

    // An independent opener cannot claim either reserved file.
    SegmentFile concurrent;
    assert(concurrent.create(storage.directory, kWallMs));
    const auto suffix = concurrent.path().find("_001.mp4");
    assert(suffix != std::string::npos);
    const auto path = concurrent.path().substr(0, suffix) + ".mp4";
    const auto media = path + ".recording";
    struct stat video{}, index{};
    assert(stat(media.c_str(), &video) == 0 && video.st_size == 0);
    assert(stat((media + ".idx").c_str(), &index) == 0 && index.st_size == 0);
    auto opened = next.take(kNext, storage.directory, kWallMs + 999);
    assert(opened.path() == path);
    struct stat adopted{};
    assert(fstat(opened.fd(), &adopted) == 0 && adopted.st_ino == video.st_ino);
    assert(fstat(opened.indexFd(), &adopted) == 0 && adopted.st_ino == index.st_ino);
    assert(write(opened.fd(), "N", 1) == 1 && opened.publish());
    assert(current.publish());
    checkMarkerAndRemove(path, 'N');
    checkMarkerAndRemove(current.path(), 'C');
    concurrent.discard();

    // An IDR in another second must not inherit the forecast timestamp.
    assert(next.due(2000));
    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    next.join();
    assert(next.take(kNext, storage.directory, kWallMs + 1000).fd() < 0);
    assert(access(media.c_str(), F_OK) != 0 && errno == ENOENT);
    assert(access((media + ".idx").c_str(), F_OK) != 0 && errno == ENOENT);
}

void preparationNeverTransfersAStalePair() {
    RecordingDirectory storage, changed;
    SegmentFile probe;
    assert(probe.create(storage.directory, kWallMs));
    const auto media = probe.path() + ".recording";
    const auto index = media + ".idx";
    probe.discard();
    SegmentPreparation next;
    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    next.join();
    assert(next.take(kNext, changed.directory, kWallMs).fd() < 0);
    assert(access(media.c_str(), F_OK) != 0 && errno == ENOENT);

    // Neither a new destination at the same mount path, a different segment,
    // nor a later writer may claim a stale reservation for the same second.
    for (const auto id : {kSwitch, kFirst, SegmentIdentity{kNext.sessionId + 1, 1, 0}}) {
        next.start(kNext, storage.directory, kWallMs, 1 << 20);
        next.join();
        assert(access(media.c_str(), F_OK) == 0);
        assert(next.take(id, storage.directory, kWallMs).fd() < 0);
        assert(access(index.c_str(), F_OK) != 0 && errno == ENOENT);
    }
    assert(access(media.c_str(), F_OK) != 0 && errno == ENOENT);

    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    next.join();
    assert(unlink(index.c_str()) == 0);
    createMarker(index, 'X');
    assert(next.take(kNext, storage.directory, kWallMs).fd() < 0);
    checkMarkerAndRemove(index, 'X');
    assert(access(media.c_str(), F_OK) != 0 && errno == ENOENT);

    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    next.join();
    const int fd = open(media.c_str(), O_WRONLY);
    assert(fd >= 0 && write(fd, "U", 1) == 1 && close(fd) == 0);
    assert(next.take(kNext, storage.directory, kWallMs).fd() < 0);
    checkMarkerAndRemove(media, 'U');

    // Simulate the mount path being rebound. Release our empty pair through
    // its original directory descriptor without touching either replacement.
    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    next.join();
    const auto old = storage.directory + ".old";
    assert(rename(storage.directory.c_str(), old.c_str()) == 0);
    assert(mkdir(storage.directory.c_str(), 0700) == 0);
    createMarker(media, 'V');
    createMarker(index, 'I');
    assert(next.take(kNext, storage.directory, kWallMs).fd() < 0);
    checkMarkerAndRemove(media, 'V');
    checkMarkerAndRemove(index, 'I');
    assert(rmdir(old.c_str()) == 0);
}

void speculativeFailureAndStopLeaveNoReservation() {
    RecordingDirectory storage;
    SegmentPreparation next;
    next.start(kNext, storage.directory, kWallMs, INT64_MAX);
    next.join();
    assert(!next.due(2000));
    assert(next.take(kNext, storage.directory, kWallMs).fd() < 0);
    assert(next.due(2000));
    next.start(kNext, storage.directory, kWallMs, 1 << 20);
    next.join();
    next.stop();
    {
        SegmentPreparation cancelled;
        cancelled.start(kNext, storage.directory, kWallMs, 1 << 20);
    }
    SegmentFile retry;
    assert(retry.create(storage.directory, kWallMs));
    assert(retry.path().find("_001.mp4") == std::string::npos);
}

// The host has no NDK track. Feed sealed files through the same finalization
// and callback handoff, including real exclusive installation and failures.
struct SealedFile {
    SegmentTransaction transaction;
    SegmentFile file;
    std::vector<uint8_t> thumbnail;
    std::latch* retired = nullptr;

    SealedFile(SegmentIdentity id, const std::string& directory, uint8_t cover)
        : transaction{id, SegmentPhase::Writing}, thumbnail{cover} {
        assert(file.create(directory, kWallMs));
        assert(write(file.indexFd(), &cover, 1) == 1);
    }

    ~SealedFile() {
        if (retired) retired->count_down();
    }

    evcam::writer::FinalizationResult finalize() {
        transaction.phase = SegmentPhase::Publishing;
        const auto result = file.publish();
        if (!result) return {evcam::RecordingStage::Publish, result.operation};
        return {};
    }
};

using Finalizer = evcam::writer::SegmentFinalizer<SealedFile>;

void slowNotificationAllowsWritesButPreservesPublicationOrder() {
    RecordingDirectory storage;
    auto first = std::make_unique<SealedFile>(kFirst, storage.directory, 'A');
    auto next = std::make_unique<SealedFile>(kNext, storage.directory, 'B');
    const auto occupied = first->file.path();
    const auto second = next->file.path();
    createMarker(occupied, 'X');  // Closing must use the actual redirected path.
    assert(write(first->file.fd(), "1", 1) == 1);
    std::latch entered(1), resume(1);
    std::vector<std::pair<std::string, uint8_t>> notices;
    RecordingFault fault;
    Finalizer finalizer(fault, [&](const SegmentTransaction& result, const PublishedSegment* published) {
        assert(result.id == (notices.empty() ? kFirst : kNext));
        assert(result.phase == SegmentPhase::Published && result.fault == RecordingStage::None);
        assert(published && published->identity);
        const auto& path = published->path;
        const auto& cover = published->thumbnail;
        struct stat directory{}, file{};
        assert(stat(storage.directory.c_str(), &directory) == 0 && stat(path.c_str(), &file) == 0);
        assert(*published->identity == evcam::storage::identityOf(directory, file));
        assert(cover.size() == 1);
        if (cover.front() == 'A') {
            entered.count_down();
            resume.wait();
        }
        notices.emplace_back(path, cover.front());
    });
    finalizer.rotate(std::move(first), kNext.destinationId);
    entered.wait();
    assert(!finalizer.failure());
    assert(write(next->file.fd(), "2", 1) == 1);
    assert(access(second.c_str(), F_OK) == -1 && errno == ENOENT);
    resume.count_down();
    finalizer.finish(std::move(next), kNext.destinationId);
    finalizer.finish(nullptr, kNext.destinationId);  // A drain error can call finish before shutdown.
    assert(notices.size() == 2 && notices[0].second == 'A' && notices[1].second == 'B');
    assert(notices[0].first != occupied && notices[1].first == second);
    checkMarkerAndRemove(notices[0].first, '1');
    checkMarkerAndRemove(second, '2');
    checkMarkerAndRemove(occupied, 'X');
}

void reportsRetiredFileFailureBeforeJoinAndStillPublishesCurrent(SegmentIdentity id, bool changedDirectory) {
    RecordingDirectory storage, replacement;
    auto first = std::make_unique<SealedFile>(kFirst, storage.directory, 'A');
    auto next = std::make_unique<SealedFile>(id, changedDirectory ? replacement.directory : storage.directory, 'B');
    const auto failed = first->file.path();
    const auto second = next->file.path();
    assert(write(first->file.fd(), "1", 1) == 1 && write(next->file.fd(), "2", 1) == 1);
    std::latch retired(1);
    first->retired = &retired;
    RecordingFault fault;
    std::vector<SegmentTransaction> results;
    Finalizer finalizer(fault, [&](const SegmentTransaction& result, const PublishedSegment* published) {
        results.push_back(result);
        if (result.id == kFirst) {
            assert(!published && result.phase == SegmentPhase::Publishing && result.fault == RecordingStage::Publish);
        } else {
            assert(published && result.phase == SegmentPhase::Published && result.fault == RecordingStage::None);
            assert(published->thumbnail.front() == 'B' && published->path == second);
        }
    });
    linkError = EIO;
    finalizer.rotate(std::move(first), id.destinationId);
    retired.wait();
    const auto expected = id == kSwitch ? RecordingStage::PreviousDestination : RecordingStage::Publish;
    assert(finalizer.failure() == &fault && fault.stage() == expected && !fault.message().empty());
    assert(results.size() == 1 && results[0].id == kFirst);
    linkError = ENOSYS;
    finalizer.finish(std::move(next), id.destinationId);
    assert(fault.stage() == expected);
    assert(results.size() == 2 && results[1].id == id);
    checkMarkerAndRemove(failed + ".recording", '1');
    checkMarkerAndRemove(failed + ".recording.idx", 'A');
    checkMarkerAndRemove(second, '2');
}

void bothPublicationFailuresRetainTheirOwnIdentityAndRecoveryPair() {
    RecordingDirectory storage, other;
    auto first = std::make_unique<SealedFile>(kFirst, storage.directory, 'A');
    auto current = std::make_unique<SealedFile>(kSwitch, other.directory, 'B');
    const auto oldPath = first->file.path();
    const auto newPath = current->file.path();
    assert(write(first->file.fd(), "1", 1) == 1 && write(current->file.fd(), "2", 1) == 1);
    RecordingFault fault;
    std::vector<SegmentIdentity> failed;
    Finalizer finalizer(fault, [&](const SegmentTransaction& result, const PublishedSegment* published) {
        assert(!published && result.phase == SegmentPhase::Publishing && result.fault == RecordingStage::Publish);
        failed.push_back(result.id);
    });
    linkError = EIO;
    finalizer.rotate(std::move(first), kSwitch.destinationId);
    finalizer.finish(std::move(current), kSwitch.destinationId);
    linkError = ENOSYS;
    assert(fault.stage() == RecordingStage::PreviousDestination);
    assert((failed == std::vector<SegmentIdentity>{kFirst, kSwitch}));
    checkMarkerAndRemove(oldPath + ".recording", '1');
    checkMarkerAndRemove(oldPath + ".recording.idx", 'A');
    checkMarkerAndRemove(newPath + ".recording", '2');
    checkMarkerAndRemove(newPath + ".recording.idx", 'B');
}

void exceptionDuringNotificationCannotReplayOrOutliveTheOwner() {
    RecordingDirectory storage;
    auto segment = std::make_unique<SealedFile>(kFirst, storage.directory, 'A');
    const auto target = segment->file.path();
    assert(write(segment->file.fd(), "1", 1) == 1);
    std::string notified;
    RecordingFault fault;
    {
        Finalizer finalizer(fault, [&](const SegmentTransaction&, const PublishedSegment* published) {
            assert(published);
            notified += published->path;
            throw std::runtime_error("delivery failed");
        });
        finalizer.rotate(std::move(segment), kFirst.destinationId);
    }
    assert(notified == target && fault.stage() == RecordingStage::Configuration);
    checkMarkerAndRemove(target, '1');
}

void unsupportedLinksUseExclusiveRenameForRecordingAndRecovery() {
    RecordingDirectory storage;
    const auto* dir = storage.directory.c_str();
    assert(evcam::writer::probePublication(dir));
    SegmentFile file;
    assert(file.create(dir, kWallMs));
    const auto target = file.path();
    assert(write(file.fd(), "V", 1) == 1);
    const auto installed = file.publish();
    assert(installed && installed.renameError == ENOSYS && installed.linkError == ENOSYS);
    checkMarkerAndRemove(target, 'V');

    assert(file.create(dir, kWallMs));
    assert(write(file.fd(), "M", 1) == 1 && write(file.indexFd(), "I", 1) == 1);
    linkError = EIO;
    const auto failed = file.publish();
    assert(!failed && failed.error == EIO && failed.linkError == EIO);
    assert(!evcam::writer::probePublication(dir) && errno == EIO);
    linkError = ENOSYS;
    createMarker(target + ".lock", 'L');
    evcam::visitStaging({dir}, [](const evcam::StagedVideo& staged) {
        const auto path = staged.root + '/' + staged.name;
        createMarker(path, 'X');  // 验证成功后目标才出现，独占保留必须失败。
        const auto conflict = staged.publish(staged.source);
        assert(!conflict && conflict.error == EEXIST);
        checkMarkerAndRemove(path, 'X');
        const auto recovered = staged.publish(staged.source);
        assert(recovered && recovered.renameError == ENOSYS && recovered.linkError == ENOSYS);
    });
    checkMarkerAndRemove(target, 'M');
    checkMarkerAndRemove(target + ".recording.idx", 'I');
    checkMarkerAndRemove(target + ".lock", 'L');
}

void sourceChangedDuringFallbackRollsBackOnlyOurReservation() {
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const auto target = file.path();
    assert(write(file.fd(), "V", 1) == 1 && write(file.indexFd(), "I", 1) == 1);
    replaceSource = true;
    const auto result = file.publish();
    replaceSource = false;
    assert(!result && result.error == ESTALE && errno == ESTALE);
    assert(access(target.c_str(), F_OK) == -1 && errno == ENOENT);
    checkMarkerAndRemove(storage.directory + "/original", 'V');
    checkMarkerAndRemove(target + ".recording", 'X');
    checkMarkerAndRemove(target + ".recording.idx", 'I');
}

void repairedRecordingKeepsProtectionOnUnsupportedStorage() {
    RecordingDirectory storage;
    const auto stem = storage.directory + "/20260101_010203";
    const auto target = stem + ".mp4";
    const auto stage = target + ".recording";
    const int placeholder = open(target.c_str(), O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(placeholder >= 0 && close(placeholder) == 0);
    createMarker(target + ".lock", 'L');
    createMarker(stage, 'T');
    createMarker(stage + ".idx", 'I');
    createMarker(stem + "_001.mp4", 'A');
    evcam::visitStaging({storage.directory}, [](const evcam::StagedVideo& staged) {
        const auto repair = staged.name + ".repair";
        const int output = openat(staged.directory, repair.c_str(), O_CREAT | O_EXCL | O_RDWR, 0600);
        assert(output >= 0 && write(output, "R", 1) == 1);
        linkError = EIO;
        const auto failed = staged.publish(output, repair.c_str());
        assert(!failed && failed.error == EIO);
        linkError = ENOSYS;
        const auto recovered = staged.publish(output, repair.c_str());
        assert(recovered && recovered.linkError == ENOSYS);
        assert(close(output) == 0);
    });
    const auto recovered = stem + "_002.mp4";
    struct stat info{};
    assert(stat(target.c_str(), &info) == 0 && info.st_size == 0);
    assert(stat((recovered + ".lock").c_str(), &info) == 0 && info.st_size == 0);
    checkMarkerAndRemove(recovered, 'R');
    checkMarkerAndRemove(stem + "_001.mp4", 'A');
    checkMarkerAndRemove(stage + ".idx", 'I');
    checkMarkerAndRemove(target + ".lock", 'L');
    assert(unlink(target.c_str()) == 0 && unlink((recovered + ".lock").c_str()) == 0);
}

void writeJournal(int fd) {
    constexpr uint8_t sps[]{0, 0, 0, 1, 0x67}, pps[]{0, 0, 0, 1, 0x68};
    assert(evcam::writer::writeRecoveryHeader(fd, false, 1280, 720, sps, sizeof(sps), pps, sizeof(pps)));
}

// 主机没有 MediaExtractor。这里从已确认有效的样本开始，索引仍需真实打开和识别。
void resumeValidated(const evcam::StagedVideo& candidate) {
    auto file = candidate;
    evcam::recovery::Descriptor index(openat(file.directory, (file.name + ".recording.idx").c_str(),
                                             O_RDONLY | O_NOFOLLOW | O_CLOEXEC));
    struct stat journal{};
    evcam::writer::RecoveryHeader header{};
    assert(index.fd >= 0 && fstat(index.fd, &journal) == 0);
    assert(evcam::writer::readRecoveryHeader(index.fd, header) == evcam::writer::RecoveryRead::Ready);
    file.journal = &journal;
    assert(file.publish(file.source));
}

void interruptedLinkRecoversOnce(Interruption point) {
    RecordingDirectory storage;
    const std::vector<std::string> dirs{storage.directory};
    SegmentFile current;
    assert(current.create(storage.directory, kWallMs));
    const auto target = current.path();
    const auto staging = target + ".recording";
    assert(write(current.fd(), "V", 1) == 1);
    writeJournal(current.indexFd());
    const auto child = fork();
    assert(child >= 0);
    if (child == 0) {
        interruption = point;
        linkError = 0;
        current.publish();
        _exit(1);
    }
    int status = 0;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 42);
    current.retain();
    struct stat info{};
    assert(stat(staging.c_str(), &info) == 0);
    assert(info.st_nlink == (point == Interruption::BeforeLink ? 1U : 2U));
    assert(evcam::scanPlayback(dirs, false).empty());
    evcam::visitStaging(dirs, resumeValidated);
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    const auto files = evcam::scanPlayback(dirs, false);
    assert(files.size() == 1 && files.front().path == target);
    assert(access(staging.c_str(), F_OK) != 0 && access((staging + ".idx").c_str(), F_OK) != 0);
    checkMarkerAndRemove(target, 'V');
}

void onlyExactLegacyPairsCanBeRetired() {
    RecordingDirectory storage;
    const std::vector<std::string> dirs{storage.directory};
    const auto target = storage.directory + "/20260101_010203.mp4";
    const auto other = storage.directory + "/20260101_010203_001.mp4";
    const auto staging = target + ".recording";
    createMarker(staging, 'S');
    // 另一后缀、第三个名字或两个不同 inode 均不能授权删除。
    assert(link(staging.c_str(), other.c_str()) == 0);
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    assert(link(staging.c_str(), target.c_str()) == 0);
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    checkMarkerAndRemove(other, 'S');
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& staged) {
        const auto path = staged.root + '/' + staged.name;
        assert(link(path.c_str(), (path + ".extra").c_str()) == 0);
        assert(!staged.publish(staged.source));
        checkMarkerAndRemove(path + ".extra", 'S');
    });
    assert(unlink(target.c_str()) == 0);
    createMarker(target, 'F');
    assert(link(target.c_str(), other.c_str()) == 0);
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    checkMarkerAndRemove(target, 'F');
    checkMarkerAndRemove(other, 'F');
    assert(link(staging.c_str(), target.c_str()) == 0);
    createMarker(target + ".lock", 'L');
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& staged) { assert(staged.publish(staged.source)); });
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    const auto files = evcam::scanPlayback(dirs, false);
    assert(files.size() == 1 && files.front().path == target && files.front().locked);
    checkMarkerAndRemove(target + ".lock", 'L');
    checkMarkerAndRemove(target, 'S');
}

void unconfirmedRecordingRetainsJournal(int linkFailure, nlink_t links) {
    RecordingDirectory storage;
    const std::vector<std::string> dirs{storage.directory};
    SegmentFile current;
    assert(current.create(storage.directory, kWallMs));
    const auto target = current.path();
    const auto journal = target + ".recording.idx";
    assert(write(current.fd(), "V", 1) == 1);
    writeJournal(current.indexFd());
    linkError = linkFailure;
    directoryFault = {EIO, target.c_str(), links};
    const auto result = current.publish();
    assert(!result && result.error == EIO && result.installed() && current.path() == target);
    linkError = ENOSYS;
    struct stat info{};
    assert(stat(target.c_str(), &info) == 0 && info.st_nlink == links);
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        const auto failed = file.publish(file.source);
        assert(!failed && failed.error == EIO && failed.installed());
    });
    assert(stat(journal.c_str(), &info) == 0 && info.st_size > 0);
    directoryFault = {};
    evcam::visitStaging(dirs, resumeValidated);
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    assert(access(journal.c_str(), F_OK) != 0 && errno == ENOENT);
    checkMarkerAndRemove(target, 'V');
}

void interruptedRepairKeepsOneLockedCopy(int linkFailure, bool afterRetirement, bool lostAck = false) {
    RecordingDirectory storage;
    const std::vector<std::string> dirs{storage.directory};
    const auto stem = storage.directory + "/20260101_010203";
    const auto origin = stem + ".mp4";
    const auto target = stem + "_001.mp4";
    const auto stage = origin + ".recording";
    const int placeholder = open(origin.c_str(), O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(placeholder >= 0 && close(placeholder) == 0);
    createMarker(origin + ".lock", 'L');
    createMarker(stage, 'S');
    const int index = open((stage + ".idx").c_str(), O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(index >= 0);
    writeJournal(index);
    assert(close(index) == 0);

    linkError = linkFailure;
    if (lostAck) interruption = Interruption::LostAcknowledgement;
    else directoryFault = {EIO, target.c_str(), linkFailure || afterRetirement ? 1U : 2U,
                           afterRetirement ? stage.c_str() : nullptr};
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) {
        evcam::recovery::RepairFile repaired(file);
        assert(write(repaired.fd(), "R", 1) == 1);
        const auto failed = repaired.publish();
        assert(!failed && failed.error == EIO && failed.installed());
    });
    directoryFault = {};
    interruption = Interruption::None;
    linkError = ENOSYS;
    assert(access((target + ".lock").c_str(), F_OK) == 0 && access((stage + ".idx").c_str(), F_OK) == 0);
    if (!afterRetirement) {
        // 恢复绝不能为了清理已安装的输出而删除同名替换的原片。
        assert(rename(stage.c_str(), (stage + ".save").c_str()) == 0);
        createMarker(stage, 'X');
        evcam::visitStaging(dirs, [](const auto&) { assert(false); });
        checkMarkerAndRemove(stage, 'X');
        assert(rename((stage + ".save").c_str(), stage.c_str()) == 0);
    } else {
        assert(access(stage.c_str(), F_OK) != 0 && errno == ENOENT);
    }
    evcam::visitStaging(dirs, resumeValidated);
    evcam::visitStaging(dirs, [](const auto&) { assert(false); });
    const auto files = evcam::scanPlayback(dirs, false);
    assert(files.size() == 1 && files.front().path == target && files.front().locked);
    assert(access((stage + ".idx").c_str(), F_OK) != 0 && errno == ENOENT);
    checkMarkerAndRemove(target, 'R');
    checkMarkerAndRemove(origin + ".lock", 'L');
    assert(unlink((target + ".lock").c_str()) == 0 && unlink(origin.c_str()) == 0);
}

void staleRecoverySnapshotCannotAllocateAnotherSuffix() {
    RecordingDirectory storage;
    const std::vector<std::string> dirs{storage.directory};
    const auto first = storage.directory + "/20260101_010202.mp4.recording";
    const auto origin = storage.directory + "/20260101_010203.mp4";
    const auto target = storage.directory + "/20260101_010203_001.mp4";
    createMarker(first, 'A');
    createMarker(origin + ".recording", 'S');
    const int placeholder = open(origin.c_str(), O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(placeholder >= 0 && close(placeholder) == 0);

    // 外层已列出两个原片。内层独立恢复第二个，安装后目录同步失败，外层仍持旧列表。
    directoryFault = {EIO, target.c_str(), 1};
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& outer) {
        assert(outer.name == "20260101_010202.mp4");
        evcam::visitStaging({outer.root}, [](const evcam::StagedVideo& inner) {
            evcam::recovery::RepairFile repaired(inner);
            assert(write(repaired.fd(), "R", 1) == 1);
            const auto result = repaired.publish();
            assert(!result && result.installed());
        });
        directoryFault = {};
    });
    checkMarkerAndRemove(first, 'A');
    evcam::visitStaging(dirs, [](const evcam::StagedVideo& file) { assert(file.publish(file.source)); });
    checkMarkerAndRemove(target, 'R');
    assert(unlink(origin.c_str()) == 0);
}

void unsupportedDirectoryBarriersDifferFromIoFailures() {
    using evcam::PlaybackEditResult;
    RecordingDirectory storage;
    const std::vector<std::string> dirs{storage.directory};
    SegmentFile current;
    directoryFault = {EOPNOTSUPP};
    assert(evcam::writer::probePublication(storage.directory.c_str()));
    assert(current.create(storage.directory, kWallMs) && write(current.fd(), "V", 1) == 1);
    const auto target = current.path();
    const auto result = current.publish();
    assert(result && result.commit == evcam::writer::Commit::BestEffort);
    const auto files = evcam::scanPlayback(dirs, false);
    assert(files.size() == 1);
    const auto change = [&](bool locked) {
        return evcam::lockPlaybackVideo(dirs, target, files.front().identity, locked);
    };
    directoryFault = {EIO};
    assert(!evcam::writer::probePublication(storage.directory.c_str()) && errno == EIO);
    assert(change(true) == PlaybackEditResult::Io);
    assert(change(true) == PlaybackEditResult::Io);  // 上一次的空标记不是持久化确认。
    directoryFault = {EINVAL};
    assert(change(true) == PlaybackEditResult::Applied);
    directoryFault = {EIO};
    assert(change(false) == PlaybackEditResult::Io);
    assert(evcam::scanPlayback(dirs, false).front().locked);
    directoryFault = {ENOSYS};
    assert(change(false) == PlaybackEditResult::Applied);
    assert(!evcam::scanPlayback(dirs, false).front().locked);
    checkMarkerAndRemove(target, 'V');

    assert(current.create(storage.directory, kWallMs) && write(current.fd(), "S", 1) == 1);
    writeJournal(current.indexFd());
    directoryFault = {EIO};
    const auto failed = current.publish();
    assert(!failed && failed.error == EIO && !failed.installed());
    assert(access(target.c_str(), F_OK) != 0 && access((target + ".recording").c_str(), F_OK) == 0);
    directoryFault = {};
    evcam::visitStaging(dirs, resumeValidated);
    checkMarkerAndRemove(target, 'S');
}

void collisionSkipsProtectedAndUnfinishedFiles() {
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const auto first = file.path();
    const auto stem = first.substr(0, first.size() - 4);
    assert(write(file.fd(), "V", 1) == 1);
    createMarker(first, 'A');
    createMarker(first + ".lock", 'L');
    createMarker(stem + "_001.mp4.lock", 'B');
    createMarker(stem + "_002.mp4.recording", 'C');
    createMarker(stem + "_003.mp4.recording.idx", 'D');
    assert(file.publish());
    const auto published = file.path();
    assert(published == stem + "_004.mp4");
    assert(access((published + ".lock").c_str(), F_OK) != 0);
    // A later segment in the same wall second must skip every orphan marker.
    assert(file.create(storage.directory, kWallMs));
    const auto next = file.path();
    assert(next == stem + "_005.mp4");
    assert(write(file.fd(), "N", 1) == 1 && file.publish());
    assert(access((next + ".lock").c_str(), F_OK) != 0);
    checkMarkerAndRemove(first, 'A');
    checkMarkerAndRemove(first + ".lock", 'L');
    checkMarkerAndRemove(stem + "_001.mp4.lock", 'B');
    checkMarkerAndRemove(stem + "_002.mp4.recording", 'C');
    checkMarkerAndRemove(stem + "_003.mp4.recording.idx", 'D');
    checkMarkerAndRemove(published, 'V');
    checkMarkerAndRemove(next, 'N');
}

void lateOrphanMarkerCannotBeInherited() {
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const auto first = file.path();
    assert(write(file.fd(), "N", 1) == 1);
    createMarker(first + ".lock", 'L');
    assert(file.publish() && file.path() != first);
    assert(access((file.path() + ".lock").c_str(), F_OK) != 0);
    checkMarkerAndRemove(first + ".lock", 'L');
    checkMarkerAndRemove(file.path(), 'N');

    // Contiguous preallocation keeps logical st_size exact and trims unused tail extents.
    SegmentFile preallocated;
    assert(preallocated.create(storage.directory, kWallMs + 2000, 4LL << 20));
    assert(write(preallocated.fd(), "MP4DATA", 7) == 7);
    struct stat beforeTrim{};
    assert(fstat(preallocated.fd(), &beforeTrim) == 0 && beforeTrim.st_size == 7);
    preallocated.trimPreallocation();
    struct stat afterTrim{};
    assert(fstat(preallocated.fd(), &afterTrim) == 0 && afterTrim.st_size == 7);
    assert(afterTrim.st_blocks <= beforeTrim.st_blocks);
    assert(preallocated.publish());
    assert(unlink(preallocated.path().c_str()) == 0);
}

int recoverable = 0;

void failedStageRemainsRecoverableButNeverLive() {
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const auto first = file.path();
    assert(write(file.fd(), "V", 1) == 1 && write(file.indexFd(), "I", 1) == 1);
    const auto count = [](const evcam::StagedVideo&) { ++recoverable; };
    evcam::visitStaging({storage.directory}, count);
    assert(recoverable == 0);
    file.retain();
    evcam::visitStaging({storage.directory}, count);
    assert(recoverable == 1);
    checkMarkerAndRemove(first + ".recording", 'V');
    checkMarkerAndRemove(first + ".recording.idx", 'I');

    // A replacement at the same path after a volume switch is not our file.
    assert(file.create(storage.directory, kWallMs));
    const auto staging = file.path() + ".recording";
    assert(rename(staging.c_str(), (staging + ".old").c_str()) == 0);
    createMarker(staging, 'X');
    assert(!file.checkpoint() && !file.publish());
    checkMarkerAndRemove(staging, 'X');
    assert(unlink((staging + ".old").c_str()) == 0);
    assert(unlink((staging + ".idx").c_str()) == 0);
}

void indexRecoversOnlyMatchingCompleteAccessUnits() {
    using namespace evcam::writer;
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const int fd = file.indexFd();
    constexpr uint8_t sps[] = {0, 0, 0, 1, 0x67, 1};
    constexpr uint8_t pps[] = {0, 0, 0, 1, 0x68, 2};
    assert(!writeRecoveryHeader(fd, false, 1920, 1080, sps, sizeof(sps), nullptr, 0));
    assert(writeRecoveryHeader(fd, false, 1920, 1080, sps, sizeof(sps), pps, sizeof(pps)));
    constexpr uint8_t annex[] = {0, 0, 0, 1, 0x06, 1, 0, 0, 0, 1, 0x65, 2, 3};
    assert(writeRecoverySample(fd, 0, true, annex, sizeof(annex)));
    assert(writeRecoverySample(fd, 123456, false, annex, sizeof(annex)));
    assert(write(fd, "torn", 4) == 4);
    assert(lseek(fd, 0, SEEK_SET) == 0);
    RecoveryHeader header{};
    assert(readRecoveryHeader(fd, header) == RecoveryRead::Ready && !header.hevc && header.width == 1920);
    assert(header.csd1.size() == sizeof(pps) && !std::memcmp(header.csd1.data(), pps, sizeof(pps)));
    RecoverySample sample{};
    assert(readRecoverySample(fd, sample) == RecoveryRead::Ready && sample.sync && sample.ptsUs == 0);
    uint8_t mp4[] = {0, 0, 0, 2, 0x06, 1, 0, 0, 0, 3, 0x65, 2, 3};
    assert(sample.size == sizeof(mp4) && toAnnexB(mp4, sample));
    assert(!std::memcmp(mp4, annex, sizeof(annex)));
    assert(readRecoverySample(fd, sample) == RecoveryRead::Ready && !sample.sync && sample.ptsUs == 123456);
    mp4[3] = 2;
    mp4[9] = 3;
    mp4[12] ^= 1;
    assert(!toAnnexB(mp4, sample));  // Same lengths, wrong payload.
    mp4[3] = 0xff;
    assert(!toAnnexB(mp4, sample));  // Length escapes the sample.
    assert(readRecoverySample(fd, sample) == RecoveryRead::Damaged);
    errno = EIO;  // EOF 不能受前一次系统调用残留 errno 的影响。
    assert(readRecoverySample(fd, sample) == RecoveryRead::End);
    assert(readRecoverySample(-1, sample) == RecoveryRead::Error && errno == EBADF);

    file.discard();
    assert(file.create(storage.directory, kWallMs));
    const int hevc = file.indexFd();
    constexpr uint8_t combined[] = {0, 0, 0, 1, 0x40, 1, 0, 0, 0, 1, 0x42, 1, 0, 0, 0, 1, 0x44, 1};
    assert(writeRecoveryHeader(hevc, true, 1280, 720, combined, sizeof(combined), nullptr, 0));
    assert(lseek(hevc, 0, SEEK_SET) == 0);
    assert(readRecoveryHeader(hevc, header) == RecoveryRead::Ready && header.hevc && header.csd1.empty());
    assert(header.csd0.size() == sizeof(combined) && !std::memcmp(header.csd0.data(), combined, sizeof(combined)));

    // Unrolled fingerprint must match scalar FNV-1a across all tail lengths 1..73.
    std::vector<uint8_t> varying(73);
    for (size_t i = 0; i < varying.size(); ++i) varying[i] = static_cast<uint8_t>(i * 37 + 13);
    for (size_t len = 1; len <= varying.size(); ++len) {
        uint32_t expected = 2166136261u;
        for (size_t i = 0; i < len; ++i) expected = (expected ^ varying[i]) * 16777619u;
        assert(index::fingerprint(varying.data(), len) == expected);
    }
}

void journalReplayRejectsReadFailuresButSalvagesRealTails() {
    using namespace evcam::writer;
    using evcam::recovery::replaySamples;
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const int source = file.fd(), index = file.indexFd();
    constexpr uint8_t frame[] = {0, 0, 0, 2, 0x65, 2};
    constexpr uint8_t annex[] = {0, 0, 0, 1, 0x65, 2};
    for (int i = 0; i < 2; ++i) {
        assert(write(source, frame, sizeof(frame)) == sizeof(frame));
        assert(writeRecoverySample(index, i * 33000, !i, annex, sizeof(annex)));
    }
    const evcam::mp4::Layout layout{.end = 2 * sizeof(frame)};
    const auto accept = [&](const uint8_t* data, const RecoverySample& sample) {
        return sample.size == sizeof(annex) && !std::memcmp(data, annex, sizeof(annex));
    };

    // 读完第一帧后丢失任一描述符，都不能把第一帧当成可发布的结果。
    for (const bool loseIndex : {true, false}) {
        assert(lseek(index, 0, SEEK_SET) == 0);
        const int lost = dup(loseIndex ? index : source);
        assert(lost >= 0);
        unsigned written = 0;
        const auto count = replaySamples(loseIndex ? source : lost, layout, loseIndex ? lost : index,
            [&](const uint8_t* data, const RecoverySample& sample) {
                ++written;
                assert(accept(data, sample) && close(lost) == 0);
                return true;
            });
        assert(written == 1 && count == 0 && errno == EBADF);
    }
    assert(lseek(index, 0, SEEK_SET) == 0);
    assert(replaySamples(source, layout, index, accept) == 2);

    // 文件长度已知不足与该范围内 pread 意外短读是不同的恢复边界。
    assert(ftruncate(source, layout.end - 1) == 0);
    assert(lseek(index, 0, SEEK_SET) == 0);
    assert(replaySamples(source, layout, index, accept) == 0);
    auto truncated = layout;
    --truncated.end;
    assert(lseek(index, 0, SEEK_SET) == 0);
    assert(replaySamples(source, truncated, index, accept) == 1);
    assert(ftruncate(index, kRecoverySampleRecordBytes + 3) == 0);
    assert(lseek(index, 0, SEEK_SET) == 0);
    assert(replaySamples(source, truncated, index, accept) == 1);
}

void truncatedMovieLimitsExtractionToWholeSamples() {
    RecordingDirectory storage;
    SegmentFile file;
    assert(file.create(storage.directory, kWallMs));
    const int fd = file.fd();
    const auto word = [](uint32_t value) {
        return std::string{static_cast<char>(value >> 24), static_cast<char>(value >> 16),
                           static_cast<char>(value >> 8), static_cast<char>(value)};
    };
    const auto box = [&](const char* type, const std::string& data) {
        return word(8 + data.size()) + type + data;
    };
    const auto stsz = box("stsz", word(0) + word(0) + word(3) + word(7) + word(8) + word(9));
    const auto moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", stsz)))));
    const auto movie = box("ftyp", "isom" + word(0)) + moov + box("mdat", std::string(24, 'a'));
    const auto size = static_cast<off_t>(movie.size());
    assert(write(fd, movie.data(), size) == size);
    assert(evcam::mp4::inspect(fd, size).readableSamples == 3);
    assert(ftruncate(fd, size - 9) == 0);
    const auto exact = evcam::mp4::inspect(fd, size - 9);
    assert(!exact.complete && exact.samples == 3 && exact.readableSamples == 2);
    assert(ftruncate(fd, size - 10) == 0);
    assert(evcam::mp4::inspect(fd, size - 10).readableSamples == 1);
    // 容器检查时出现在预期范围内的读取错误不能降级为残缺尾部。
    assert(!evcam::mp4::inspect(fd, size + 8).payload);
}

void flagsMissingRotationIdrsWithoutFalsePositivesAfterCameraGaps() {
    SegmentTimeline timeline(WallMs{}, 60s, 30);
    assert(timeline.next(RecordingPtsUs{}, true).action == Action::Start);
    // A 5-second camera outage crossing the 60s boundary must not fail on the first P-frame back.
    constexpr RecordingPtsUs resumed{64s};
    const auto afterGap = timeline.next(resumed, false);
    assert(afterGap.action == Action::Append && afterGap.requestSync && !afterGap.syncOverdue);
    for (int i = 1; i < 14; ++i) {
        assert(!timeline.next(resumed + i * 200ms, false).syncOverdue);
    }
    // 15+ active non-IDR frames spanning >= 2.5s past the boundary prove IDR starvation.
    assert(timeline.next(resumed + 14 * 200ms, false).syncOverdue);
    // Once a real IDR arrives, overdue state resets cleanly for the next segment.
    const auto rotated = timeline.next(RecordingPtsUs{67s}, true);
    assert(rotated.action == Action::Start && !rotated.syncOverdue);
    assert(!timeline.next(RecordingPtsUs{68s}, false).syncOverdue);
}

void periodicIdrForecastHitsCrossSecondRotationForPreparedPair() {
    // Request-capable codecs still target the exact wall-clock boundary.
    SegmentTimeline onDemand(WallMs{1'742'300'010'000}, 60s, 30, 0);
    assert(onDemand.next(RecordingPtsUs{}, true).action == Action::Start);
    assert(onDemand.forecastStartWallMs(WallMs{1'742'300'037'500}) == WallMs{1'742'300'040'000});

    // Periodic-only Hantro (30-frame hardware GOP) running at ~20.8 fps (48 ms/frame = 1.44 s/GOP):
    // boundaryMs_ = 1'742'300'040'000 (:40.000), opening at :10.760.
    // GOP #20 lands at +28.80 s (:39.560 < :40.000), so GOP #21 lands at +30.24 s (:41.000, +1 second!).
    constexpr int64_t startWallMs = 1'742'300'010'760LL;
    constexpr int64_t frameUs = 48'000;
    SegmentTimeline periodic(WallMs{startWallMs}, 60s, 30, 30);
    RecordingDirectory storage;
    SegmentPreparation prep;
    bool prepared = false;
    for (int frame = 0; frame <= 21 * 30; ++frame) {
        const int64_t ptsUs = frame * frameUs;
        const bool sync = (frame % 30) == 0;
        const auto sample = periodic.next(RecordingPtsUs{ptsUs}, sync);
        if (frame == 0) {
            assert(sample.action == Action::Start);
            continue;
        }
        const int64_t remaining = periodic.remainingMs(sample.wallMs).count();
        if (prep.due(remaining)) {
            const int64_t forecast = periodic.forecastStartWallMs(sample.wallMs).count();
            // Must predict :41 rather than :40 even when triggered ~2.9 s before the boundary.
            assert(forecast / 1000 == (startWallMs + 21 * 30 * frameUs / 1000) / 1000);
            prep.start(kNext, storage.directory, forecast, 1 << 20);
            prep.join();
            prepared = true;
        }
        if (frame == 21 * 30) {
            assert(prepared && sample.action == Action::Start);
            auto adopted = prep.take(kNext, storage.directory, sample.wallMs.count());
            assert(adopted.fd() >= 0);
            adopted.discard();
        } else {
            assert(sample.action == Action::Append);
        }
    }
}

void preDrainSampleQueuePreservesOrderAndReleasesOversizedBuffers() {
    using SampleQueue = evcam::writer::SampleQueue<std::vector<uint8_t>>;
    SampleQueue queue;
    assert(queue.empty() && queue.writable());
    assert(queue.pushFormat({0x67}));
    // One large IDR exceeding half a megabyte shrinks back when popped.
    std::vector<uint8_t> bigIdr(600 << 10, 0x5a);
    assert(queue.pushSample(bigIdr.data(), bigIdr.size(), 1000, 1));
    // A final buffer carrying both payload and EOS fits whenever writable() was true.
    assert(queue.writable());
    const uint8_t tail[] = {1, 2, 3, 4};
    assert(queue.pushSample(tail, sizeof(tail), 34333, 5));
    assert(queue.pushEos(34333, 4));
    assert(queue.size() == 4 && queue.bufferedBytes() == bigIdr.size() + sizeof(tail));

    assert(queue.front().kind == SampleQueue::Kind::Format && queue.front().format.at(0) == 0x67);
    queue.pop();
    assert(queue.front().kind == SampleQueue::Kind::Sample && queue.front().ptsUs == 1000);
    const auto& payload = queue.front().payload;
    assert(payload.size() == bigIdr.size() && payload[0] == 0x5a);
    queue.pop();
    assert(payload.capacity() <= (512U << 10));
    assert(queue.front().kind == SampleQueue::Kind::Sample && queue.front().ptsUs == 34333);
    queue.pop();
    assert(queue.front().kind == SampleQueue::Kind::Eos && queue.bufferedBytes() == 0);
    queue.pop();
    assert(queue.empty() && queue.writable());
}

void boundedFormatEventsTransferOwnershipExactlyOnce() {
    struct Format {
        int* released = nullptr;
        explicit Format(int* counter = nullptr) : released(counter) {}
        Format(Format&& other) noexcept : released(std::exchange(other.released, nullptr)) {}
        Format& operator=(Format&& other) noexcept {
            if (released) ++*released;
            released = std::exchange(other.released, nullptr);
            return *this;
        }
        ~Format() { if (released) ++*released; }
    };
    using Queue = evcam::writer::SampleQueue<Format>;
    constexpr auto capacity = Queue::kCapacity;
    int releases[capacity + 2]{};
    {
        Queue queue;
        for (std::size_t i = 0; i < capacity; ++i) {
            Format event(&releases[i]);
            assert(queue.pushFormat(std::move(event)) && !event.released);
        }
        assert(!queue.writable() && queue.size() == capacity);
        Format retry(&releases[capacity]);
        assert(!queue.pushFormat(std::move(retry)) && retry.released == &releases[capacity]);
        assert(!queue.pushEos(0, 4));
        {
            Format active = std::move(queue.front().format);
            queue.pop();
            assert(active.released == &releases[0] && releases[0] == 0);
            assert(queue.pushFormat(std::move(retry)) && !retry.released);
            for (std::size_t i = 1; i < capacity; ++i) {
                assert(queue.front().format.released == &releases[i]);
                queue.pop();
                assert(releases[i] == 1);
            }
            assert(queue.front().format.released == &releases[capacity]);
            queue.clear();
            assert(queue.empty() && queue.writable() && releases[capacity] == 1);
            assert(releases[0] == 0);
        }
        assert(releases[0] == 1);
        for (std::size_t i = 0; i < capacity - 2; ++i) assert(queue.pushFormat(Format{}));
        const uint8_t tail[] = {1, 2};
        assert(queue.writable() && queue.pushSample(tail, sizeof(tail), 99, 5));
        assert(!queue.writable() && !queue.pushSample(tail, sizeof(tail), 100, 1));
        assert(queue.pushEos(99, 4));
        queue.clear();
        assert(queue.bufferedBytes() == 0 && queue.pushFormat(Format(&releases[capacity + 1])));
    }
    for (int released : releases) assert(released == 1);
}

}  // namespace

int main() {
    rotatesOnlyAtSyncWithoutDrifting();
    presentationSurvivesMuxRoundingWithoutShiftingLaterFrames();
    durationChangesFromTheOpeningSync();
    budgetsActualRateWithoutExtrapolatingOneKeyframe();
    firstFailureBelongsToOneRecording();
    preservesPriorAndConcurrentRecordings();
    preparedPairFollowsTheOpeningIdr();
    preparationNeverTransfersAStalePair();
    speculativeFailureAndStopLeaveNoReservation();
    slowNotificationAllowsWritesButPreservesPublicationOrder();
    reportsRetiredFileFailureBeforeJoinAndStillPublishesCurrent(kNext, false);
    reportsRetiredFileFailureBeforeJoinAndStillPublishesCurrent(kSwitch, false);
    reportsRetiredFileFailureBeforeJoinAndStillPublishesCurrent(kSwitch, true);
    bothPublicationFailuresRetainTheirOwnIdentityAndRecoveryPair();
    exceptionDuringNotificationCannotReplayOrOutliveTheOwner();
    unsupportedLinksUseExclusiveRenameForRecordingAndRecovery();
    sourceChangedDuringFallbackRollsBackOnlyOurReservation();
    repairedRecordingKeepsProtectionOnUnsupportedStorage();
    interruptedLinkRecoversOnce(Interruption::BeforeLink);
    interruptedLinkRecoversOnce(Interruption::AfterLink);
    onlyExactLegacyPairsCanBeRetired();
    unconfirmedRecordingRetainsJournal(0, 2);
    unconfirmedRecordingRetainsJournal(0, 1);
    unconfirmedRecordingRetainsJournal(ENOSYS, 1);
    interruptedRepairKeepsOneLockedCopy(0, false);
    interruptedRepairKeepsOneLockedCopy(0, false, true);
    interruptedRepairKeepsOneLockedCopy(ENOSYS, false);
    interruptedRepairKeepsOneLockedCopy(ENOSYS, true);
    staleRecoverySnapshotCannotAllocateAnotherSuffix();
    unsupportedDirectoryBarriersDifferFromIoFailures();
    collisionSkipsProtectedAndUnfinishedFiles();
    lateOrphanMarkerCannotBeInherited();
    failedStageRemainsRecoverableButNeverLive();
    indexRecoversOnlyMatchingCompleteAccessUnits();
    journalReplayRejectsReadFailuresButSalvagesRealTails();
    truncatedMovieLimitsExtractionToWholeSamples();
    flagsMissingRotationIdrsWithoutFalsePositivesAfterCameraGaps();
    periodicIdrForecastHitsCrossSecondRotationForPreparedPair();
    preDrainSampleQueuePreservesOrderAndReleasesOversizedBuffers();
    boundedFormatEventsTransferOwnershipExactlyOnce();
}
