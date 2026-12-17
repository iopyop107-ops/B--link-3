# B-Link Setup Assistant

B-Link Setup Assistant is a separate, bilingual desktop wizard. It checks the computer before preparing B-Link Desktop, keeps Python packages in a private virtual environment, builds the existing C++17 core, runs smoke tests, and adds a user-level Desktop launcher. It does not change the B-Link Android app, its protocol, firewall rules, or system-wide user files.

## Get and start it

1. Open **Actions → B-Link Setup Assistant** in the project repository and download the artifact for your operating system.
2. Extract the downloaded ZIP on Windows/Linux or TAR.GZ on macOS. These are portable packages, not signed installers.
3. Run **B-Link Setup Assistant** (the `.exe` on Windows, the app executable on Linux, or the `.app` bundle on macOS).
4. Choose Arabic or English, review the detected computer and requirement list, then select **Set up B-Link automatically**.
5. Review the package list and approve the changes. The operating system's own administrator dialog may appear when system packages need installing. Setup stops on an unsupported platform or if a prerequisite cannot be verified.
6. When the checks and build finish, select **Launch B-Link**. The wizard also adds a launcher in the current user's profile; it does not overwrite an existing shortcut.

The assistant saves a detailed log under its user-data directory (`%LOCALAPPDATA%/B-Link/<version>/logs` on Windows, `~/Library/Application Support/B-Link/<version>/logs` on macOS, or `${XDG_DATA_HOME:-~/.local/share}/b-link/<version>/logs` on Linux). Use **Retry / Repair** to re-check dependencies, repair the managed virtual environment, and run an incremental rebuild.

## Supported platforms and installation sources

- Windows 10/11 x64: exact Winget package IDs for Python, CMake, Visual Studio C++ Build Tools, and FFmpeg; libsodium is installed through Microsoft's vcpkg source pinned to release `2026.10.16` and commit `9eec002df1cd109f8f104cd966a763daf9751489`.
- Ubuntu/Debian Linux: `apt-get` packages for Python/Tkinter, CMake, build tools, libsodium, and FFmpeg. `pkexec` provides the native authorization prompt when the assistant is not already elevated; it never asks the user to type a password into B-Link.
- macOS: Homebrew installs missing CMake, libsodium, FFmpeg and Python Tk components; Xcode Command Line Tools use Apple's native installer. If Homebrew itself is missing, install it using the official instructions at <https://brew.sh>, then retry. The assistant does not execute Homebrew's remote bootstrap script.

Python, CMake, C++17 and FFmpeg are checked by running version/capability probes; libsodium is compiled and linked in a temporary CMake project. Python library versions are checked against `desktop/requirements.txt`. Downloads use the OS package manager or the official PyPI index; Winget, vcpkg and pip verify package hashes where their source metadata provides them. The vcpkg repository commit is also checked before its bootstrap script runs.

Windows packages currently target x64. Unsupported Linux distributions and other untested architectures are reported as unsupported rather than being given an unrelated package-manager command. A missing package manager is not silently replaced with a remote shell installer.

## Pair the phone

Connect the computer and phone to the same trusted Wi-Fi. In B-Link Desktop choose **Receive phone screen**. On Android start sending the screen, scan Desktop's temporary QR code, and approve Android's screen-sharing prompt. Enable B-Link's Accessibility service only if remote touch/system controls are wanted. Microphone and audio permissions are optional. The required local transport is UDP 47000; the assistant only checks whether it is available and does not create firewall rules or expose it to the Internet. If a firewall blocks the connection, allow B-Link on a private/trusted network using the operating system's own controls.

## Build, tests and release status

`.github/workflows/setup-assistant.yml` runs platform-specific unit/safety tests, builds the single-file Windows/Linux executable or macOS app bundle, checks the output archive, writes a SHA-256 checksum, and uploads a 14-day Actions artifact for each hosted runner. It does not publish a GitHub Release. macOS packages are not notarized or code-signed; Windows packages are not Authenticode-signed.

The tests cover platform detection, package plans, version checks, unapproved-change boundaries, argument-safe command execution, failures/timeouts, existing user files, and paths containing spaces/Arabic. The CI matrix validates compilation/packaging on GitHub's Windows, Ubuntu and macOS runners. It does **not** simulate a pristine physical computer, elevated package-manager prompts, every possible network interruption, a real Android phone, or all hardware/architectures. Do not treat a green packaging job as proof of those unrun scenarios. The Actions run is the source of truth for which runners actually passed.

No official product release is created by this workflow. Distribute only the artifact from a successful run and compare its checksum with `SHA256SUMS.txt`.
