# Compatibility (nothing is verified on real devices yet: see docs/testing/results.md)
| Path | Status |
|---|---|
|Android H.264 sender to Linux CLI receiver|JNI sender path host-JVM tested on Linux; Android runtime unverified|
|Android sender to Android receiver|Sender + receiver + MediaCodec SurfaceView source implemented; host-JVM JNI callbacks tested; APK/device playback unverified|
|Windows sender/receiver|Planned; Winsock and platform capture/decoder needed|
|Sender to Smart TV|Android TV receiver app possible; other TVs only via their built-in casting|
|Ordinary monitor|Needs receiver hardware|
|PlayStation / Xbox as sender|No third-party screen capture path; unsupported|
|macOS, iOS|Later|
