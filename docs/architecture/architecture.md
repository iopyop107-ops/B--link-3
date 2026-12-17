# Architecture
1. Platform layer creates an IP link: currently a user-selected IPv4 LAN/hotspot; Wi-Fi Direct negotiation is not implemented.
2. C++17 core runs over that link: discovery, BLP, Noise pairing, authenticated records and UDP transport. No internet server is required once the local link exists.
3. Android sender source uses MediaProjection + MediaCodec, then calls the same C++ core through JNI. H.264 access units are packetized and protected by the active Noise session.
4. Current Linux `video-receive` reassembles and writes an H.264 elementary stream. It is not a live renderer; an Android/TV decoder receiver is future work.

Decisions
- Core is IP-based, so link setup can change without changing the protocol.
- libsodium is the current crypto backend; Monocypher is not yet built or tested. Android builds require libsodium compiled for each packaged ABI.
- Sockets are POSIX (Linux, Android NDK). Windows needs a Winsock layer.
- Production data must always use the authenticated Noise session; plaintext transport must remain excluded from production builds.
