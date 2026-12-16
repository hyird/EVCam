#include "recording/mux_queue.h"
#include "recording/recovery_journal.h"

#include <cassert>
#include <latch>
#include <memory>
#include <thread>

namespace {
using namespace evcam::writer;
using Pipe = MuxQueue<std::unique_ptr<int>>;
using Lane = Pipe::Lane;

Pipe::Event& receive(Pipe& pipe) {
    Pipe::Load load{};
    bool done = false;
    for (;;) {
        if (auto* event = pipe.front(load, done)) return *event;
        assert(!done);
    }
}

void expectEnd(Pipe& pipe) {
    Pipe::Load load{};
    bool done = false;
    assert(!pipe.front(load, done) && done && !load.depth && !load.bytes);
}

// A disk stall pins exactly the front. Drain can still recycle the driver's
// buffer, fill the FIFO, and transfer a format change in timestamp order.
void blockedWriteAndTrailingEos() {
    Pipe pipe;
    std::latch pinned(1), full(1);
    constexpr int count = 3001;
    std::thread producer([&] {
        Lane lanes[2];
        for (int i = 0; i < count; ++i) {
            const int slot = (i / 30) % 2;
            auto& lane = lanes[slot];
            if (i % 30 == 0) {
                assert(lane.pushFormat(std::make_unique<int>(i)));
                assert(pipe.send(lane, slot, 20'000'000));
            }
            uint8_t bytes[] = {0, 0, 0, 1, 0x65, uint8_t(i), uint8_t(i >> 8)};
            assert(lane.pushSample(bytes, sizeof(bytes), 33333LL * i, i % 30 == 0));
            assert(pipe.send(lane, slot, 20'000'000));
            assert(lane.empty() && lane.bufferedBytes() == 0);
            if (i == 0) pinned.wait();
            // One sample is pinned; formats at 30, 60 and 90 also occupy slots.
            if (i == int(Pipe::kSlots) - 4) full.count_down();
        }
        pipe.close();
    });
    for (int i = 0; i < count; ++i) {
        const int slot = (i / 30) % 2;
        if (i % 30 == 0) {
            auto& format = receive(pipe);
            assert(format.entry.kind == Lane::Kind::Format && *format.entry.format == i && format.lane == slot);
            auto owner = std::move(format.entry.format);
            pipe.pop();
            assert(*owner == i);
        }
        const auto& event = receive(pipe);
        if (!i) {
            pinned.count_down();
            full.wait();
            assert(pipe.pressured());
        }
        assert(event.entry.kind == Lane::Kind::Sample && event.lane == slot);
        assert(event.entry.ptsUs == 33333LL * i && event.bitrate == 20'000'000);
        const auto& bytes = event.entry.payload;
        assert(bytes.size() == 7 && bytes[5] + 256 * bytes[6] == i);
        assert(event.digest.size == bytes.size() && event.digest.fingerprint == index::fingerprint(bytes.data(), bytes.size()));
        pipe.pop();
    }
    producer.join();
    expectEnd(pipe);
    assert(!pipe.pressured());
}

void bytePressureAndFailedWriter() {
    Pipe pipe;
    Lane lane;
    const std::vector<uint8_t> block(1U << 20, 0x77);
    for (int i = 0; i < 6; ++i) {
        assert(lane.pushSample(block.data(), block.size(), i, 0));
        assert(pipe.send(lane, 0, 0));
    }
    assert(pipe.pressured());
    for (int i = 0; i < 4; ++i) {
        assert(receive(pipe).entry.ptsUs == i && pipe.pressured());
        pipe.pop();
    }
    assert(!pipe.pressured());
    assert(!pipe.pop() && pipe.pop());
    // Even an IDR larger than the normal byte budget fits alone. The next
    // send cannot overwrite it; a storage fault must wake that sender.
    std::vector<uint8_t> idr(Pipe::kBytes + 1, 0x45);
    assert(lane.pushSample(idr.data(), idr.size(), 10, 1));
    const auto* original = lane.front().payload.data();
    assert(pipe.send(lane, 0, 0) && pipe.pressured());
    assert(receive(pipe).entry.payload.data() == original);
    std::latch attempting(1);
    std::thread drain([&] {
        assert(lane.pushFormat(std::make_unique<int>(42)));
        attempting.count_down();
        assert(!pipe.send(lane, 0, 0));
        assert(*lane.front().format == 42);
    });
    attempting.wait();
    pipe.close();
    drain.join();
    assert(receive(pipe).entry.ptsUs == 10 && pipe.pop());
    expectEnd(pipe);
}

void normalizedDigestSurvivesJournalAndRemux() {
    int fds[2];
    assert(::pipe(fds) == 0);
    RecoveryJournal journal;
    const uint8_t csd[] = {0x42, 0x01};
    assert(journal.begin(fds[1], true, 320, 240, csd, {}));
    const uint8_t unit[] = {0, 0, 0, 1, 0x26, 1, 0x88};
    assert(journal.append(0, true, recoveryDigest(unit, sizeof(unit))));
    assert(journal.append(33333, false, recoveryDigest(unit + 4, sizeof(unit) - 4)));
    assert(!journal.append(123, false, recoveryDigest(unit, 4)));
    assert(journal.flush());
    close(fds[1]);
    RecoveryHeader header{};
    assert(readRecoveryHeader(fds[0], header) == RecoveryRead::Ready);
    for (int i = 0; i < 2; ++i) {
        RecoverySample sample{};
        assert(readRecoverySample(fds[0], sample) == RecoveryRead::Ready);
        assert(sample.ptsUs == i * 33333 && sample.sync == !i && sample.size == sizeof(unit));
        uint8_t mp4[] = {0, 0, 0, 3, 0x26, 1, 0x88};
        assert(toAnnexB(mp4, sample));
        mp4[3] = 3;
        mp4[6] ^= 1;
        assert(!toAnnexB(mp4, sample));
    }
    RecoverySample extra{};
    assert(readRecoverySample(fds[0], extra) == RecoveryRead::End);
    close(fds[0]);
}
}  // namespace

int main() {
    blockedWriteAndTrailingEos();
    bytePressureAndFailedWriter();
    normalizedDigestSurvivesJournalAndRemux();
}
