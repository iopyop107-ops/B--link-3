// Encrypted file transfer to test two real devices. Not video streaming.
// Build with -DBLP_PRODUCTION: the unencrypted test transport (core/transport/link.hpp) then cannot be compiled in.
#ifndef BLP_PRODUCTION
#error "build tools/blink.cpp with -DBLP_PRODUCTION (see build.sh)"
#endif
#ifdef BLP_TEST_HOOKS
#error "test hooks must never be part of a shipped binary"
#endif
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <iostream>
#include <iterator>
#include <thread>
#include "../core/transport/secure_link.hpp"
#include "../core/transport/video_stream.hpp"
#include "h264_annexb.hpp"
using namespace blp;
using Clock = std::chrono::steady_clock;

static void say(const std::string& m) {  // UTC wall-clock stamp, so logs from two devices can be lined up
  auto now = std::chrono::system_clock::now();
  auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(now.time_since_epoch()).count();
  time_t t = ms / 1000; tm g{}; gmtime_r(&t, &g); char b[32]; std::strftime(b, sizeof b, "%H:%M:%S", &g);
  char f[8]; std::snprintf(f, sizeof f, ".%03d", int(ms % 1000));
  std::cout << "[" << b << f << "Z] " << m << std::endl;
}
static std::string who(const sockaddr_in& a) {
  char ip[INET_ADDRSTRLEN]; inet_ntop(AF_INET, &a.sin_addr, ip, sizeof ip); return std::string(ip) + ":" + std::to_string(ntohs(a.sin_port));
}

static int receiveMode(int port, const std::string& outPath, int maxSessions, const std::string& bindIp) {
  int idleLimit = 30;
  if (const char* e = std::getenv("BLINK_IDLE_SECONDS")) idleLimit = std::max(1, std::atoi(e));
  Udp s(port, bindIp);
  std::string code = newCode();
  std::cout << "pairing code: " << code << " (expires in 10 minutes)" << std::endl;
  Responder r(s, code);
  std::fill(code.begin(), code.end(), '\0');
  std::ofstream out; Reassembler re; uint32_t done = 0; uint64_t bytes = 0;
  int sessionNo = 0, finished = 0; bool in = false;
  auto lastActive = Clock::now();
  auto endSession = [&](const std::string& why, bool complete) {
    out.close(); say("session " + std::to_string(sessionNo) + " " + why + ", " + std::to_string(bytes) + " bytes written");
    if (complete) ++finished;
    in = false;
  };
  sockaddr_in from{};
  while (finished < maxSessions) {
    Bytes rec = s.recvRaw(from);
    auto now = Clock::now();
    if (in && now - lastActive > std::chrono::seconds(idleLimit)) endSession("INTERRUPTED (idle " + std::to_string(idleLimit) + " s); waiting for reconnect", false);
    if (!in && now - lastActive > std::chrono::seconds(300)) { say("no authenticated session for 300 s, giving up"); break; }
    if (rec.empty()) continue;
    auto e = r.handle(rec, from);
    if (e.kind == Responder::Kind::None) continue;
    lastActive = now;
    if (e.kind == Responder::Kind::Established) {
      if (in) endSession("REPLACED by a new authenticated session; previous transfer incomplete", false);
      ++sessionNo; bytes = 0; done = 0; re = Reassembler();
      std::string path = sessionNo == 1 ? outPath : outPath + "." + std::to_string(sessionNo);
      out.open(path, std::ios::binary | std::ios::trunc); in = true;
      say("session " + std::to_string(sessionNo) + " established with " + who(r.peer()) + " -> " + path);
    }
    if (e.packet && in) {
      Packet& k = *e.packet; Packet a; a.type = Ack; a.frame = k.frame;
      if (auto f = re.push(k)) { out.write((const char*)f->data(), f->size()); bytes += f->size(); done = k.frame; r.send(a); }
      else if (k.type == Video && done != 0 && k.frame == done) r.send(a);  // any duplicate fragment can recover a lost Ack
    }
    if (e.kind == Responder::Kind::Closed && in) endSession("closed by sender (authenticated Bye)", true);
  }
  auto& st = r.stats();
  say("records accepted=" + std::to_string(st.accepted) + " rejected=" + std::to_string(st.rejected) +
      " handshakes=" + std::to_string(st.handshakes) + " sessions=" + std::to_string(st.sessions));
  return finished >= maxSessions ? 0 : 1;
}


