#include <jni.h>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include "core/transport/video_stream.hpp"

namespace {
using namespace blp;

struct NativeReceiver {
  JavaVM* vm = nullptr;
  jobject callback = nullptr;
  jclass callbackClass = nullptr;
  jmethodID onState = nullptr;
  jmethodID onConfig = nullptr;
  jmethodID onFrame = nullptr;
  Udp udp;
  std::unique_ptr<Responder> responder;
  std::mutex responderMutex;
  VideoReassembler reassembler;
  std::atomic<bool> running{true};
  std::thread worker;

  NativeReceiver(JNIEnv* env, uint16_t port, const std::string& code, jobject target)
      : udp(port, "0.0.0.0") {
    if (code.empty() || !target) throw std::invalid_argument("pairing code and callback are required");
    if (env->GetJavaVM(&vm) != JNI_OK) throw std::runtime_error("could not obtain JavaVM");
    try {
      callback = env->NewGlobalRef(target);
      jclass local = env->GetObjectClass(target);
      if (local) {
        callbackClass = static_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
      }
      if (!callback || !callbackClass || env->ExceptionCheck())
        throw std::runtime_error("could not retain receiver callback");
      onState = env->GetMethodID(callbackClass, "onNativeState", "(Ljava/lang/String;)V");
      onConfig = env->GetMethodID(callbackClass, "onNativeVideoConfig", "(II[B)V");
      onFrame = env->GetMethodID(callbackClass, "onNativeVideoFrame", "(JZ[B)V");
      if (!onState || !onConfig || !onFrame || env->ExceptionCheck())
        throw std::runtime_error("receiver callback methods have incorrect signatures");
      responder = std::make_unique<Responder>(udp, code);
      worker = std::thread([this] { run(); });
    } catch (...) {
      if (env->ExceptionCheck()) env->ExceptionClear();
      releaseRefs(env);
      throw;
    }
  }

  ~NativeReceiver() {
    stop();
    bool didAttach = false;
    JNIEnv* env = attach(didAttach);
    if (env) releaseRefs(env);
    detach(didAttach);
  }

  void releaseRefs(JNIEnv* env) {
    if (callback) { env->DeleteGlobalRef(callback); callback = nullptr; }
    if (callbackClass) { env->DeleteGlobalRef(callbackClass); callbackClass = nullptr; }
  }

  JNIEnv* attach(bool& didAttach) {
    didAttach = false;
    JNIEnv* env = nullptr;
    const jint state = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (state == JNI_OK) return env;
    if (state != JNI_EDETACHED) return nullptr;
#if defined(__ANDROID__)
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
#else
    if (vm->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) return nullptr;
#endif
    didAttach = true;
    return env;
  }

  void detach(bool didAttach) { if (didAttach) vm->DetachCurrentThread(); }

  void state(const char* text) {
    bool didAttach = false; JNIEnv* env = attach(didAttach);
    if (env) {
      jstring value = env->NewStringUTF(text);
      if (value) { env->CallVoidMethod(callback, onState, value); env->DeleteLocalRef(value); }
      if (env->ExceptionCheck()) env->ExceptionClear();
    }
    detach(didAttach);
  }

