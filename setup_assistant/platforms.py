from __future__ import annotations

import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Sequence


MIN_PYTHON = (3, 10)
MIN_CMAKE = (3, 20)
VCPKG_TAG = "2026.10.16"
VCPKG_COMMIT = "9eec002df1cd109f8f104cd966a763daf9751489"


@dataclass(frozen=True)
class SystemInfo:
    family: str
    label: str
    release: str
    architecture: str
    distro_id: str = ""
    package_manager: str = ""
    supported: bool = False


@dataclass(frozen=True)
class Requirement:
    key: str
    label: str
    status: str
    detail: str


@dataclass(frozen=True)
class CommandResult:
    code: int
    output: str


class CommandError(RuntimeError):
    pass


def parse_os_release(contents: str) -> dict[str, str]:
    result: dict[str, str] = {}
    for line in contents.splitlines():
        if not line or line.lstrip().startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        result[key.strip()] = value
    return result


def detect_system(
    system_name: str | None = None,
    release: str | None = None,
    version: str | None = None,
    machine: str | None = None,
    os_release_contents: str | None = None,
) -> SystemInfo:
    name = (system_name or platform.system()).lower()
    release = release or platform.release()
    version = version or platform.version()
    machine = machine or platform.machine()
    architecture = machine or "unknown"

    if name == "windows":
        build_match = re.search(r"\d+\.\d+\.(\d+)", version)
        build = int(build_match.group(1)) if build_match else 0
        family = "Windows 11" if build >= 22000 else "Windows 10"
        supported_os = release in {"10", "11"} or version.startswith("10.")
        supported_arch = architecture.lower() in {"amd64", "x86_64"}
        supported = supported_os and supported_arch
        build_label = f" build {build}" if build else ""
        return SystemInfo("windows", f"{family}{build_label} ({architecture})", release, architecture,
                          package_manager="winget", supported=supported)

    if name == "darwin":
        return SystemInfo("macos", f"macOS {release} ({architecture})", release, architecture,
                          package_manager="brew", supported=True)

    if name == "linux":
        if os_release_contents is None:
            try:
                os_release_contents = Path("/etc/os-release").read_text(encoding="utf-8")
            except OSError:
                os_release_contents = ""
        fields = parse_os_release(os_release_contents)
        distro_id = fields.get("ID", "").lower()
        supported = distro_id in {"ubuntu", "debian"}
        distro = fields.get("PRETTY_NAME", distro_id.title() or "Linux")
        return SystemInfo("linux", f"{distro} ({architecture})", release, architecture, distro_id,
                          "apt-get" if supported else "", supported)

    return SystemInfo("unsupported", f"{platform.system() or 'Unknown'} ({architecture})",
                      release, architecture)


def parse_version(text: str) -> tuple[int, ...] | None:
    match = re.search(r"(?<!\d)(\d+(?:\.\d+){1,3})", text)
    if not match:
        return None
    try:
        return tuple(int(part) for part in match.group(1).split("."))
    except ValueError:
        return None


def version_at_least(actual: tuple[int, ...] | None, minimum: tuple[int, ...]) -> bool:
    if actual is None:
        return False
    width = max(len(actual), len(minimum))
    return actual + (0,) * (width - len(actual)) >= minimum + (0,) * (width - len(minimum))