static int sendVideoMode(const std::string& ip, int port, const std::string& codeIn,
                         const std::string& file, int width, int height, int fps,
                         const std::string& bindIp) {
  auto code = normalizeCode(codeIn);
  if (!code) { std::cerr << "pairing code must be exactly 20 hex digits\n"; return 2; }
  if (port < 1 || port > 65535 || width < 2 || height < 2 || width > 8192 || height > 8192 || fps < 1 || fps > 120) {
    std::cerr << "invalid port, dimensions, or frame rate (dimensions <=8192, fps 1..120)\n"; return 2;
  }
  std::ifstream in(file, std::ios::binary);
  if (!in) { std::cerr << "cannot read H.264 input\n"; return 1; }
  in.seekg(0, std::ios::end);
  const std::streamoff inputSize = in.tellg();
  if (inputSize <= 0 || inputSize > static_cast<std::streamoff>(256u << 20)) {
    std::cerr << "H.264 input must be between 1 byte and 256 MiB\n"; return 1;
  }
  in.seekg(0, std::ios::beg);
  Bytes stream((std::istreambuf_iterator<char>(in)), {});
  if (stream.size() != static_cast<size_t>(inputSize)) {
    std::cerr << "could not read complete H.264 input\n"; return 1;
  }
  auto parsed = blink_tools::parseAnnexB(stream);
  crypto::wipe(stream.data(), stream.size());
  if (!parsed) { std::cerr << "input is not a supported Annex-B H.264 stream with SPS/PPS and access units\n"; return 1; }
  Udp udp(0, bindIp);
  const auto peer = addr(ip.c_str(), static_cast<uint16_t>(port));
  auto session = connectSecure(udp, peer, *code);
  std::fill(code->begin(), code->end(), '\0');
  if (!session) { std::cerr << "secure pairing failed\n"; return 1; }
  uint32_t frameId = 1;
  const bool configSent = sendH264AccessUnit(*session, udp, peer,
      parsed->codecConfig.data(), parsed->codecConfig.size(), frameId++, 0,
      static_cast<uint16_t>(width), static_cast<uint16_t>(height), kVideoFlagCodecConfig);
  if (!configSent) { std::cerr << "could not send H.264 codec configuration\n"; session->close(); return 1; }
  const auto start = Clock::now();
  size_t sent = 0, keyFrames = 0, bytes = parsed->codecConfig.size();
  for (size_t i = 0; i < parsed->accessUnits.size(); ++i) {
    const auto& unit = parsed->accessUnits[i];
    const uint64_t pts = static_cast<uint64_t>(i) * 1000000u / static_cast<uint64_t>(fps);
    const uint8_t videoFlags = unit.keyFrame ? kVideoFlagKeyFrame : 0;
    const auto due = start + std::chrono::microseconds(pts);
    std::this_thread::sleep_until(due);
    if (!sendH264AccessUnit(*session, udp, peer, unit.bytes.data(), unit.bytes.size(),
                            frameId++, pts, static_cast<uint16_t>(width), static_cast<uint16_t>(height), videoFlags)) {
      std::cerr << "video send failed at access unit " << i << "\n";
      session->close(); return 1;
    }
    ++sent; keyFrames += unit.keyFrame ? 1u : 0u; bytes += unit.bytes.size();
  }
  Packet bye; bye.type = Bye;
  for (int i = 0; i < 2; ++i) udp.sendRaw(session->seal(bye), peer);
  session->close();
  std::cout << "sent " << sent << " H.264 access units (" << keyFrames << " keyframes), "
            << bytes << " bytes including codec configuration\n";
  return 0;
}

