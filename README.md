# B-Link

B-Link is an offline-first, encrypted local-network screen-streaming project. The current core is C++17 over IPv4 UDP, with Noise-based code pairing and authenticated encrypted records. The Android source now contains MediaProjection + MediaCodec H.264 sender and receiver paths that share the same C++ Noise/BLP transport through JNI. The project is still an engineering prototype: no Android APK or physical-device wireless test has been completed in this environment.

## Build and test the C++ core (Linux)

```sh
./build.sh
```

Requirements: g++ (C++17), Python 3, libsodium and Python `cryptography`. If `javac` and `java` are installed, the script builds the host JNI library once and runs sender and receiver JVM harnesses; these are host tests and are skipped without a JDK. Set `RUN_EXTENDED_E2E=1` for the longer stochastic lossy-proxy/reconnect soak test.

Build the secure CLI with `-DBLP_PRODUCTION` (required):

```sh
g++ -std=c++17 -O2 -DBLP_PRODUCTION tools/blink.cpp -lsodium -pthread -o build/blink
```

Encrypted file transfer commands:

```sh
./build/blink receive 47000 received.bin
./build/blink send <receiver-ip> 47000 <20-hex-pairing-code> input.bin
```

Encrypted H.264 receiver:

```sh
./build/blink video-receive 47000 received.h264
```

The video receiver prints a one-time pairing code and writes authenticated H.264 codec configuration and access units to an elementary-stream file. It does not render a live picture. To send an existing Annex-B H.264 stream through the same encrypted channel:

```sh
./build/blink video-send <receiver-ip> 47000 <20-hex-pairing-code> input.h264 1280 720 30
```

The sender validates SPS/PPS and access-unit structure, sends codec configuration first, and paces pictures using the supplied frame rate. It is a test/desktop sender; Android live capture uses MediaProjection + MediaCodec in the app source.

## Android sender and receiver source

Open `android/` in Android Studio. The native build uses the NDK, CMake and the official libsodium Android AAR through Prefab. Run `android/scripts/build-libsodium-aar.sh` with `ANDROID_NDK_HOME` set, or use the manual GitHub Actions workflow in `.github/workflows/android-apk.yml` to build a debug APK in the cloud. Follow `android/README.md` for details and receiver setup. The sender asks for the receiver's local IPv4 address, UDP port and pairing code, then requests Android's screen-capture consent. The receiver activity shows its IP, fixed UDP port and temporary pairing code; the code expires after ten minutes, can be copied or renewed manually, and auto-renews without interrupting an already established stream. If the sender receiver fields are left blank, the private-file H.264 capture mode is used.

The Android sender and receiver sources are not an APK and are not runtime-verified here. This Linux environment has no Android SDK/NDK or Gradle installation, emulator or attached Android device. Host-JVM/JNI tests prove the C++ sender and receiver JNI paths exchange authenticated packets and invoke Java callbacks on Linux; they do not prove Android ABI, Android JNI loading, MediaProjection or Android MediaCodec operation. The decoder takes independent SPS/PPS and frame copies before posting to its HandlerThread, and the sender wipes queued H.264 buffers on send or discard. Sender connect/send/close are serialized on one worker, and codec EOS signaling is serialized on the MediaCodec callback thread. These are source-level fixes, not device validation. The cloud workflow has been authored but has not been run in GitHub Actions.

## Current limitations

- Real wireless and physical two-device tests are still required.
- Video uses best-effort UDP. The receiver discards dependent pictures after a gap until the next keyframe; remote keyframe requests and retransmission are not implemented.
- The Linux CLI receiver writes an H.264 stream instead of displaying it. An Android receiver/decoder is present in source but has not been built or tested on a phone.
- Wi-Fi Direct negotiation, audio, adaptive bitrate/resolution, QR pairing, trusted devices, Windows/macOS/iOS applications and smart-TV integration remain incomplete.
- Monocypher and official Noise test vectors remain untested. There is no independent security audit.

See `docs/testing/results.md` and `docs/testing/VIDEO_STREAM_MILESTONE_2026-12-16.md` for exact verification boundaries. The real-H.264 loopback test is invoked by `build.sh` when both FFmpeg and FFprobe are installed; it checks 320x180, 640x360 and 1280x720 sample streams over separate secure sessions.

### Android receiver

An Android receiver activity is now included in source. It starts the native Noise/BLP responder, displays a local IP/port and a temporary pairing code, supports one-tap code copying and renewal, auto-renews the pairing code after ten minutes while preserving an active stream, and feeds authenticated H.264 access units into Android `MediaCodec` for display on a `SurfaceView`. See `android/README.md` for setup. This source has not yet been built with Android SDK/NDK or run on a phone; only the JNI callback path has a host-JVM loopback test.

## GitHub automation and current validation boundary

The repository includes GitHub Actions for native tests and Android debug APK
assembly. See [`docs/testing/GITHUB_CI.md`](docs/testing/GITHUB_CI.md) for the
first-push procedure and artifact download steps. A static Android build-config
audit is included in `./build.sh`; it does not replace an actual SDK/NDK build.
Workflows have been authored but have **not yet run on a GitHub-hosted runner**
in this snapshot. The complete `build.sh` did not return a reliable exit code
in this workspace; the JNI, PCAP, virtual-endpoint, H.264 and Android config
suites were therefore verified independently.

The Android sender/receiver source is still a preview. Linux loopback tests,
host-JVM JNI tests, and FFmpeg H.264 loopback tests do not certify Android
MediaCodec, Android JNI loading, or physical Wi-Fi/Wi-Fi Direct. See
[`android/README.md`](android/README.md) and
[`SECURITY.md`](SECURITY.md) before testing with sensitive screen content.
