#include <jni.h>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include "core/transport/video_stream.hpp"

namespace {
using namespace blp;
struct NativeSender {
  Udp udp;
  sockaddr_in peer{};
  std::optional<Session> session;
  std::mutex mutex;
  uint32_t nextFrame = 1;
  uint16_t width = 0, height = 0;

  NativeSender(const std::string& ip, uint16_t port, const std::string& code)
      : udp(0, "0.0.0.0"), peer(addr(ip.c_str(), port)) {
    auto normalized = normalizeCode(code);
    if (!normalized) throw std::invalid_argument("pairing code must be 20 hexadecimal digits");
    auto connected = connectSecure(udp, peer, *normalized);
    std::fill(normalized->begin(), normalized->end(), '\0');
    if (!connected) throw std::runtime_error("secure pairing failed or receiver did not respond");
    session.emplace(std::move(*connected));
  }

  bool sendLocked(const uint8_t* bytes, size_t size, uint64_t pts, uint8_t flags) {
    if (!session || !session->isOpen() || size == 0 || width < 2 || height < 2 ||
        nextFrame == 0 || nextFrame == UINT32_MAX) return false;
    const uint32_t frameId = nextFrame++;
    return sendH264AccessUnit(*session, udp, peer, bytes, size, frameId, pts,
                              width, height, flags);
  }
  bool setFormat(uint16_t w, uint16_t h, const uint8_t* bytes, size_t size) {
    std::lock_guard<std::mutex> lock(mutex);
    if (w < 2 || h < 2 || w > 8192 || h > 8192) return false;
    width = w; height = h;
    return sendLocked(bytes, size, 0, kVideoFlagCodecConfig);
  }
  bool sendFrame(const uint8_t* bytes, size_t size, uint64_t pts, bool keyFrame) {
    std::lock_guard<std::mutex> lock(mutex);
    return sendLocked(bytes, size, pts, keyFrame ? kVideoFlagKeyFrame : 0);
  }
  void close() {
    std::lock_guard<std::mutex> lock(mutex);
    if (session && session->isOpen()) {
      Packet bye; bye.type = Bye;
      for (int i = 0; i < 2; ++i) udp.sendRaw(session->seal(bye), peer);
      session->close();
    }
    session.reset();
  }
};

void throwJava(JNIEnv* env, const char* message) {
  jclass cls = env->FindClass("java/lang/IllegalStateException");
  if (cls) env->ThrowNew(cls, message);
}
std::string fromJString(JNIEnv* env, jstring value) {
  if (!value) return {};
  const char* chars = env->GetStringUTFChars(value, nullptr);
  if (!chars) return {};
  std::string out(chars);
  env->ReleaseStringUTFChars(value, chars);
  return out;
}
bool copyByteArray(JNIEnv* env, jbyteArray array, std::vector<uint8_t>& out) {
  if (!array) return false;
  const jsize n = env->GetArrayLength(array);
  if (n <= 0 || static_cast<size_t>(n) > blp::kMaxFrame) return false;
  out.resize(static_cast<size_t>(n));
  env->GetByteArrayRegion(array, 0, n, reinterpret_cast<jbyte*>(out.data()));
  return !env->ExceptionCheck();
}
NativeSender* getHandle(jlong handle) {
  return reinterpret_cast<NativeSender*>(static_cast<intptr_t>(handle));
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_blink_app_capture_NativeVideoTransport_nativeConnect(
    JNIEnv* env, jobject, jstring host, jint port, jstring code) {
  try {
    const std::string ip = fromJString(env, host);
    std::string pairingCode = fromJString(env, code);
    if (ip.empty() || port < 1 || port > 65535) {
      std::fill(pairingCode.begin(), pairingCode.end(), '\0');
      throw std::invalid_argument("invalid receiver address or port");
    }
    try {
      auto sender = std::make_unique<NativeSender>(ip, static_cast<uint16_t>(port), pairingCode);
      std::fill(pairingCode.begin(), pairingCode.end(), '\0');
      return static_cast<jlong>(reinterpret_cast<intptr_t>(sender.release()));
    } catch (...) {
      std::fill(pairingCode.begin(), pairingCode.end(), '\0');
      throw;
    }
  } catch (const std::exception& e) {
    throwJava(env, e.what()); return 0;
  } catch (...) {
    throwJava(env, "unknown native connection error"); return 0;
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_blink_app_capture_NativeVideoTransport_nativeSetFormat(
    JNIEnv* env, jobject, jlong handle, jint width, jint height, jbyteArray csd) {
  NativeSender* sender = getHandle(handle);
  if (!sender || width < 2 || height < 2 || width > 8192 || height > 8192) return JNI_FALSE;
  std::vector<uint8_t> bytes;
  if (!copyByteArray(env, csd, bytes)) return JNI_FALSE;
  const bool ok = sender->setFormat(static_cast<uint16_t>(width), static_cast<uint16_t>(height),
                                    bytes.data(), bytes.size());
  blp::crypto::wipe(bytes.data(), bytes.size());
  return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_blink_app_capture_NativeVideoTransport_nativeSendFrame(
    JNIEnv* env, jobject, jlong handle, jbyteArray frame, jlong ptsUs, jboolean keyFrame) {
  NativeSender* sender = getHandle(handle);
  if (!sender) return JNI_FALSE;
  std::vector<uint8_t> bytes;
  if (!copyByteArray(env, frame, bytes)) return JNI_FALSE;
  const bool ok = sender->sendFrame(bytes.data(), bytes.size(),
                                    static_cast<uint64_t>(std::max<jlong>(0, ptsUs)), keyFrame == JNI_TRUE);
  blp::crypto::wipe(bytes.data(), bytes.size());
  return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_blink_app_capture_NativeVideoTransport_nativeClose(JNIEnv*, jobject, jlong handle) {
  NativeSender* sender = getHandle(handle);
  if (!sender) return;
  sender->close();
  delete sender;
}
