#!/usr/bin/env python3
"""Compile the host JNI library once, then exercise sender and receiver paths.

These are Linux/JVM and UDP-loopback tests; they do not validate Android ABI,
MediaProjection, MediaCodec hardware, Wi-Fi or physical two-device networking.
"""
from __future__ import annotations

import hashlib
import os
import pathlib
import re
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import time

ROOT = pathlib.Path(__file__).resolve().parents[2]
BUILD = ROOT / "build"
BLINK = BUILD / "blink"


def require(command: str) -> None:
    if shutil.which(command) is None:
        raise SystemExit(f"SKIP JNI suite: {command} is not installed")


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def libsodium_shared_library() -> pathlib.Path:
    output = subprocess.run(["ldconfig", "-p"], check=True, capture_output=True, text=True).stdout
    for line in output.splitlines():
        if "libsodium.so" in line and "=>" in line:
            candidate = pathlib.Path(line.split("=>", 1)[1].strip())
            if candidate.exists():
                return candidate
    raise SystemExit("SKIP JNI suite: shared libsodium library not found")


def pairing_code(receiver: subprocess.Popen[str], timeout_seconds: float = 8.0) -> str:
    if receiver.stdout is None:
        raise RuntimeError("receiver stdout was not captured")
    deadline = time.monotonic() + timeout_seconds
    captured = ""
    while time.monotonic() < deadline:
        ready, _, _ = select.select([receiver.stdout], [], [], 0.1)
        if not ready:
            if receiver.poll() is not None:
                break
            continue
        line = receiver.stdout.readline()
        captured += line
        match = re.search(r"pairing code: ([0-9a-f]{20})", captured)
        if match:
            return match.group(1)
    raise RuntimeError(f"video receiver did not publish a pairing code; output={captured!r}")


def fixture(size: int, seed: int, nal: int) -> bytes:
    data = bytearray((index * 31 + seed) & 0xFF for index in range(size))
    data[:5] = bytes((0, 0, 0, 1, nal))
    return bytes(data)


def main() -> int:
    for command in ("g++", "javac", "java", "ldconfig"):
        require(command)
    if not BLINK.exists():
        raise SystemExit("build/blink is missing; run ./build.sh first")

    javac = pathlib.Path(shutil.which("javac")).resolve()
    jdk = javac.parents[1]
    jni_include = jdk / "include"
    platform = jni_include / ("win32" if os.name == "nt" else "darwin" if sys.platform == "darwin" else "linux")
    if not (jni_include / "jni.h").exists() or not platform.exists():
        raise SystemExit(f"SKIP JNI suite: JNI headers not found under {jdk}")
    sodium = libsodium_shared_library()

    with tempfile.TemporaryDirectory(prefix="blink-jni-suite-") as temp_dir:
        temp = pathlib.Path(temp_dir)
        lib_dir, classes = temp / "lib", temp / "classes"
        lib_dir.mkdir()
        classes.mkdir()
        native = lib_dir / "libblink_native.so"

        # Both JNI translation units are compiled into one shared object exactly once.
        subprocess.run([
            "g++", "-std=c++17", "-O0", "-Wall", "-Wextra", "-Werror=return-type",
            "-fPIC", "-shared", "-I", str(ROOT), "-I", str(jni_include), "-I", str(platform),
            str(ROOT / "android/app/src/main/cpp/blink_jni.cpp"),
            str(ROOT / "android/app/src/main/cpp/blink_receiver_jni.cpp"),
            str(sodium), "-pthread", "-o", str(native),
        ], check=True)

        java_sources = [
            ROOT / "tests/jni/org/blink/app/capture/NativeVideoTransport.java",
            ROOT / "tests/jni/org/blink/app/capture/NativeVideoReceiver.java",
            ROOT / "tests/jni/JniStreamHarness.java",
            ROOT / "tests/jni/JniReceiverHarness.java",
        ]
        subprocess.run(["javac", "-d", str(classes), *map(str, java_sources)], check=True)

        # Test 1: JNI sender -> real BLP receiver process -> exact H.264 bytes.
        port = free_port()
        received_path = temp / "received.h264"
        receiver = subprocess.Popen(
            [str(BLINK), "video-receive", str(port), str(received_path)],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1,
        )
        try:
            code = pairing_code(receiver)
            java_result = subprocess.run([
                "java", f"-Djava.library.path={lib_dir}", "-cp", str(classes),
                "JniStreamHarness", str(port), code,
            ], capture_output=True, text=True, timeout=15)
            if java_result.returncode != 0:
                raise RuntimeError(f"JNI sender harness failed:\n{java_result.stdout}\n{java_result.stderr}")
            receiver_output, _ = receiver.communicate(timeout=10)
            if receiver.returncode != 0:
                raise RuntimeError(f"CLI receiver failed:\n{receiver_output}")
            expected = fixture(52, 4, 0x67) + fixture(8500, 8, 0x65) + fixture(2100, 12, 0x41)
            actual = received_path.read_bytes()
            if actual != expected:
                raise AssertionError("JNI sender transfer differs byte-for-byte from expected H.264 data")
            print(java_result.stdout.strip())
            print("JNI sender -> Noise/BLP -> UDP -> CLI receiver: PASS")
            print(f"received bytes={len(actual)} sha256={hashlib.sha256(actual).hexdigest()}")
        finally:
            if receiver.poll() is None:
                receiver.kill()
                receiver.wait(timeout=3)

        # Test 2: native receiver callbacks -> Java and sender -> native receiver.
        receiver_result = subprocess.run([
            "java", f"-Djava.library.path={lib_dir}", "-cp", str(classes),
            "JniReceiverHarness", str(free_port()),
        ], capture_output=True, text=True, timeout=25)
        if receiver_result.returncode != 0:
            raise RuntimeError(
                f"bidirectional JNI harness failed:\n{receiver_result.stdout}\n{receiver_result.stderr}"
            )
        print(receiver_result.stdout.strip())
        print("Native responder -> JNI callbacks -> Java listener: PASS")
        print("Native sender -> Noise/BLP -> UDP -> native responder: PASS")

    print("JNI_SUITE_PASS (host Linux/JVM + loopback only; not Android runtime or Wi-Fi)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
