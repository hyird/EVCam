#include "diagnostics/log_channel.h"
#include "diagnostics/pixel_format.h"
#include "diagnostics/timing.h"

#include <array>
#include <cassert>
#include <cstring>
#include <string>
#include <thread>

namespace {

std::string receive(int fd, uint32_t expectedLoss = 0) {
    char packet[2048];
    const auto size = recv(fd, packet, sizeof(packet), 0);
    assert(size >= 13);
    int64_t timestamp;
    uint32_t lost;
    std::memcpy(&timestamp, packet, 8);
    std::memcpy(&lost, packet + 8, 4);
    assert(timestamp > 0 && lost == expectedLoss);
    return {packet + 12, static_cast<size_t>(size - 12)};
}

}  // namespace

int main() {
    using namespace std::chrono_literals;
    evcam::WarningGate preview, encoder;
    const auto start = std::chrono::steady_clock::time_point{};
    assert(preview.admit(start));
    assert(!preview.admit(start + 4999ms));
    assert(encoder.admit(start + 4999ms));
    assert(preview.admit(start + 5s));
    assert(!encoder.admit(start + 5s));
    assert(std::strcmp(evcam::pixelFormatName(0x22), "IMPLEMENTATION_DEFINED") == 0);
    assert(std::strcmp(evcam::pixelFormatName(0x7f000789), "VENDOR_OR_OTHER") == 0);
    evcam::LogChannel channel;
    int reader = channel.openReader();
    assert(reader >= 0);
    std::thread renderer([&] { channel.send('I', "HAL", 3); });
    channel.send('E', "MP4", 3);
    renderer.join();
    const auto a = receive(reader), b = receive(reader);
    assert((a == "IHAL" && b == "EMP4") || (a == "EMP4" && b == "IHAL"));

    // A stopped reader cannot block encoding or splice two records together.
    std::array<char, 1500> body{};
    constexpr int writes = 4096;
    for (int i = 0; i < writes; ++i) channel.send('I', body.data(), body.size());
    char buffer[2048];
    int accepted = 0;
    while (const auto size = recv(reader, buffer, sizeof(buffer), 0)) {
        if (size < 0) { assert(errno == EAGAIN); break; }
        assert(size == 1513);
        ++accepted;
    }
    assert(accepted > 0 && accepted < writes);
    channel.send('W', "recovered", 9);
    assert(receive(reader, writes - accepted) == "Wrecovered");
    close(reader);
    channel.send('E', "closed", 6);
}