static int receiveVideoMode(int port, const std::string& outPath, int maxSessions, const std::string& bindIp) {
  Udp s(port, bindIp);
  std::string code = newCode();
  std::cout << "pairing code: " << code << " (expires in 10 minutes)" << std::endl;
  Responder r(s, code);
  std::fill(code.begin(), code.end(), '\0');
  VideoReassembler re;
  std::ofstream out;
  int sessionNo = 0, finished = 0;
  uint64_t bytes = 0, frames = 0, accessUnits = 0;
  bool in = false;
  auto lastActivity = Clock::now();
  sockaddr_in from{};
  while (finished < maxSessions) {
    Bytes raw = s.recvRaw(from);
    auto now = Clock::now();
    if (raw.empty()) {
      if (!in && now - lastActivity > std::chrono::seconds(300)) break;
      continue;
    }
    auto event = r.handle(raw, from);
    if (event.kind == Responder::Kind::None) continue;
    lastActivity = now;
    if (event.kind == Responder::Kind::Established) {
      if (out.is_open()) out.close();
      ++sessionNo; bytes = frames = accessUnits = 0; re.reset();
      const std::string path = sessionNo == 1 ? outPath : outPath + "." + std::to_string(sessionNo);
      out.open(path, std::ios::binary | std::ios::trunc);
      if (!out) { std::cerr << "cannot open video output: " << path << "\n"; return 1; }
      in = true;
      say("encrypted video session established with " + who(r.peer()) + " -> " + path);
    }
    if (event.packet && in && event.packet->type == Video) {
      auto accessUnit = re.push(*event.packet);
      if (accessUnit) {
        out.write(reinterpret_cast<const char*>(accessUnit->data.data()),
                  static_cast<std::streamsize>(accessUnit->data.size()));
        if (!out) { std::cerr << "video output write failed\n"; return 1; }
        bytes += accessUnit->data.size(); ++accessUnits;
        if (!(accessUnit->flags & kVideoFlagCodecConfig)) ++frames;
      }
    }
    if (event.kind == Responder::Kind::Closed && in) {
      out.flush(); out.close(); in = false; ++finished;
      say("video session closed; video-frames=" + std::to_string(frames) +
          " codec/access-units=" + std::to_string(accessUnits) + " bytes=" + std::to_string(bytes) +
          " dependent-frames-dropped=" + std::to_string(re.droppedDependentFrames()));
    }
  }
  if (out.is_open()) out.close();
  const auto& st = r.stats();
  say("video receiver records accepted=" + std::to_string(st.accepted) +
      " rejected=" + std::to_string(st.rejected) + " sessions=" + std::to_string(st.sessions));
  return finished >= maxSessions ? 0 : 1;
}

static int sendMode(const std::string& ip, int port, const std::string& codeIn, const std::string& file, bool replayTest, int rateKbps, const std::string& bindIp) {
  auto code = normalizeCode(codeIn);
  if (!code) { std::cerr << "pairing code must be exactly 20 hex digits\n"; return 2; }
  std::ifstream in(file, std::ios::binary);
  if (!in) { std::cerr << "cannot read file\n"; return 1; }
  Bytes data((std::istreambuf_iterator<char>(in)), {});
  Udp s(0, bindIp); auto to = addr(ip.c_str(), port);
  auto ss = connectSecure(s, to, *code);
  std::fill(code->begin(), code->end(), '\0');
  if (!ss) { std::cerr << "pairing failed\n"; return 1; }
  say("paired and authenticated with " + ip + ":" + std::to_string(port));
  auto t0 = Clock::now();
  uint32_t id = 0, retries = 0, nextPacketSeq = 0; std::deque<Bytes> sent;
  for (size_t off = 0; off < data.size(); off += 16384) {
    Bytes chunk(data.begin() + off, data.begin() + std::min(data.size(), off + 16384));
    Packet m; m.frame = ++id;
    bool ok = false;
    for (int tries = 0; tries < 5 && !ok; ++tries) {
      retries += tries > 0;
      for (auto& k : fragment(m, chunk)) {
        if (nextPacketSeq == UINT32_MAX) { std::cerr << "packet sequence exhausted\n"; return 1; }
        k.seq = nextPacketSeq++;
        Bytes rec = ss->seal(k); s.sendRaw(rec, to); sent.push_back(rec); if (sent.size() > 64) sent.pop_front();
      }
      sockaddr_in from{};
      const auto ackDeadline = Clock::now() + std::chrono::seconds(1);
      while (!ok && Clock::now() < ackDeadline) {
        Bytes rec = s.recvRaw(from);
        if (rec.empty()) break;
        // Accept acknowledgements only from the endpoint to which this transfer is bound.
        if (from.sin_family != to.sin_family || from.sin_addr.s_addr != to.sin_addr.s_addr || from.sin_port != to.sin_port) continue;
        auto a = ss->open(rec);
        ok = a && a->type == Ack && a->frame == id;
      }
    }
    if (!ok) { std::cerr << "transfer failed (no acknowledgement; link down?)\n"; return 1; }
    if (rateKbps > 0) std::this_thread::sleep_for(std::chrono::milliseconds(chunk.size() * 8 / rateKbps));
  }
  if (replayTest) {  // every injected datagram below must be REJECTED by the receiver
    int replays = 0, tampered = 0, plain = 0;
    for (size_t i = sent.size() > 20 ? sent.size() - 20 : 0; i < sent.size(); ++i) { s.sendRaw(sent[i], to); ++replays; }
    for (size_t i = sent.size() > 20 ? sent.size() - 20 : 0; i < sent.size(); ++i) { Bytes t = sent[i]; t[t.size() / 2] ^= 0x40; s.sendRaw(t, to); ++tampered; }
    std::string marker = "PLAINTEXT-MUST-NOT-BE-ACCEPTED";
    for (int i = 0; i < 5; ++i) { Packet p; p.type = Video; p.frame = id + 1 + i; p.payload.assign(marker.begin(), marker.end()); s.send(p, to); ++plain; }
    Packet h; h.type = Hello; s.send(h, to); ++plain;
    std::this_thread::sleep_for(std::chrono::milliseconds(500));
    say("replay-test injected " + std::to_string(replays) + " replayed, " + std::to_string(tampered) + " tampered, " +
        std::to_string(plain) + " plaintext datagrams; receiver must report rejected >= " + std::to_string(replays + tampered + plain));
  }
  Packet bye; bye.type = Bye;
  for (int i = 0; i < 3; ++i) s.sendRaw(ss->seal(bye), to);
  ss->close();
  double sec = std::chrono::duration<double>(Clock::now() - t0).count();
  std::cout << data.size() << " bytes, " << data.size() * 8 / sec / 1e6 << " Mbit/s, " << retries << " chunk retries\n";
  return 0;
}

