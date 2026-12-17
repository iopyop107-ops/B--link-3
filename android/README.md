# B-Link Android encrypted H.264 sender + receiver (0.4.2 source preview)

This revision connects both Android `MediaProjection` + `MediaCodec` AVC/H.264
capture and Android receiver decoding to the existing C++ BLP/Noise encrypted UDP
transport through JNI. It is **application source, not a verified APK**: this workspace has
no Android SDK, NDK, Gradle installation, emulator, or physical Android device.

## What is implemented in source

- Android system consent via `MediaProjection` and a foreground media-projection service.
- Hardware/platform AVC encoder via `MediaCodec` surface input.
- JNI calls into the same C++ `connectSecure()` / `Session` / BLP implementation
  used by the Linux tools; no plaintext UDP fallback is present.
- H.264 codec-specific data (SPS/PPS) is sent as an authenticated configuration
  access unit, followed by fragmented authenticated video access units.
- UDP payload sizing uses 1100-byte plaintext fragments. With the 40-byte BLP
  header, 10-byte secure-record prefix and 16-byte AEAD tag, each datagram is
  1166 bytes, below the 1232-byte IPv6 UDP payload budget.
- A bounded 12-task sender queue keeps network I/O off the MediaCodec callback
  thread. On overflow, dependent pictures are dropped until the next keyframe,
  and cached codec configuration is sent again first. Queued frame/configuration
  buffers are wiped when sent or discarded.
- Decoder configuration and frame bytes are copied before crossing to its
  HandlerThread, then temporary copies are wiped after MediaCodec consumes them.
- `blink video-receive <port> <output.h264>` remains the desktop/Linux file receiver.
- The Android `ReceiverActivity` runs the native `Responder`, reassembles authenticated
  H.264 access units, and decodes them to a `SurfaceView` using Android `MediaCodec`.

## Build prerequisites

1. Android Studio with JDK 17, Android SDK Platform 35, Android NDK `27.2.12479018`, and CMake 3.22.1.
2. Build the official libsodium Android AAR using the helper script. From the repository root:

   ```sh
   export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
   # Install curl, tar, zip, and minisign first.
   ./android/scripts/build-libsodium-aar.sh
   ```

   The script downloads the official libsodium 1.0.22 stable source distribution,
   verifies the source archive with the upstream Minisign public key, invokes
   its `dist-build/android-aar.sh` workflow, and copies the full shared
   `libsodium-*.aar` package into `android/app/libs/`. Gradle consumes that AAR
   through Android Prefab, and CMake links the `sodium::sodium` target. No manual
   per-ABI `.so` copying is required. The upstream documentation describes the
   Android cross-compilation workflow and AAR/Prefab integration:
   https://doc.libsodium.org/installation
3. Build from Android Studio, or run:

   ```sh
   gradle -p android :app:assembleDebug
   ```

   The resulting debug APK is under `android/app/build/outputs/apk/debug/`.

### Cloud build (no local Android SDK required)

The repository includes `.github/workflows/android-apk.yml`. Push the project to
GitHub, open **Actions → Build B-Link Android APK → Run workflow**, then download
the `B-Link-debug-apk` artifact from the completed workflow. This workflow is
provided but has not yet been run or validated by a GitHub runner.

## Receiver and pairing procedure

For Android-to-Android preview, open **Receive a screen on this phone** on the receiver phone. It displays the local IPv4 address, UDP port `47000`, and a random 20-hex-character pairing code with a ten-minute lifetime. Use **Copy code** or select the text, then enter those values in the sender phone. You can manually generate a new code; the app also renews it at expiry. Rotation invalidates the previous code but keeps an already authenticated video session running. Press **Start screen capture** and approve Android's screen-sharing permission. Both phones need a direct local IP path; internet access is not required.

For Android-to-desktop testing, on the receiver computer, build the project with `./build.sh`, then run:

```sh
./build/blink video-receive 47000 received.h264
```

The receiver prints a one-time 20-hex-character pairing code. On the Android
sender, use the computer's local-network IPv4 address, UDP port `47000`, and
that code. Keep both devices on the same local network. Internet access is not
required, but the devices must have an IP path to each other. Press **Start screen
capture**, approve Android's system prompt, and stop from the persistent
notification or the app.

