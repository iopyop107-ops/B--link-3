# B-Link Nova 0.9.1 stability patch audit

## Source changes

| Area | Change | Verification included |
|---|---|---|
| RTL | `android:supportsRtl=true` | Android source-contract check |
| Edge-to-edge | Added `UiKit.applyInsets` for sender and receiver; system-bar insets are applied once | Android source-contract check; device visual check still required |
| Notifications | Added POST_NOTIFICATIONS and one-time Android 13+ request; Arabic foreground notification opens the Activity and has a stop action | Android source-contract check; Android runtime permission behaviour still requires device check |
| Session state | Capture service exposes `isActive` and `lastStatus`; MainActivity restores both in `onStart` and restores stop button | Android source-contract check |
| Quality preference | Saves selection in spinner listener | Android source-contract check |
| Double dp conversion | Replaced `matchWrap(dp(n))` with `matchWrap(n)` in sender and receiver | Static scan confirms no remaining matches |
| Text legibility | Minimum text size raised to 12sp in shared Android text helpers and muted colour contrast improved | Source review; visual confirmation on device still required |
| Rapid restart | Start intents received during teardown are queued and replayed after finalization | Source-contract check; race/load behaviour still requires runtime testing |
| Rotation | Display listener reconfigures AVC encoder and resizes/rebinds existing VirtualDisplay after a display change | Source-contract check; orientation test on physical phone required |
| WakeLock | Partial WakeLock acquired for active screen capture and released on finalization/destruction | Source-contract check; long-session battery/thermal test required |
| Receiver port | Android receiver scans UDP ports 47000–47100 and publishes actual selected port | Source-contract check; bind-conflict test on device/network required |
| Invalid projection result | Invalid grant exits before foreground setup; startForeground exceptions are caught; onDestroy avoids replacing the validation error with a synthetic stop status | Source review; Android 14+ runtime validation required |
| Modern Android APIs | MediaProjection and QR moved to Activity Result API. `getRealMetrics` remains only as a compatibility fallback below API 30; old `registerReceiver` signature remains only below API 33. No `onBackPressed` override exists in these Activities. | Static source check; API-level device matrix pending |
| Desktop Arabic | Replaced mock-based test with real `arabic-reshaper` and `python-bidi` integration test; CI installs requirements | Test is included in Linux/macOS/Windows CI; could not run in offline local environment |

## Local checks performed

- `python3 -m py_compile` on desktop and new test scripts: PASS.
- Android build configuration source audit: 98/98 PASS.
- Android stability source contracts: 23/23 PASS.
- Pairing QR codec stub test: PASS.
- Adaptive bitrate / recovery tests: PASS.
- Video quality / multi-touch, audio profile, freshness and PCM enhancer tests: PASS.
- Accessibility / touch / keyboard host-stub test: PASS.
- Desktop media command tests: PASS.
- Desktop remote-input protocol: 6 tests PASS.
- Desktop async control pipe: 3 tests PASS.
- Desktop remote-input controller: PASS.
- Desktop viewer session: 3 tests PASS.
- Desktop brand/UI regression: PASS.

## Tests not completed locally

- Android Gradle compilation / debug APK assembly: Android SDK, NDK setup and Gradle are not installed in this workspace.
- Linux native CMake build: libsodium development headers are absent (`libsodium.so` runtime alone is insufficient).
- Real Arabic shaping integration: PyPI dependencies were not installed because this workspace cannot resolve external package hosts. CI installs the declared requirements before running the test.
- Tk graphical session: no usable desktop display was available to visually launch the Tk window here.
- Physical Android device tests: no access to two physical devices in this workspace; no Wi-Fi pairing, rotation, notification, WakeLock, or long-duration session test is claimed.
- Windows/macOS CI: not yet run for this branch/source snapshot.

## Release gate

Do not call this a verified APK release until `.github/workflows/android-apk.yml` completes successfully and the APK is exercised on at least two physical Android devices. Run the Desktop CI matrix and verify the GUI on the target PC before declaring the desktop build complete.
