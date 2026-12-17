# Changelog

## 0.4.2 — 2026-12-17 (development snapshot)

### Fixed
- Aligned the Kotlin Gradle Plugin to 2.1.20. This release supports the
  selected AGP 8.6.1 / Gradle 8.7 build line; Kotlin 2.0.21's documented AGP
  support range ended below AGP 8.6.
- Serialized Android `MediaCodec.signalEndOfInputStream()` with the codec
  callback HandlerThread so stopping capture cannot race an active codec
  callback or release operation.
- Made encrypted sender shutdown orderly. The JNI connect/send/close operations
  remain on one worker, a connection that completes after a close request
  immediately closes its newly created native handle, and executor shutdown no
  longer removes a queued native-close task.
- Explicitly disabled cleartext network traffic in the Android application
  manifest.

### Added
- Consolidated sender and receiver JNI checks into `tests/jni/jni_suite.py`;
  the shared JNI library is compiled once and reused by both JVM harnesses.
- Reworked the PCAP tests to call the audit module directly rather than spawning
  ten Python subprocesses; malformed/truncated/oversized pcap inputs now fail
  closed with explicit errors and without unbounded packet allocation.
- Added a static Android build-configuration audit to the native test suite.
  It checks AGP/Kotlin/Gradle/NDK pins, ABI and API levels, MediaProjection
  permission/type declarations, the libsodium Prefab link, signature checking
  of the official libsodium source archive, and the APK upload workflow.
- Advanced the Android preview package to version code 2 and version name
  `0.4.2-android-dev`.

### Validation in this workspace
- Independently executed C++ protocol/security/integration tests, 300/300 Noise
  differential cases, 12/12 synthetic PCAP tests (including truncated/oversized
  capture rejection), the combined host-JVM JNI suite, a two-virtual-endpoint UDP
  simulation, three FFmpeg H.264 loopback transfers, and 12/12 Android build-
  configuration checks. All of those individual commands passed.
- The complete `./build.sh` did not return a reliable exit code within this
  workspace's command deadline, so it is not recorded as a passing full-suite run.
- JNI and virtual-endpoint tests ran over local loopback. They are not physical
  wireless tests and do not validate Android MediaCodec or MediaProjection.
- Android Gradle/NDK build was not run in this environment because Android SDK,
  NDK and Gradle are unavailable. The APK workflow has not run on GitHub Actions.

### Not validated
- Android APK assembly, installation, screen capture and hardware H.264 encode/decode.
- Physical two-device wireless, Wi-Fi Direct, network roaming and real-world
  packet-loss behaviour.
- Official Noise test vectors, Monocypher backend compilation and independent
  security review.

## 0.4.1 — 2026-12-17 (development snapshot)

### Added
- Receiver pairing-code renewal from the Android UI, including automatic renewal
  at the ten-minute expiry and a one-tap copy action.
- JNI pairing-code rotation that retains an already authenticated video session
  while invalidating old pairing attempts and pending handshakes.
- Atomic native receiver-handle ownership in Kotlin to make repeated close calls
  idempotent and serialize close against code rotation.
- Sender-side IPv4 and hexadecimal pairing-code validation before starting capture.
- JNI regression coverage for active-session continuity, rejection of the old
  pairing code, and acceptance of the newly rotated code.

### Fixed
- Prevented the receiver UI from continuing to display a pairing code that its
  native responder no longer accepts after expiry.
- Revalidated sender settings after returning from Android's screen-capture
  permission prompt; IPv4 parsing now accepts ASCII decimal digits only.
- Wiped the temporary normalized pairing-code string after JNI rotation.
- Fixed an asynchronous ownership bug where the receiver cleared SPS/PPS bytes
  before the decoder HandlerThread had consumed them. The decoder now takes its
  own configuration and frame copies and wipes them after MediaCodec submission.
- Added wipeable bounded sender tasks so queued H.264 buffers are erased both
  after transmission and when backpressure or shutdown discards them.
- Wipe reassembly fragments when partial video access units are destroyed, and
  erase packet payload copies after native JNI delivery.
- Clear the sender form's one-time code after handing it to the foreground
  service, remove the code extra from the service Intent after reading it, and
  wipe the temporary random bytes used to generate receiver pairing codes.
- Wipe the temporary codec-configuration stream buffer after its SPS/PPS copies
  have been made.

### Validation in this workspace
- Secure-link integration suite passed, including active-session-preserving
  pairing-code rotation.
- Host-JVM bidirectional JNI test passed: existing session survived rotation,
  old code was rejected, new code established a session, shutdown completed
  within the 500 ms assertion.
- Host-JVM JNI sender-to-desktop receiver round-trip passed (10,652 bytes).
- Two virtual Linux UDP endpoints passed both encrypted file transfers with
  matching SHA-256 digests; this remains a loopback simulation.
- Three FFmpeg/libx264 H.264 loopback sessions passed byte equality and decode.
- Noise differential cross-check remained 300/300; PCAP synthetic checks passed
  10/10 when run individually.
- Full `./build.sh` did not complete inside the 240-second workspace execution
  limit after the PCAP test had begun. Do not treat that run as a full-suite pass.

### Not validated
- GitHub-hosted CI and Android APK assembly have not run.
- No Android SDK/NDK build, APK installation, MediaProjection capture, or Android
  MediaCodec execution has been performed.
- No physical wireless or Wi-Fi Direct test has been performed.
- Official Noise vectors, Monocypher compilation, and independent security
  review remain outstanding.

## 0.4.0 — 2026-12-17 (development snapshot)

### Added
- GitHub Actions native CI for C++, host-JVM JNI, virtual-endpoint, and H.264 tests.
- GitHub Actions Android debug APK build and artifact upload workflow.
- Dependabot configuration for GitHub Actions and Gradle dependencies.
- Security and contribution policies plus first-push instructions.

### Fixed
- Android native receiver shutdown now wakes the blocked UDP read immediately.
- MediaCodec stop/release is serialized on its callback HandlerThread.
- Android receiver codec-configuration cache access is synchronized across
  native and Activity lifecycle threads.
- Queued H.264 sender operations capture immutable format/configuration values.

### Validation in this workspace
- C++ unit and integration tests passed when run individually.
- Noise differential cross-check matched 300/300 cases against the independent
  local Python reference (official Noise vectors are still pending).
- PCAP synthetic audit passed 10/10 checks.
- Host-JVM JNI sender/receiver tests passed; shutdown measured 0 ms in one run.
- Two virtual Linux UDP endpoints completed two encrypted transfers with
  matching SHA-256 digests.
- Three valid FFmpeg/libx264 H.264 streams passed encrypted loopback transfer,
  byte equality, SHA-256 equality, ffprobe inspection, and FFmpeg decode.

### Not validated
- GitHub-hosted CI has not yet run.
- Android APK has not yet been built or installed.
- Android MediaProjection/MediaCodec, physical-device wireless, and Wi-Fi Direct
  have not been tested.
- Official Noise vectors, Monocypher compilation, and independent security
  review remain outstanding.