def _read_command(
    args: Sequence[str],
    timeout: int = 12,
    env: dict[str, str] | None = None,
) -> CommandResult:
    try:
        result = subprocess.run(
            list(args), shell=False, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace",
            timeout=timeout, env=env, check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return CommandResult(127, str(exc))
    return CommandResult(result.returncode, result.stdout)


def find_python() -> tuple[str, ...] | None:
    candidates: list[tuple[str, ...]] = []
    if not getattr(sys, "frozen", False):
        candidates.append((sys.executable,))
    if os.name == "nt":
        if shutil.which("py"):
            candidates.append((shutil.which("py") or "py", "-3"))
        for location in (
            Path(os.environ.get("LOCALAPPDATA", "")) / "Programs/Python/Python312/python.exe",
            Path(os.environ.get("ProgramFiles", "")) / "Python312/python.exe",
        ):
            if location.is_file():
                candidates.append((str(location),))
    for name in ("python3", "python"):
        executable = shutil.which(name)
        if executable:
            candidates.append((executable,))

    probe = "import sys, tkinter; print('%d.%d.%d' % sys.version_info[:3]); print(tkinter.TkVersion)"
    visited: set[tuple[str, ...]] = set()
    for candidate in candidates:
        if candidate in visited:
            continue
        visited.add(candidate)
        result = _read_command((*candidate, "-c", probe))
        lines = result.output.strip().splitlines()
        version = parse_version(lines[0]) if result.code == 0 and lines else None
        if result.code == 0 and version_at_least(version, MIN_PYTHON) and len(lines) > 1:
            return candidate
    return None


def cmake_version() -> tuple[int, ...] | None:
    executable = shutil.which("cmake")
    if not executable:
        return None
    result = _read_command((executable, "--version"))
    return parse_version(result.output) if result.code == 0 else None


def _vswhere_path() -> str | None:
    executable = shutil.which("vswhere.exe")
    if executable:
        return executable
    program_files = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")
    candidate = Path(program_files) / "Microsoft Visual Studio/Installer/vswhere.exe"
    return str(candidate) if candidate.is_file() else None


def _compiler_probe(cmake: str | None, info: SystemInfo) -> tuple[bool, str]:
    if not cmake and info.family == "windows":
        vswhere = _vswhere_path()
        if vswhere:
            result = _read_command((vswhere, "-latest", "-products", "*", "-requires",
                                    "Microsoft.VisualStudio.Component.VC.Tools.x86.x64",
                                    "-property", "installationPath"))
            if result.code == 0 and result.output.strip():
                return False, "MSVC is installed; CMake is needed to verify the compiler"
        return False, "CMake and Visual Studio C++ Build Tools were not found"

    try:
        with tempfile.TemporaryDirectory(prefix="blink-cxx17-") as temp:
            root = Path(temp)
            source = root / "main.cpp"
            source.write_text(
                "#include <string_view>\nint main(){constexpr std::string_view s=\"ok\";return s.size()!=2;}\n",
                encoding="utf-8",
            )
            if not cmake and info.family in {"linux", "macos"}:
                compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
                if not compiler:
                    return False, "No C++ compiler was found"
                executable = root / ("probe.exe" if info.family == "windows" else "probe")
                compiled = _read_command((compiler, "-std=c++17", str(source), "-o", str(executable)),
                                         timeout=45)
                if compiled.code:
                    return False, "The available compiler did not compile a C++17 feature test"
                ran = _read_command((str(executable),), timeout=10)
                if ran.code:
                    return False, "The compiled C++17 feature test did not run"
                return True, "The system compiler built and ran a C++17 feature test"
            if not cmake:
                return False, "CMake is needed to test the compiler"
            (root / "CMakeLists.txt").write_text(
                "cmake_minimum_required(VERSION 3.20)\n"
                "project(BLinkCompilerProbe LANGUAGES CXX)\n"
                "set(CMAKE_CXX_STANDARD 17)\n"
                "set(CMAKE_CXX_STANDARD_REQUIRED ON)\n"
                "add_executable(probe main.cpp)\n",
                encoding="utf-8",
            )
            configured = _read_command((cmake, "-S", str(root), "-B", str(root / "build")), timeout=45)
            if configured.code:
                return False, configured.output.strip().splitlines()[-1] if configured.output else "C++ compiler not found"
            built = _read_command((cmake, "--build", str(root / "build"), "--config", "Release"), timeout=90)
            if built.code:
                return False, built.output.strip().splitlines()[-1] if built.output else "C++17 test did not compile"
        return True, "CMake compiled and ran a C++17 feature probe"
    except OSError as exc:
        return False, str(exc)


def _vcpkg_root() -> Path | None:
    configured = os.environ.get("VCPKG_ROOT")
    if configured and (Path(configured) / ("vcpkg.exe" if os.name == "nt" else "vcpkg")).is_file():
        return Path(configured)
    if os.name == "nt":
        local = Path(os.environ.get("LOCALAPPDATA", "")) / "vcpkg"
        if (local / "vcpkg.exe").is_file():
            return local
    executable = shutil.which("vcpkg")
    if executable:
        return Path(executable).resolve().parent
    return None


def _libsodium_development_probe(cmake: str, info: SystemInfo) -> tuple[bool, str]:
    root = _vcpkg_root() if info.family == "windows" else None
    if info.family == "windows" and not root:
        return False, "A configured vcpkg libsodium development package was not found"
    env = os.environ.copy()
    configure = [cmake]
    with tempfile.TemporaryDirectory(prefix="blink-sodium-probe-") as temp:
        project = Path(temp)
        (project / "main.cpp").write_text(
            "#include <sodium.h>\nint main(){return sodium_init()<0;}\n", encoding="utf-8"
        )
        (project / "CMakeLists.txt").write_text(
            "cmake_minimum_required(VERSION 3.20)\n"
            "project(BLinkSodiumProbe LANGUAGES CXX)\n"
            "find_path(SODIUM_INCLUDE_DIR sodium.h REQUIRED)\n"
            "find_library(SODIUM_LIBRARY NAMES sodium libsodium libsodium.so.23 REQUIRED)\n"
            "add_executable(sodium_probe main.cpp)\n"
            "target_include_directories(sodium_probe PRIVATE ${SODIUM_INCLUDE_DIR})\n"
            "target_link_libraries(sodium_probe PRIVATE ${SODIUM_LIBRARY})\n",
            encoding="utf-8",
        )
        configure.extend(("-S", str(project), "-B", str(project / "build")))
        if root:
            env["VCPKG_ROOT"] = str(root)
            configure.extend((
                f"-DCMAKE_TOOLCHAIN_FILE={root / 'scripts/buildsystems/vcpkg.cmake'}",
                "-DVCPKG_TARGET_TRIPLET=x64-windows",
            ))
        result = _read_command(tuple(configure), timeout=60, env=env)
        if result.code:
            detail = result.output.strip().splitlines()[-1] if result.output else "headers or linker library missing"
            return False, f"libsodium development probe failed: {detail}"
        result = _read_command((cmake, "--build", str(project / "build"), "--config", "Release"),
                               timeout=90, env=env)
        if result.code:
            detail = result.output.strip().splitlines()[-1] if result.output else "link failed"
            return False, f"libsodium could not be linked: {detail}"
        executable = project / "build" / ("Release/sodium_probe.exe" if info.family == "windows"
                                           else "sodium_probe")
        result = _read_command((str(executable),), timeout=10, env=env)
        if result.code:
            return False, "libsodium probe executable did not run successfully"
    return True, "libsodium headers, linker library, and sodium_init() all work"


def _ffmpeg_status() -> tuple[bool, str]:
    ffmpeg = shutil.which("ffmpeg")
    ffplay = shutil.which("ffplay")
    if not ffmpeg or not ffplay:
        missing = [name for name, value in (("ffmpeg", ffmpeg), ("ffplay", ffplay)) if not value]
        return False, "Missing " + " and ".join(missing)
    version = _read_command((ffmpeg, "-version"))
    if version.code:
        return False, "ffmpeg exists but could not run"
    encoders = _read_command((ffmpeg, "-hide_banner", "-encoders"), timeout=20)
    decoders = _read_command((ffmpeg, "-hide_banner", "-decoders"), timeout=20)
    if encoders.code or "libx264" not in encoders.output:
        return False, "FFmpeg runs but the libx264 H.264 encoder is unavailable"
    if decoders.code or not re.search(r"\bh264\b", decoders.output):
        return False, "FFmpeg runs but the H.264 decoder is unavailable"
    player = _read_command((ffplay, "-version"))
    if player.code:
        return False, "ffplay exists but could not run"
    first_line = version.output.splitlines()[0] if version.output else "FFmpeg available"
    return True, first_line


def _python_packages(python: str | None) -> tuple[bool, str]:
    if not python:
        return False, "Private Python environment has not been created"
    probe = (
        "from importlib.metadata import PackageNotFoundError,version; import sys; "
        "specs={'zeroconf':((0,132),(1,)),'qrcode':((7,4),(9,)),"
        "'Pillow':((10,),(13,)),'arabic-reshaper':((3,),(4,)),"
        "'python-bidi':((0,6),None)}; "
        "parse=lambda s:tuple(int(p) for p in s.split('.')[:3] if p.isdigit()); "
        "bad=[]; "
        "exec(\"for name,bounds in specs.items():\\n try:\\n  raw=version(name); v=parse(raw); lo,hi=bounds\\n  if v<lo or (hi and v>=hi): bad.append(name+' '+raw)\\n except PackageNotFoundError: bad.append(name+' missing')\"); "
        "print(', '.join(bad)); sys.exit(bool(bad))"
    )
    result = _read_command((python, "-c", probe))
    if result.code == 0:
        return True, "All desktop Python libraries meet the supported version ranges"
    missing = result.output.strip().splitlines()
    return False, "Missing or incompatible: " + (missing[-1] if missing else "Python libraries")


def check_requirements(info: SystemInfo | None = None, venv_python: str | None = None) -> list[Requirement]:
    info = info or detect_system()
    if not info.supported:
        return [Requirement("system", "Supported operating system", "error",
                            "Only Windows 10/11, Ubuntu/Debian Linux, and macOS are supported.")]

    python = find_python()
    py_ok = python is not None
    py_detail = "Python 3.10+ and Tkinter work" if py_ok else "Python 3.10+ with Tkinter was not found"

    cmake = shutil.which("cmake")
    cmake_ver = cmake_version() if cmake else None
    cmake_ok = bool(cmake and version_at_least(cmake_ver, MIN_CMAKE))
    cmake_detail = f"CMake {'.'.join(map(str, cmake_ver))}" if cmake_ok and cmake_ver else "CMake 3.20+ was not found"

    compiler_ok, compiler_detail = _compiler_probe(cmake if cmake_ok else None, info)
    compiler_status = "ok" if compiler_ok else "missing"
    if (not cmake_ok and info.family == "windows" and
            compiler_detail == "MSVC is installed; CMake is needed to verify the compiler"):
        compiler_status = "pending"
    if cmake_ok and cmake:
        sodium_ok, sodium_detail = _libsodium_development_probe(cmake, info)
    else:
        sodium_ok, sodium_detail = False, "CMake is unavailable; libsodium headers and linking cannot be verified"
    ffmpeg_ok, ffmpeg_detail = _ffmpeg_status()
    packages_ok, packages_detail = _python_packages(venv_python)
    return [
        Requirement("python", "Python 3.10+ and Tkinter", "ok" if py_ok else "missing", py_detail),
        Requirement("cmake", "CMake 3.20+", "ok" if cmake_ok else "missing", cmake_detail),
        Requirement("compiler", "C++17 compiler", compiler_status, compiler_detail),
        Requirement("libsodium", "libsodium development library", "ok" if sodium_ok else "missing", sodium_detail),
        Requirement("ffmpeg", "FFmpeg H.264 + FFplay", "ok" if ffmpeg_ok else "missing", ffmpeg_detail),
        Requirement("python_packages", "B-Link Python libraries", "ok" if packages_ok else "pending",
                    packages_detail),
    ]


def package_plan(info: SystemInfo, missing: Iterable[str]) -> list[tuple[str, ...]]:
    missing_set = set(missing)
    system_missing = missing_set - {"python_packages"}
    if not system_missing:
        return []
    if not info.supported:
        raise CommandError("This operating system is not supported.")

    if info.family == "linux":
        package_names: list[str] = []
        if "python" in system_missing:
            package_names.extend(("python3", "python3-tk", "python3-venv", "python3-pip"))
        if "cmake" in system_missing:
            package_names.append("cmake")
        if "compiler" in system_missing:
            package_names.append("build-essential")
        if "libsodium" in system_missing:
            package_names.append("libsodium-dev")
        if "ffmpeg" in system_missing:
            package_names.append("ffmpeg")
        packages = list(dict.fromkeys(package_names))
        if not shutil.which("apt-get"):
            raise CommandError("Ubuntu/Debian was detected, but apt-get is unavailable.")
        prefix: tuple[str, ...] = ()
        if os.geteuid() != 0:
            if shutil.which("pkexec"):
                prefix = (shutil.which("pkexec") or "pkexec",)
            else:
                raise CommandError("System packages need administrator approval. Install PolicyKit (pkexec), then retry.")
        return [
            (*prefix, "apt-get", "update"),
            (*prefix, "apt-get", "install", "-y", "--no-install-recommends", *packages),
        ]

    if info.family == "macos":
        if not shutil.which("brew"):
            raise CommandError(
                "Homebrew was not found. Install it from https://brew.sh using its official installer, then retry."
            )
        packages = []
        if "python" in system_missing:
            packages.append("python-tk")
        if "cmake" in system_missing:
            packages.append("cmake")
        if "libsodium" in system_missing:
            packages.append("libsodium")
        if "ffmpeg" in system_missing:
            packages.append("ffmpeg")
        commands = []
        if "compiler" in system_missing:
            commands.append(("xcode-select", "--install"))
        if packages:
            commands.append(("brew", "install", *dict.fromkeys(packages)))
        return commands

    if info.family == "windows":
        if not shutil.which("winget"):
            raise CommandError("Windows Package Manager (winget) is required to install missing components.")
        commands = []
        if "python" in system_missing:
            commands.append(("winget", "install", "--exact", "--id", "Python.Python.3.12",
                             "--scope", "user", "--source", "winget", "--accept-source-agreements",
                             "--accept-package-agreements"))
        if "cmake" in system_missing:
            commands.append(("winget", "install", "--exact", "--id", "Kitware.CMake",
                             "--scope", "user", "--source", "winget", "--accept-source-agreements",
                             "--accept-package-agreements"))
        if "compiler" in system_missing:
            commands.append(("winget", "install", "--exact", "--id", "Microsoft.VisualStudio.2022.BuildTools",
                             "--source", "winget", "--accept-source-agreements", "--accept-package-agreements",
                             "--override", "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools "
                             "--includeRecommended"))
        if "ffmpeg" in system_missing:
            commands.append(("winget", "install", "--exact", "--id", "Gyan.FFmpeg.Shared",
                             "--scope", "user", "--source", "winget", "--accept-source-agreements",
                             "--accept-package-agreements"))
        if "libsodium" in system_missing and not shutil.which("git"):
            commands.append(("winget", "install", "--exact", "--id", "Git.Git", "--scope", "user",
                             "--source", "winget", "--accept-source-agreements", "--accept-package-agreements"))
        return commands
    raise CommandError(f"No safe package manager is configured for {info.label}.")
