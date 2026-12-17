#!/usr/bin/env python3
"""Static regression checks for Android lifecycle, permissions and UI contracts."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ANDROID = ROOT / "android/app/src/main"
manifest = (ANDROID / "AndroidManifest.xml").read_text(encoding="utf-8")
main = (ANDROID / "java/org/blink/app/MainActivity.kt").read_text(encoding="utf-8")
receiver = (ANDROID / "java/org/blink/app/ReceiverActivity.kt").read_text(encoding="utf-8")
service = (ANDROID / "java/org/blink/app/capture/CaptureService.kt").read_text(encoding="utf-8")
uikit = (ANDROID / "java/org/blink/app/UiKit.kt").read_text(encoding="utf-8")

checks = {
    "RTL manifest": 'android:supportsRtl="true"' in manifest,
    "notification permission declared": "android.permission.POST_NOTIFICATIONS" in manifest,
    "wake lock permission declared": "android.permission.WAKE_LOCK" in manifest,
    "window insets helper applied to sender": "UiKit.applyInsets(this, root)" in main,
    "window insets helper applied to receiver": "UiKit.applyInsets(this, root)" in receiver,
    "edge-to-edge helper uses system bars": "WindowInsets.Type.systemBars()" in uikit,
    "MediaProjection Activity Result API": "ActivityResultContracts.StartActivityForResult()" in main,
    "QR Activity Result API": "registerForActivityResult(ScanContract())" in main,
    "no legacy Activity result callback": "override fun onActivityResult" not in main,
    "quality preference saved on selection": 'putString(KEY_QUALITY, profile.name).apply()' in main,
    "session state restored on Activity start": "CaptureService.isActive" in main and "CaptureService.lastStatus" in main,
    "duplicate start guarded": "starting.compareAndSet(false, true)" in service,
    "quick restart retained": "pendingStartIntent = Intent(intent)" in service,
    "display rotation listener": "onDisplayChanged(displayId: Int)" in service,
    "virtual display resized": "activeDisplay.resize(" in service and "activeDisplay.surface = replacement.second" in service,
    "projection stop callback registered": "activeProjection.registerCallback(callback, mainHandler)" in service,
    "empty invalid start does not overwrite the error status": "ownsCaptureResources" in service,
    "wake lock acquired": "PowerManager.PARTIAL_WAKE_LOCK" in service,
    "wake lock released": "releaseCaptureWakeLock()" in service,
    "Arabic foreground notification": "B-Link يشارك الشاشة" in service and "إيقاف البث" in service,
    "notification opens app": ".setContentIntent(openIntent)" in service,
    "dynamic receiver port range": "47001..47100" in receiver,
}

for name, ok in checks.items():
    print(f"{'PASS' if ok else 'FAIL'}: {name}")

# Guard against reintroducing accidental dp(dp(value)) via margin helper calls.
for source in (main, receiver):
    if "matchWrap(dp(" in source:
        checks["single dp conversion in matchWrap call sites"] = False
        break
else:
    checks["single dp conversion in matchWrap call sites"] = True

failed = [name for name, ok in checks.items() if not ok]
if failed:
    raise SystemExit("Android stability source checks failed: " + ", ".join(failed))
print(f"ANDROID STABILITY SOURCE CONTRACTS: PASS ({len(checks)} checks)")
