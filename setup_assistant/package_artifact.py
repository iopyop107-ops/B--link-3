from __future__ import annotations

import hashlib
import os
import platform
import sys
import tarfile
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
DIST = ROOT / "dist"
PACKAGES = DIST / "packages"


def executable_path() -> Path:
    if sys.platform == "darwin":
        return DIST / "B-Link Setup Assistant.app" / "Contents/MacOS/B-Link Setup Assistant"
    suffix = ".exe" if os.name == "nt" else ""
    return DIST / f"B-Link Setup Assistant{suffix}"


def package() -> Path:
    executable = executable_path()
    if not executable.is_file() or executable.stat().st_size < 100_000:
        raise SystemExit(f"Expected a non-empty packaged executable at {executable}")
    PACKAGES.mkdir(parents=True, exist_ok=True)
    system = {"win32": "windows", "darwin": "macos", "linux": "linux"}.get(sys.platform)
    if not system:
        raise SystemExit(f"Unsupported packaging host: {sys.platform}")
    architecture = platform.machine().lower().replace("amd64", "x86_64")
    name = f"B-Link-Setup-Assistant-{system}-{architecture}"

    if system == "macos":
        bundle = executable.parents[2]
        archive = PACKAGES / f"{name}.tar.gz"
        with tarfile.open(archive, "w:gz") as tar:
            tar.add(bundle, arcname=bundle.name, recursive=True)
        member_name = f"{bundle.name}/Contents/MacOS/B-Link Setup Assistant"
        with tarfile.open(archive, "r:gz") as tar:
            member = tar.getmember(member_name)
            if not member.isfile() or member.size < 100_000:
                raise SystemExit("The macOS archive does not contain a valid executable.")
    else:
        root = DIST / f"B-Link Setup Assistant{'.exe' if system == 'windows' else ''}"
        archive = PACKAGES / f"{name}.zip"
        with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as zipped:
            zipped.write(root, arcname=root.name)
        with zipfile.ZipFile(archive) as zipped:
            if zipped.testzip() is not None or root.name not in zipped.namelist():
                raise SystemExit("The portable archive failed its integrity check.")
            if zipped.getinfo(root.name).file_size < 100_000:
                raise SystemExit("The portable archive contains an unexpectedly small executable.")

    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    checksum = PACKAGES / "SHA256SUMS.txt"
    checksum.write_text(f"{digest}  {archive.name}\n", encoding="utf-8")
    if archive.stat().st_size <= 100_000:
        raise SystemExit(f"Packaged artifact unexpectedly small: {archive.stat().st_size} bytes")
    print(f"Verified package: {archive} ({archive.stat().st_size} bytes)")
    print(f"SHA256: {digest}")
    return archive


if __name__ == "__main__":
    package()
