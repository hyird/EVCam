#pragma once

#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>

namespace evcam {

// One process lifetime, opened by the media library loader. The Java reader owns
// the peer. No writer waits for storage, attaches to the JVM or shares a buffer.
class LogChannel {
public:
    ~LogChannel() {
        const int fd = writer_.load();
        if (fd >= 0) close(fd);
    }

    int openReader() {
        int pair[2];
        if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, pair) != 0) return -1;
        writer_.store(pair[1]);
        return pair[0];
    }

    void send(char level, const char* text, size_t length) {
        const int fd = writer_.load();
        if (fd < 0) return;
        using namespace std::chrono;
        int64_t millis = duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
        uint32_t lost = dropped_.exchange(0);
        // Native byte order, no padding. A packet is accepted whole or discarded.
        iovec fields[]{{&millis, sizeof(millis)}, {&lost, sizeof(lost)}, {&level, 1},
                       {const_cast<char*>(text), length}};
        msghdr message{};
        message.msg_iov = fields;
        message.msg_iovlen = sizeof(fields) / sizeof(fields[0]);
        if (sendmsg(fd, &message, MSG_DONTWAIT | MSG_NOSIGNAL) < 0) dropped_.fetch_add(lost + 1);
    }

private:
    std::atomic<int> writer_{-1};
    std::atomic<uint32_t> dropped_{0};
};

}  // namespace evcam
