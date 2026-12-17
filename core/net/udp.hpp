#pragma once
#include <arpa/inet.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>
#include <stdexcept>
#include <string>
#include "../protocol/blp.hpp"
namespace blp {
inline sockaddr_in addr(const char* ip, uint16_t port) {
  sockaddr_in a{}; a.sin_family = AF_INET; a.sin_port = htons(port);
  if (inet_pton(AF_INET, ip, &a.sin_addr) != 1) throw std::invalid_argument(std::string("invalid IPv4 address: ") + ip);
  return a;
}
struct Udp {
  int fd;
  explicit Udp(uint16_t port = 0, const std::string& bindIp = "0.0.0.0") : fd(socket(AF_INET, SOCK_DGRAM, 0)) {
    if (fd < 0) throw std::runtime_error("socket creation failed");
    int on = 1, buf = 4 << 20; timeval t{1, 0};
    (void)setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &on, sizeof on);
    (void)setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf, sizeof buf);
    (void)setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t);
    sockaddr_in a{};
    try { a = addr(bindIp.c_str(), port); }
    catch (...) { close(fd); throw; }
    if (bind(fd, (sockaddr*)&a, sizeof a)) { close(fd); throw std::runtime_error("bind failed on " + bindIp + ":" + std::to_string(port)); }
  }
  Udp(const Udp&) = delete;
  ~Udp() { close(fd); }
  uint16_t port() const { sockaddr_in a{}; socklen_t n = sizeof a; getsockname(fd, (sockaddr*)&a, &n); return ntohs(a.sin_port); }
  // Wake a thread blocked in recvRaw() without waiting for the socket timeout.
  // The one-byte loopback datagram is consumed only as a shutdown signal; callers
  // must flip their stop flag before invoking wake().
  bool wake() const noexcept {
    sockaddr_in self{};
    self.sin_family = AF_INET;
    self.sin_port = htons(port());
    self.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    const uint8_t byte = 0;
    return sendto(fd, &byte, sizeof byte, 0, reinterpret_cast<const sockaddr*>(&self), sizeof self) == 1;
  }
  bool sendRaw(const Bytes& b, const sockaddr_in& to) {
    return !b.empty() && sendto(fd, b.data(), b.size(), 0, (const sockaddr*)&to, sizeof to) == (ssize_t)b.size();
  }
  bool send(const Packet& k, const sockaddr_in& to) { return sendRaw(encode(k), to); }
  Bytes recvRaw(sockaddr_in& from) {  // empty after 1 s of silence
    uint8_t b[2048]; socklen_t len = sizeof from;
    ssize_t n = recvfrom(fd, b, sizeof b, 0, (sockaddr*)&from, &len);
    return n > 0 ? Bytes(b, b + n) : Bytes{};
  }
  std::optional<Packet> recv(sockaddr_in& from) {  // nullopt after 1 s of silence
    uint8_t b[2048];
    for (int tries = 0; tries < 64; ++tries) {
      socklen_t len = sizeof from;
      ssize_t n = recvfrom(fd, b, sizeof b, 0, (sockaddr*)&from, &len);
      if (n < 0) break;
      if (auto k = decode(b, n)) return k;
    }
    return std::nullopt;
  }
};
}
