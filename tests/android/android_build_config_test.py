#!/usr/bin/env python3
"""Static guardrails for the Android build configuration (not an APK build)."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
checks = []

def check(condition: bool, label: str) -> None:
    checks.append((condition, label))
    print(("ok   " if condition else "FAIL ") + label)

root_gradle = (ROOT / "android/build.gradle").read_text()
app_gradle = (ROOT / "android/app/build.gradle").read_text()
manifest = (ROOT / "android/app/src/main/AndroidManifest.xml").read_text()
workflow = (ROOT / ".github/workflows/android-apk.yml").read_text()
build_script = (ROOT / "build.sh").read_text()
cmake = (ROOT / "android/app/src/main/cpp/CMakeLists.txt").read_text()
aar_script = (ROOT / "android/scripts/build-libsodium-aar.sh").read_text()
capture = (ROOT / "android/app/src/main/java/org/blink/app/capture/CaptureService.kt").read_text()
main_activity = (ROOT / "android/app/src/main/java/org/blink/app/MainActivity.kt").read_text()

agp = re.search(r"com\.android\.application' version '([^']+)'", root_gradle)
kgp = re.search(r"org\.jetbrains\.kotlin\.android' version '([^']+)'", root_gradle)
gradle = re.search(r"gradle-version:\s*'([^']+)'", workflow)
ndk = re.search(r"ndkVersion\s*'([^']+)'", app_gradle)

check(bool(agp and agp.group(1) == "8.6.1"), "AGP is pinned to 8.6.1")
check(bool(kgp and kgp.group(1) == "2.1.20"), "Kotlin Gradle Plugin 2.1.20 supports the selected AGP/Gradle line")
check(bool(gradle and gradle.group(1) == "8.7"), "Gradle 8.7 matches the AGP 8.6 minimum")
check(bool(ndk and ndk.group(1) == "27.2.12479018" and ndk.group(1) in workflow), "Android NDK version is consistent between Gradle and CI")
check("compileSdk 35" in app_gradle and "targetSdk 35" in app_gradle and "minSdk 26" in app_gradle,
      "Android API levels are explicitly pinned")
check("abiFilters 'arm64-v8a', 'armeabi-v7a', 'x86_64'" in app_gradle,
      "APK targets the documented Android ABIs")
check('android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION' in manifest and
      'android:foregroundServiceType="mediaProjection"' in manifest,
      "Manifest declares MediaProjection foreground-service permission and type")
check('android:usesCleartextTraffic="false"' in manifest,
      "Application does not opt into cleartext network traffic")
check("FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION" in capture and
      "createScreenCaptureIntent()" in main_activity,
      "Capture flow uses explicit user consent and typed foreground service")
check("find_package(sodium REQUIRED CONFIG)" in cmake and
      "sodium::sodium" in cmake,
      "Native Android target links the Prefab libsodium module")
check("minisign -Vm" in aar_script and
      "libsodium-" in aar_script and
      "stable.tar.gz" in aar_script and
      ".minisig" in aar_script and
      "MINISIGN_PUBLIC_KEY" in aar_script,
      "Pinned libsodium source archive is verified before native compilation")
check(":app:assembleDebug" in workflow and "B-Link-debug-apk" in workflow,
      "GitHub Actions assembles and uploads the debug APK")
check("tests/jni/jni_suite.py" in build_script and
      "tests/jni/jni_video_roundtrip.py" not in build_script and
      "tests/jni/jni_bidirectional_receiver.py" not in build_script,
      "Native CI compiles the host JNI library once for both harnesses")

failed = sum(not ok for ok, _ in checks)
print(f"ANDROID_BUILD_CONFIG: {len(checks) - failed}/{len(checks)} passed")
sys.exit(1 if failed else 0)
