// Standalone test executable: keep the file operations and assertions in release builds.
#ifdef NDEBUG
#undef NDEBUG
#endif

#include "playback/staging.h"
#include "recording/recovery_index.h"
#include "recording/recording_health.h"
#include "recording/sample_queue.h"
#include "recording/segment_budget.h"
#include "recording/segment_file.h"
#include "recording/segment_timeline.h"

#include <cassert>
#include <cstdlib>
#include <cstring>

namespace {

using evcam::writer::SegmentFile;
using evcam::writer::SegmentTimeline;
using Action = SegmentTimeline::Action;

void rotatesOnlyAtSyncWithoutDrifting() {
    SegmentTimeline timeline(55500, 60000, 25);
    auto sample = timeline.next(0, false);
    assert(sample.action == Action::Skip && sample.requestSync);
    sample = timeline.next(230400, true);
    assert(sample.action == Action::Start && sample.wallMs == 55730 && sample.presentationUs == 0);
    assert(timeline.remainingMs(sample.wallMs) == 4270);
    assert(timeline.remainingMs(60301) == 0);

    // A keyframe just before the wall-clock boundary stays in the old file.
    sample = timeline.next(4460000, true);
    assert(sample.action == Action::Append && sample.requestSync);
    sample = timeline.next(4500000, false);
    assert(sample.action == Action::Append && sample.presentationUs == 4269600);
    sample = timeline.next(4713223, true);
    assert(sample.action == Action::Start && sample.wallMs == 60213 && sample.presentationUs == 0);
    sample = timeline.next(4813223, false);
    assert(sample.presentationUs == 100000);
    assert(timeline.next(64499999, true).action == Action::Append);
    assert(timeline.next(64500000, true).action == Action::Start);

    // A stall can skip multiple buckets; do not rotate repeatedly to catch up.
    assert(timeline.next(245000000, true).action == Action::Start);
    assert(timeline.next(246000000, true).action == Action::Append);
    timeline.requireSync();
    assert(timeline.next(247000000, false).action == Action::Skip);
    assert(timeline.next(248000000, true).action == Action::Start);
}

void presentationSurvivesMuxRoundingWithoutShiftingLaterFrames() {
    SegmentTimeline timeline(0, 60000, 30);
    constexpr int64_t start = 123456;
    assert(timeline.next(start, true).presentationUs == 0);
    int64_t previous = 0;
    // Duplicate, one microsecond apart, slightly reversed, then a real capture gap.
    for (const int64_t delta : {33333, 33333, 33334, 33289, 33410, 75201, 509300}) {
        const auto sample = timeline.next(start + delta, false);
        assert(sample.action == Action::Append);
        // Even after the muxer's duration adjustment, retain a distinct 90 kHz tick.
        const auto ticks = [](int64_t us) { return (us * 9 + 50) / 100; };
        assert(ticks(sample.presentationUs) > ticks(previous + 100));
        if (delta >= 75201) assert(sample.presentationUs == delta);
        previous = sample.presentationUs;
    }
    const auto rotated = timeline.next(60000000, true);
    assert(rotated.action == Action::Start && rotated.presentationUs == 0);
    assert(timeline.next(60016240, false).presentationUs == 16240);
}

void durationChangesFromTheOpeningSync() {
    SegmentTimeline timeline(58000, 60000, 25);
    assert(timeline.next(0, true).action == Action::Start);
    assert(timeline.next(2000000, false).action == Action::Append);
    assert(timeline.next(2120000, true).action == Action::Start);
    timeline.setDurationAtStart(30000);
    assert(timeline.next(31999999, true).action == Action::Append);
    assert(timeline.next(32000000, true).action == Action::Start);
    timeline.setDurationAtStart(120000);
    // Align to the new wall bucket, not 120 seconds after the late keyframe.
    assert(timeline.next(61999999, true).action == Action::Append);
    assert(timeline.next(62000000, true).action == Action::Start);
    assert(timeline.next(122000000, true).action == Action::Append);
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
    assert(readRecoveryHeader(fd, header) && !header.hevc && header.width == 1920);
    assert(header.csd1.size() == sizeof(pps) && !std::memcmp(header.csd1.data(), pps, sizeof(pps)));
    RecoverySample sample{};
    assert(readRecoverySample(fd, sample) && sample.sync && sample.ptsUs == 0);
    uint8_t mp4[] = {0, 0, 0, 2, 0x06, 1, 0, 0, 0, 3, 0x65, 2, 3};
    assert(sample.size == sizeof(mp4) && toAnnexB(mp4, sample));
    assert(!std::memcmp(mp4, annex, sizeof(annex)));
    assert(readRecoverySample(fd, sample) && !sample.sync && sample.ptsUs == 123456);
    mp4[3] = 2;
    mp4[9] = 3;
    mp4[12] ^= 1;
    assert(!toAnnexB(mp4, sample));  // Same lengths, wrong payload.
    mp4[3] = 0xff;
    assert(!toAnnexB(mp4, sample));  // Length escapes the sample.
    assert(!readRecoverySample(fd, sample));  // Torn tail, no invented frame.

    file.discard();
    assert(file.create(storage.directory, kWallMs));
    const int hevc = file.indexFd();
    constexpr uint8_t combined[] = {0, 0, 0, 1, 0x40, 1, 0, 0, 0, 1, 0x42, 1, 0, 0, 0, 1, 0x44, 1};
    assert(writeRecoveryHeader(hevc, true, 1280, 720, combined, sizeof(combined), nullptr, 0));
    assert(lseek(hevc, 0, SEEK_SET) == 0);
    assert(readRecoveryHeader(hevc, header) && header.hevc && header.csd1.empty());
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

void flagsMissingRotationIdrsWithoutFalsePositivesAfterCameraGaps() {
    SegmentTimeline timeline(0, 60'000, 30);
    assert(timeline.next(0, true).action == Action::Start);
    // A 5-second camera outage crossing the 60s boundary must not fail on the first P-frame back.
    const auto afterGap = timeline.next(64'000'000, false);
    assert(afterGap.action == Action::Append && afterGap.requestSync && !afterGap.syncOverdue);
    for (int i = 1; i < 14; ++i) {
        assert(!timeline.next(64'000'000 + i * 200'000LL, false).syncOverdue);
    }
    // 15+ active non-IDR frames spanning >= 2.5s past the boundary prove IDR starvation.
    assert(timeline.next(64'000'000 + 14 * 200'000LL, false).syncOverdue);
    // Once a real IDR arrives, overdue state resets cleanly for the next segment.
    const auto rotated = timeline.next(67'000'000, true);
    assert(rotated.action == Action::Start && !rotated.syncOverdue);
    assert(!timeline.next(68'000'000, false).syncOverdue);
}

void preDrainSampleQueuePreservesOrderAndReleasesOversizedBuffers() {
    using evcam::writer::SampleQueue;
    SampleQueue queue;
    assert(queue.empty() && queue.writable());
    assert(queue.pushFormat(0));
    // One large IDR exceeding half a megabyte shrinks back when popped.
    std::vector<uint8_t> bigIdr(600 << 10, 0x5a);
    assert(queue.pushSample(bigIdr.data(), bigIdr.size(), 1000, 1));
    // A final buffer carrying both payload and EOS fits whenever writable() was true.
    assert(queue.writable());
    const uint8_t tail[] = {1, 2, 3, 4};
    assert(queue.pushSample(tail, sizeof(tail), 34333, 5));
    assert(queue.pushEos(34333, 4));
    assert(queue.size() == 4 && queue.bufferedBytes() == bigIdr.size() + sizeof(tail));

    assert(queue.front().kind == SampleQueue::Kind::Format && queue.front().formatIndex == 0);
    queue.pop();
    assert(queue.front().kind == SampleQueue::Kind::Sample && queue.front().ptsUs == 1000);
    assert(queue.front().payload.size() == bigIdr.size() && queue.front().payload[0] == 0x5a);
    queue.pop();
    assert(queue.front().kind == SampleQueue::Kind::Sample && queue.front().ptsUs == 34333);
    queue.pop();
    assert(queue.front().kind == SampleQueue::Kind::Eos && queue.bufferedBytes() == 0);
    queue.pop();
    assert(queue.empty() && queue.writable());
}

}  // namespace

int main() {
    rotatesOnlyAtSyncWithoutDrifting();
    presentationSurvivesMuxRoundingWithoutShiftingLaterFrames();
    durationChangesFromTheOpeningSync();
    budgetsActualRateWithoutExtrapolatingOneKeyframe();
    firstFailureBelongsToOneRecording();
    preservesPriorAndConcurrentRecordings();
    collisionSkipsProtectedAndUnfinishedFiles();
    lateOrphanMarkerCannotBeInherited();
    failedStageRemainsRecoverableButNeverLive();
    indexRecoversOnlyMatchingCompleteAccessUnits();
    flagsMissingRotationIdrsWithoutFalsePositivesAfterCameraGaps();
    preDrainSampleQueuePreservesOrderAndReleasesOversizedBuffers();
}