int main(int argc, char** argv) {
  std::string mode = argc > 1 ? argv[1] : "";
  try {
    if (mode == "receive" && argc >= 4 && argc <= 6) return receiveMode(std::stoi(argv[2]), argv[3], argc >= 5 ? std::stoi(argv[4]) : 1, argc >= 6 ? argv[5] : "0.0.0.0");
    if (mode == "video-receive" && argc >= 4 && argc <= 6) return receiveVideoMode(std::stoi(argv[2]), argv[3], argc >= 5 ? std::stoi(argv[4]) : 1, argc >= 6 ? argv[5] : "0.0.0.0");
    if (mode == "video-send" && argc >= 9 && argc <= 10) return sendVideoMode(argv[2], std::stoi(argv[3]), argv[4], argv[5], std::stoi(argv[6]), std::stoi(argv[7]), std::stoi(argv[8]), argc == 10 ? argv[9] : "0.0.0.0");
    if (mode == "send" && argc >= 6) {
      bool replay = false; int rate = 0; std::string bindIp = "0.0.0.0";
      for (int i = 6; i < argc; ++i) {
        if (!std::strcmp(argv[i], "--replay-test")) replay = true;
        else if (!std::strcmp(argv[i], "--rate-kbps") && i + 1 < argc) rate = std::stoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--bind-ip") && i + 1 < argc) bindIp = argv[++i];
        else { std::cerr << "unknown option " << argv[i] << "\n"; return 2; }
      }
      return sendMode(argv[2], std::stoi(argv[3]), argv[4], argv[5], replay, rate, bindIp);
    }
  } catch (const std::exception& e) { std::cerr << "error: " << e.what() << "\n"; return 2; }
  std::cerr << "usage: blink receive <port> <outfile> [sessions=1] [bind-ip=0.0.0.0]\n"
               "       blink send <ip> <port> <code> <file> [--replay-test] [--rate-kbps N] [--bind-ip IPv4]\n"
               "       blink video-receive <port> <output.h264> [sessions=1] [bind-ip=0.0.0.0]\n"
               "       blink video-send <ip> <port> <code> <input.h264> <width> <height> <fps> [bind-ip=0.0.0.0]\n";
  return 2;
}