  void bytesCallback(jmethodID method, jint width, jint height, jlong pts, jboolean key,
                     const Bytes& data, bool config) {
    if (data.empty() || data.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) return;
    bool didAttach = false; JNIEnv* env = attach(didAttach);
    if (!env) return;
    jbyteArray array = env->NewByteArray(static_cast<jsize>(data.size()));
    if (array) {
      env->SetByteArrayRegion(array, 0, static_cast<jsize>(data.size()),
                              reinterpret_cast<const jbyte*>(data.data()));
      if (!env->ExceptionCheck()) {
        if (config) env->CallVoidMethod(callback, method, width, height, array);
        else env->CallVoidMethod(callback, method, pts, key, array);
      }
      env->DeleteLocalRef(array);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    detach(didAttach);
  }

  void run() {
    state("LISTENING");
    sockaddr_in from{};
    while (running.load()) {
      Bytes raw = udp.recvRaw(from);
      if (!running.load()) break;
      if (raw.empty()) continue;
      Responder::Event event;
      {
        std::lock_guard<std::mutex> lock(responderMutex);
        event = responder->handle(raw, from);
      }
      if (event.kind == Responder::Kind::Established) {
        reassembler.reset();
        state("CONNECTED");
      }
      if (event.packet && event.packet->type == Video) {
        auto unit = reassembler.push(*event.packet);
        if (unit) {
          if (unit->flags & kVideoFlagCodecConfig) {
            bytesCallback(onConfig, unit->width, unit->height, 0, JNI_FALSE, unit->data, true);
          } else {
            bytesCallback(onFrame, 0, 0, static_cast<jlong>(unit->pts_us),
                          (unit->flags & kVideoFlagKeyFrame) ? JNI_TRUE : JNI_FALSE,
                          unit->data, false);
          }
          crypto::wipe(unit->data.data(), unit->data.size());
        }
        crypto::wipe(event.packet->payload.data(), event.packet->payload.size());
      }
      if (event.kind == Responder::Kind::Closed) {
        reassembler.reset();
        state("DISCONNECTED");
      }
    }
    state("STOPPED");
  }

  bool rotatePairingCode(const std::string& code) {
    std::lock_guard<std::mutex> lock(responderMutex);
    if (!responder || !running.load()) return false;
    responder->rotateCode(code);
    return true;
  }

  void stop() {
    if (!running.exchange(false)) return;
    // recvRaw() normally has a one-second timeout. Wake it immediately so
    // Activity/Service teardown does not block the Android main thread.
    (void)udp.wake();
    if (worker.joinable()) worker.join();
    responder.reset();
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
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_blink_app_capture_NativeVideoReceiver_nativeStartReceiver(
    JNIEnv* env, jobject, jint port, jstring code, jobject callback) {
  try {
    if (port < 1 || port > 65535) throw std::invalid_argument("receiver port must be 1..65535");
    std::string pairingCode = fromJString(env, code);
    try {
      auto receiver = std::make_unique<NativeReceiver>(env, static_cast<uint16_t>(port), pairingCode, callback);
      std::fill(pairingCode.begin(), pairingCode.end(), '\0');
      return static_cast<jlong>(reinterpret_cast<intptr_t>(receiver.release()));
    } catch (...) {
      std::fill(pairingCode.begin(), pairingCode.end(), '\0');
      throw;
    }
  } catch (const std::exception& e) { throwJava(env, e.what()); return 0; }
  catch (...) { throwJava(env, "unknown native receiver error"); return 0; }
}


extern "C" JNIEXPORT jboolean JNICALL
Java_org_blink_app_capture_NativeVideoReceiver_nativeRotatePairingCode(
    JNIEnv* env, jobject, jlong handle, jstring code) {
  auto* receiver = reinterpret_cast<NativeReceiver*>(static_cast<intptr_t>(handle));
  if (!receiver) return JNI_FALSE;
  std::string pairingCode = fromJString(env, code);
  bool ok = false;
  try {
    auto normalized = blp::normalizeCode(pairingCode);
    if (normalized) {
      ok = receiver->rotatePairingCode(*normalized);
      std::fill(normalized->begin(), normalized->end(), '\0');
    }
    std::fill(pairingCode.begin(), pairingCode.end(), '\0');
    return ok ? JNI_TRUE : JNI_FALSE;
  } catch (...) {
    std::fill(pairingCode.begin(), pairingCode.end(), '\0');
    return JNI_FALSE;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_org_blink_app_capture_NativeVideoReceiver_nativeStopReceiver(JNIEnv* env, jobject, jlong handle) {
  auto* receiver = reinterpret_cast<NativeReceiver*>(static_cast<intptr_t>(handle));
  if (!receiver) return;
  receiver->stop();
  receiver->releaseRefs(env);
  delete receiver;
}
