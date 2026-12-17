#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <set>
#include <thread>
#include "../../core/transport/video_stream.hpp"
#include "../check.hpp"
using namespace blp;
using Clock = std::chrono::steady_clock;

static Bytes fixture(size_t n, uint8_t seed) {
  Bytes b(n);
  for (size_t i = 0; i < n; ++i) b[i] = static_cast<uint8_t>((i * 31 + seed) & 0xff);
  if (n >= 5) { b[0] = 0; b[1] = 0; b[2] = 0; b[3] = 1; b[4] = 0x65; }
  return b;
}

int main() {
  // Fragment reassembly accepts out-of-order pieces but ignores duplicates and
  // refuses inconsistent metadata instead of mixing two different access units.
  {
    VideoReassembler re;
    Packet a; a.type = Video; a.codec = kVideoCodecH264; a.flags = kVideoFlagKeyFrame;
    a.frame = 9; a.width = 640; a.height = 360; a.pts_us = 9000; a.frags = 2; a.frag = 1;
    a.payload = Bytes{4, 5, 6};
    CHECK(!re.push(a));
    CHECK(!re.push(a)); // duplicate fragment
    Packet b = a; b.frag = 0; b.payload = Bytes{1, 2, 3};
    auto assembled = re.push(b);
    CHECK(assembled && assembled->data == Bytes({1, 2, 3, 4, 5, 6}));
    CHECK(assembled->frame == 9 && assembled->width == 640);
    Packet newer = a; newer.frame = 10; newer.frag = 0; newer.flags = 0; newer.payload = Bytes{7};
    CHECK(!re.push(newer));
    newer.frag = 1; newer.width = 800; // conflicting metadata invalidates partial frame
    CHECK(!re.push(newer));
    CHECK(re.pending() == 0);
  }
  Udp receiver(0, "127.0.0.1");
  const uint16_t port = receiver.port();
  const std::string code = newCode();
  std::mutex mu;
  std::condition_variable cv;
  std::vector<VideoAccessUnit> received;
  std::vector<uint32_t> packetSequences;
  std::atomic<bool> receiverFailed{false};
  std::atomic<uint64_t> droppedDependent{0};

  std::thread server([&] {
    try {
      Responder responder(receiver, code);
      VideoReassembler assembler;
      const auto deadline = Clock::now() + std::chrono::seconds(12);
      while (Clock::now() < deadline) {
        sockaddr_in from{};
        Bytes raw = receiver.recvRaw(from);
        if (raw.empty()) continue;
        auto event = responder.handle(raw, from);
        if (event.packet && event.packet->type == Video) {
          {
            std::lock_guard<std::mutex> lock(mu);
            packetSequences.push_back(event.packet->seq);
          }
          auto completed = assembler.push(*event.packet);
          if (completed) {
            std::lock_guard<std::mutex> lock(mu);
            received.push_back(std::move(*completed));
            cv.notify_all();
          }
        }
        if (event.kind == Responder::Kind::Closed) break;
      }
      droppedDependent = assembler.droppedDependentFrames();
    } catch (...) { receiverFailed = true; cv.notify_all(); }
  });

  Udp sender(0, "127.0.0.1");
  const auto peer = addr("127.0.0.1", port);
  auto session = connectSecure(sender, peer, code);
  CHECK(session.has_value());
  const uint16_t width = 1280, height = 720;
  Bytes config = fixture(47, 7);
  Bytes key = fixture(9000, 11);
  Bytes delta = fixture(2500, 19);
  Bytes lostRecovery = fixture(1400, 23);
  Bytes recoveredKey = fixture(5000, 29);

  CHECK(sendH264AccessUnit(*session, sender, peer, config.data(), config.size(), 1, 0, width, height, kVideoFlagCodecConfig));
  CHECK(sendH264AccessUnit(*session, sender, peer, key.data(), key.size(), 2, 33333, width, height, kVideoFlagKeyFrame));
  CHECK(sendH264AccessUnit(*session, sender, peer, delta.data(), delta.size(), 3, 66666, width, height, 0));
  // Frame 4 is deliberately absent. Frame 5 is dependent and must be dropped.
  CHECK(sendH264AccessUnit(*session, sender, peer, lostRecovery.data(), lostRecovery.size(), 5, 133332, width, height, 0));
  CHECK(sendH264AccessUnit(*session, sender, peer, recoveredKey.data(), recoveredKey.size(), 6, 166665, width, height, kVideoFlagKeyFrame));

  Packet bye; bye.type = Bye;
  sender.sendRaw(session->seal(bye), peer);
  session->close();

  {
    std::unique_lock<std::mutex> lock(mu);
    cv.wait_for(lock, std::chrono::seconds(3), [&] { return received.size() >= 4 || receiverFailed.load(); });
  }
  server.join();
  CHECK(!receiverFailed.load());
  CHECK(received.size() == 4);
  CHECK(droppedDependent == 1);
  CHECK(received[0].flags == kVideoFlagCodecConfig && received[0].data == config);
  CHECK(received[1].frame == 2 && received[1].data == key);
  CHECK(received[2].frame == 3 && received[2].data == delta);
  CHECK(received[3].frame == 6 && (received[3].flags & kVideoFlagKeyFrame) && received[3].data == recoveredKey);
  CHECK(packetSequences.size() == 20);
  CHECK(std::set<uint32_t>(packetSequences.begin(), packetSequences.end()).size() == packetSequences.size());
  CHECK(packetSequences.front() == 0 && packetSequences.back() == packetSequences.size() - 1);

  // Validate the encrypted record budget and reject malformed video metadata.
  crypto::Key tx{}, rx{}; crypto::random(tx.data(), tx.size()); crypto::random(rx.data(), rx.size());
  Session budget(tx, rx);
  Packet p; p.type = Video; p.frame = 1; p.payload.assign(kVideoPayload, 0x44);
  Bytes record = budget.seal(p);
  CHECK(record.size() == kVideoPayload + 66 && record.size() <= 1232);
  CHECK(record.size() < kVideoPayload + 80);
  CHECK(!sendH264AccessUnit(budget, [](const Bytes&) { return true; }, nullptr, 1, 1, 1, 10, 10, kVideoFlagKeyFrame));
  CHECK(!sendH264AccessUnit(budget, [](const Bytes&) { return true; }, config.data(), config.size(), 2, 0, 9000, 720, kVideoFlagKeyFrame));
  budget.close();
}