For a desktop-to-desktop transport test using an already encoded Annex-B H.264
file, run this on the sending machine after starting the receiver:

```sh
./build/blink video-send <receiver-ip> 47000 <20-hex-pairing-code> input.h264 1280 720 30
```

This exercises H.264 parsing and encrypted transport without Android capture.

Leave all receiver fields empty to use the existing private-file capture preview.

## Video protocol behavior and limitations

- H.264 is transmitted over authenticated encrypted UDP records; the sender
  requires successful Noise pairing before MediaCodec capture starts.
- Video is best-effort: this first streaming pass does not retransmit delayed
  video packets. The receiver discards dependent frames after a gap until a
  keyframe arrives. The encoder requests an I-frame every two seconds.
- Android source now includes a receiver `SurfaceView` and `MediaCodec` decoder; it has not been run on a device.
- Audio, Wi-Fi Direct negotiation, dynamic resolution/bitrate, device discovery, and remote keyframe-request feedback are not implemented.
- The command-line receiver writes the received H.264 elementary stream; it does not render a live window.
- QR pairing and remembered devices are not implemented.

## Verification boundary

Linux tests exercise encrypted H.264 packetization, fragmentation/reassembly,
keyframe recovery after a missing frame, and the UDP sender/receiver state
machine using synthetic byte fixtures. They do not exercise actual MediaCodec
output, Android JNI loading, an APK build, a physical Android phone, or a real
wireless link. A successful Linux transport test is not evidence that an Android
build or device stream has been verified.

## Android receiver implementation status

The app source includes a receiver activity and a native JNI UDP responder. On the receiving phone, open **Receive a screen on this phone**. It displays the phone's local IPv4 address, UDP port `47000`, and a randomly generated 20-hex-character pairing code (valid for ten minutes). The code can be copied, manually renewed, and is automatically renewed at expiry; rotating the code does not close an active secure stream. On the sending phone, enter that address, port and code in the sender screen, then grant Android's screen-capture permission.

The receiver decrypts/authenticates BLP records in native code, reassembles H.264 access units, and passes codec configuration and frames to a single-threaded Android `MediaCodec` decoder attached to a `SurfaceView`. If the decoder falls behind, dependent pictures are dropped until the next keyframe. The native UDP receiver and H.264 decoder source are present, but **this Android activity has not been built or run on an Android SDK/device in the current environment**. The host-JVM JNI test only validates the C++/JNI callback path over loopback; it does not validate Android's MediaCodec implementation or device networking.

### Native dependency

The project uses the full shared libsodium AAR with Prefab; enabled ABIs are
`arm64-v8a`, `armeabi-v7a` and `x86_64`. The `.aar` is generated locally or in
the workflow and is not bundled in this source archive. The CMake build fails
with `find_package(sodium)` if the AAR is missing.

## Lifecycle and CI notes (v0.4.2 development)

The receiver wakes its UDP worker during shutdown instead of waiting for its
one-second receive timeout. `MediaCodec.signalEndOfInputStream()`, finalization
and release are serialized on its callback `HandlerThread`. The encrypted
sender keeps connect/send/native-close on one worker; if a close is requested
while pairing is still in progress, a late native handle is immediately closed
rather than being published after shutdown. A graceful executor shutdown keeps
the queued native-close task instead of cancelling it. The manifest disables
cleartext network traffic.

The build uses AGP 8.6.1, Kotlin Gradle Plugin 2.1.20 and Gradle 8.7. Kotlin
2.1.20's published compatibility range includes AGP 8.7.2 and Gradle 8.12.1,
while AGP 8.6 requires at least Gradle 8.7. The native test script includes a
12-check static Android build-configuration audit, but this is not a substitute
for an Android SDK/NDK APK build. Android lifecycle behavior still needs an
instrumented-device test.

GitHub Actions are defined in `.github/workflows/`: the native CI workflow runs
on pushes and pull requests, while the Android workflow creates a debug APK
artifact when Android or core source changes. The workflows are committed as
source configuration; they are not evidence of a successful hosted build until
a GitHub run completes.
