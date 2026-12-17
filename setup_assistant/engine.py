from __future__ import annotations

import json
import os
import queue
import shlex
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from datetime import datetime
from pathlib import Path
from typing import Callable, Sequence

from . import APP_VERSION
from .platforms import (
    CommandError,
    Requirement,
    SystemInfo,
    VCPKG_COMMIT,
    VCPKG_TAG,
    check_requirements,
    detect_system,
    package_plan,
)

Progress = Callable[[int, int, str], None]
Log = Callable[[str], None]


def command_output(
    args: Sequence[str],
    *,
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
    timeout: int = 1800,
    log: Log | None = None,
) -> subprocess.CompletedProcess[str]:
    if not args or any(not isinstance(arg, str) or "\x00" in arg for arg in args):
        raise CommandError("A command contained an invalid argument.")
    try:
        process = subprocess.Popen(
            list(args),
            cwd=str(cwd) if cwd else None,
            env=env,
            shell=False,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
        )
    except OSError as exc:
        raise CommandError(f"Could not start {Path(args[0]).name}: {exc}") from exc

    lines: queue.Queue[str | None] = queue.Queue()

    def read_output() -> None:
        if process.stdout is not None:
            for output_line in process.stdout:
                lines.put(output_line.rstrip())
        lines.put(None)

    reader = threading.Thread(target=read_output, daemon=True)
    reader.start()
    captured: list[str] = []
    started = time.monotonic()
    eof = False
    while not eof or process.poll() is None:
        if time.monotonic() - started > timeout:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            reader.join(timeout=1)
            if process.stdout is not None:
                process.stdout.close()
            raise CommandError(f"{Path(args[0]).name} timed out after {timeout} seconds.")
        try:
            line = lines.get(timeout=0.15)
        except queue.Empty:
            continue
        if line is None:
            eof = True
            continue
        captured.append(line)
        if log and line.strip():
            log(line)
    reader.join(timeout=1)
    if process.stdout is not None:
        process.stdout.close()
    result = subprocess.CompletedProcess(list(args), process.returncode or 0, "\n".join(captured), None)
    if result.returncode:
        detail = "\n".join(captured[-12:]).strip()
        raise CommandError(
            f"{Path(args[0]).name} exited with code {result.returncode}."
            + (f"\n{detail}" if detail else "")
        )
    return result


def user_data_base(info: SystemInfo | None = None) -> Path:
    info = info or detect_system()
    if info.family == "windows":
        return Path(os.environ.get("LOCALAPPDATA", Path.home() / "AppData/Local")) / "B-Link"
    if info.family == "macos":
        return Path.home() / "Library/Application Support/B-Link"
    return Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local/share")) / "b-link"


def source_root() -> Path:
    if getattr(sys, "frozen", False):
        return Path(getattr(sys, "_MEIPASS")) / "source"
    return Path(__file__).resolve().parents[1]


def _is_managed(path: Path) -> bool:
    if path.is_symlink():
        return False
    try:
        marker = json.loads((path / ".setup-assistant.json").read_text(encoding="utf-8"))
    except (OSError, ValueError, TypeError):
        return False
    return marker.get("owner") == "B-Link Setup Assistant" and marker.get("schema") == 1


def _unique_path(path: Path) -> Path:
    if not path.exists():
        return path
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    candidate = path.with_name(f"{path.name}-{stamp}")
    suffix = 1
    while candidate.exists():
        candidate = path.with_name(f"{path.name}-{stamp}-{suffix}")
        suffix += 1
    return candidate


def _refresh_windows_path() -> None:
    if os.name != "nt":
        return
    try:
        import winreg

        paths = []
        for hive, key_path in (
            (winreg.HKEY_CURRENT_USER, "Environment"),
            (winreg.HKEY_LOCAL_MACHINE, r"SYSTEM\CurrentControlSet\Control\Session Manager\Environment"),
        ):
            try:
                with winreg.OpenKey(hive, key_path) as key:
                    value, kind = winreg.QueryValueEx(key, "Path")
                    if kind == winreg.REG_EXPAND_SZ:
                        value = os.path.expandvars(value)
                    paths.append(value)
            except OSError:
                continue
        if paths:
            parts = [part for part in
                     (os.environ.get("PATH", "") + os.pathsep + os.pathsep.join(paths)).split(os.pathsep)
                     if part]
            os.environ["PATH"] = os.pathsep.join(dict.fromkeys(parts))
    except ImportError:
        return


class SetupEngine:
    def __init__(
        self,
        info: SystemInfo | None = None,
        source: Path | None = None,
    ) -> None:
        self.info = info or detect_system()
        self.source = (source or source_root()).resolve()
        base = user_data_base(self.info)
        requested = base / APP_VERSION
        candidates = sorted(base.glob(f"{APP_VERSION}-*"), key=lambda path: path.name,
                            reverse=True) if base.is_dir() else []
        reusable = next(
            (path for path in candidates if path.is_dir() and _is_managed(path) and
             self._managed_version(path) == APP_VERSION),
            None,
        )
        if requested.exists() and _is_managed(requested) and self._managed_version(requested) == APP_VERSION:
            pass
        elif reusable is not None:
            requested = reusable
        elif requested.exists():
            requested = _unique_path(requested)
        self.install_dir = requested
        self.source_dir = self.install_dir / "source"
        if not (self.source_dir.is_dir() and all((self.source_dir / folder).is_dir()
                                                  for folder in ("core", "desktop", "tools", "tests"))):
            previous_sources = sorted(
                (*self.install_dir.glob("source-repair-*"), *self.install_dir.glob("source-staging-*")),
                key=lambda path: path.name,
                reverse=True,
            )
            for candidate in previous_sources:
                if candidate.is_dir() and not candidate.is_symlink() and all(
                    (candidate / folder).is_dir() for folder in ("core", "desktop", "tools", "tests")
                ):
                    self.source_dir = candidate
                    break
        self.venv_dir = self.install_dir / "venv"
        self.build_dir = self.install_dir / "build"
        self.binary = self._binary_path()

    @staticmethod
    def _managed_version(path: Path) -> str | None:
        try:
            marker = json.loads((path / ".setup-assistant.json").read_text(encoding="utf-8"))
        except (OSError, ValueError, TypeError):
            return None
        return marker.get("version")

    def _binary_path(self) -> Path:
        if self.info.family == "windows":
            return self.build_dir / "Release" / "blink.exe"
        return self.build_dir / "blink"

    def _previous_shortcut(self, parent: Path, filename: str, *, bundle: bool = False) -> Path | None:
        try:
            report = json.loads((self.install_dir / "setup-report.json").read_text(encoding="utf-8"))
            shortcut = Path(report["shortcut"])
            expected_parent = parent.resolve()
            if shortcut.is_symlink() or shortcut.parent.resolve() != expected_parent:
                return None
            suffix = Path(filename).suffix
            stem = filename[:-len(suffix)] if suffix else filename
            if shortcut.name != filename and not shortcut.name.startswith(stem + "-"):
                return None
            if bundle and shortcut.is_dir():
                return shortcut
            if not bundle and shortcut.is_file():
                return shortcut
        except (OSError, ValueError, TypeError, KeyError):
            return None
        return None

    @property
    def python_executable(self) -> Path | None:
        candidates = (
            self.venv_dir / "Scripts/python.exe",
            self.venv_dir / "bin/python",
        )
        return next((candidate for candidate in candidates if candidate.is_file()), None)

    @property
    def has_managed_install(self) -> bool:
        return _is_managed(self.install_dir)

    def check(self) -> list[Requirement]:
        python = str(self.python_executable) if self.python_executable else None
        return check_requirements(self.info, python)

    def preview(self) -> tuple[list[Requirement], list[tuple[str, ...]]]:
        requirements = self.check()
        missing = [item.key for item in requirements if item.status == "missing"]
        plan = package_plan(self.info, missing)
        if self.info.family == "windows" and "libsodium" in missing:
            plan.append(("install", "Microsoft vcpkg (official pinned source)", "libsodium"))
        return requirements, plan

    def _report(self, progress: Progress, number: int, label: str, total: int = 8) -> None:
        progress(number, total, label)

    def _ensure_managed_dir(self) -> None:
        if self.install_dir.exists() and not _is_managed(self.install_dir):
            self.install_dir = _unique_path(self.install_dir)
            self.source_dir = self.install_dir / "source"
            self.venv_dir = self.install_dir / "venv"
            self.build_dir = self.install_dir / "build"
            self.binary = self._binary_path()
        self.install_dir.mkdir(parents=True, exist_ok=True)
        if not _is_managed(self.install_dir):
            marker = {"owner": "B-Link Setup Assistant", "schema": 1, "version": APP_VERSION}
            (self.install_dir / ".setup-assistant.json").write_text(
                json.dumps(marker, indent=2), encoding="utf-8"
            )

    def _copy_source(self, log: Log) -> None:
        required = ("core", "desktop", "tools", "tests")
        if self.source_dir.is_dir() and all((self.source_dir / folder).is_dir() for folder in required):
            log(f"Using previously prepared project source: {self.source_dir}")
            return
        for folder in required:
            if not (self.source / folder).is_dir():
                raise CommandError(f"The bundled project source is missing {folder}/.")
        target = self.install_dir / "source"
        if target.exists():
            target = _unique_path(self.install_dir / "source-repair")
        staging = _unique_path(self.install_dir / "source-staging")
        ignored = shutil.ignore_patterns(".git", "__pycache__", "*.pyc", "build", ".venv", "venv")
        staging.mkdir(parents=True, exist_ok=False)
        for folder in required:
            shutil.copytree(self.source / folder, staging / folder, ignore=ignored)
        staging.rename(target)
        self.source_dir = target
        log(f"Copied B-Link source into its private install folder: {self.source_dir}")

    def _run_package_manager(self, commands: list[tuple[str, ...]], log: Log) -> None:
        if not commands:
            log("System requirements are already present; skipping package installation.")
            return
        for command in commands:
            if command and command[0] == "install":
                continue
            if command and command[0] == "xcode-select":
                log("Opening Apple's Command Line Tools installer. Complete its system dialog to continue.")
            else:
                log("Running the approved system package-manager step: " + " ".join(command[:4]))
            command_output(command, timeout=3600, log=log)
        _refresh_windows_path()

    def _ensure_vcpkg(self, log: Log) -> Path:
        configured = os.environ.get("VCPKG_ROOT")
        if configured and (Path(configured) / "vcpkg.exe").is_file():
            root = Path(configured)
        else:
            existing = self.install_dir / "tools" / f"vcpkg-{VCPKG_TAG}"
            root = existing
            if not (root / "vcpkg.exe").is_file():
                if root.exists():
                    root = _unique_path(root)
                root.parent.mkdir(parents=True, exist_ok=True)
                git = shutil.which("git")
                if not git:
                    raise CommandError("Git is required to prepare the official vcpkg source.")
                command_output(
                    (git, "clone", "--filter=blob:none", "--single-branch", "--branch", VCPKG_TAG,
                     "https://github.com/microsoft/vcpkg.git", str(root)),
                    timeout=900, log=log,
                )
                resolved = command_output((git, "-C", str(root), "rev-parse", "HEAD")).stdout.strip()
                if resolved != VCPKG_COMMIT:
                    raise CommandError(
                        f"vcpkg source did not match the verified release commit ({resolved})."
                    )
                bootstrap = root / "bootstrap-vcpkg.bat"
                command_output(
                    ("cmd.exe", "/d", "/c", str(bootstrap), "-disableMetrics"),
                    cwd=root, timeout=900, log=log,
                )
        vcpkg = root / "vcpkg.exe"
        if not vcpkg.is_file():
            raise CommandError(f"vcpkg executable was not created at {vcpkg}.")
        env = os.environ.copy()
        env["VCPKG_ROOT"] = str(root)
        os.environ["VCPKG_ROOT"] = str(root)
        project = self.source_dir if self.source_dir.is_dir() else self.source
        sodium_library = root / "installed/x64-windows/lib/libsodium.lib"
        if not sodium_library.is_file():
            command_output(
                (str(vcpkg), "install", "--triplet", "x64-windows",
                 f"--x-manifest-root={project / 'desktop'}"),
                cwd=project, env=env, timeout=1800, log=log,
            )
        log("libsodium is installed in the verified vcpkg environment.")
        return root

    def _create_venv(self, log: Log) -> Path:
        existing = self.python_executable
        if existing:
            from .platforms import _read_command
            pip_probe = _read_command((str(existing), "-m", "pip", "--version"))
            tkinter_probe = _read_command((str(existing), "-c", "import tkinter"))
            if pip_probe.code == 0 and tkinter_probe.code == 0:
                log("Reusing the B-Link private Python environment.")
                return existing
            log("The private Python environment is incomplete; repairing its managed virtualenv.")
        base_python = None
        from .platforms import find_python
        base_python = find_python()
        if not base_python:
            raise CommandError("Python 3.10+ with Tkinter is required to create the private environment.")
        target = self.venv_dir
        if target.exists():
            if not _is_managed(self.install_dir):
                raise CommandError("Refusing to repair a Python environment outside the managed install folder.")
            command_output((*base_python, "-m", "venv", "--clear", str(target)), timeout=180, log=log)
        else:
            command_output((*base_python, "-m", "venv", str(target)), timeout=180, log=log)
        python = target / ("Scripts/python.exe" if self.info.family == "windows" else "bin/python")
        if not python.is_file():
            raise CommandError("Python reported success but the private environment executable is missing.")
        self.venv_dir = target
        return python

    def _install_python_requirements(self, python: Path, log: Log) -> None:
        # A healthy managed environment is left untouched; this keeps retries cheap and avoids duplicates.
        from .platforms import _python_packages
        installed, detail = _python_packages(str(python))
        if installed:
            log("All B-Link Python libraries are already installed; skipping pip.")
            return
        requirements = self.source_dir / "desktop" / "requirements.txt"
        command_output((str(python), "-m", "pip", "install", "--disable-pip-version-check",
                        "--index-url", "https://pypi.org/simple", "-r", str(requirements)),
                       cwd=self.source_dir, timeout=900, log=log)
        installed, detail = _python_packages(str(python))
        if not installed:
            raise CommandError(f"Python libraries are still unavailable after installation: {detail}")

    def _configure_and_build(self, log: Log) -> None:
        env = os.environ.copy()
        configure = ["cmake", "-S", str(self.source_dir / "desktop"), "-B", str(self.build_dir),
                     "-DCMAKE_BUILD_TYPE=Release"]
        if self.info.family == "windows":
            vcpkg_root = self._ensure_vcpkg(log)
            env["VCPKG_ROOT"] = str(vcpkg_root)
            configure.extend((
                f"-DCMAKE_TOOLCHAIN_FILE={vcpkg_root / 'scripts/buildsystems/vcpkg.cmake'}",
                "-DVCPKG_TARGET_TRIPLET=x64-windows",
            ))
        command_output(tuple(configure), cwd=self.source_dir, env=env, timeout=240, log=log)
        command_output(("cmake", "--build", str(self.build_dir), "--config", "Release", "--parallel", "2"),
                       cwd=self.source_dir, env=env, timeout=1800, log=log)
        if not self.binary.is_file() or self.binary.stat().st_size == 0:
            raise CommandError(f"C++ build finished without producing {self.binary}.")
        log(f"B-Link native executable is ready: {self.binary}")

    def _run_smoke_tests(self, python: Path, log: Log) -> None:
        env = os.environ.copy()
        env["BLINK_BIN"] = str(self.binary)
        env["PYTHONPATH"] = str(self.source_dir / "desktop") + os.pathsep + env.get("PYTHONPATH", "")
        tests = (
            "tests/desktop/desktop_media_command_test.py",
            "tests/desktop/remote_input_protocol_test.py",
            "tests/desktop/remote_input_pipe_test.py",
            "tests/desktop/remote_input_controller_test.py",
            "tests/desktop/viewer_session_test.py",
            "tests/e2e/live_video_pipe_test.py",
        )
        for relative in tests:
            log(f"Running {relative}")
            command_output((str(python), str(self.source_dir / relative)),
                           cwd=self.source_dir, env=env, timeout=180, log=log)

    def _write_launcher(self, python: Path) -> Path:
        extension = ".pyw" if self.info.family == "windows" else ".py"
        launcher = self.install_dir / f"launch_blink{extension}"
        contents = (
            "import os\nimport subprocess\n"
            f"PYTHON = {str(python)!r}\n"
            f"APP = {str(self.source_dir / 'desktop' / 'app.py')!r}\n"
            f"BIN = {str(self.binary)!r}\n"
            f"WORKDIR = {str(self.source_dir / 'desktop')!r}\n"
            "os.environ['BLINK_BIN'] = BIN\n"
            "os.execv(PYTHON, [PYTHON, APP])\n"
        )
        launcher.write_text(contents, encoding="utf-8")
        return launcher

    def _create_shortcut(self, python: Path, log: Log) -> str:
        launcher = self._write_launcher(python)
        home = Path.home()
        if self.info.family == "windows":
            programs = Path(os.environ.get("APPDATA", home / "AppData/Roaming")) / \
                "Microsoft/Windows/Start Menu/Programs"
            programs.mkdir(parents=True, exist_ok=True)
            existing = self._previous_shortcut(programs, "B-Link Desktop.lnk")
            if existing:
                log(f"Reusing the existing B-Link Start Menu shortcut: {existing}")
                return str(existing)
            shortcut = _unique_path(programs / "B-Link Desktop.lnk")
            script = self.install_dir / "create_shortcut.vbs"
            script.write_text(
                'Set shell = CreateObject("WScript.Shell")\n'
                'Set shortcut = shell.CreateShortcut(WScript.Arguments(0))\n'
                'shortcut.TargetPath = WScript.Arguments(1)\n'
                'shortcut.Arguments = """" & WScript.Arguments(2) & """"\n'
                'shortcut.WorkingDirectory = WScript.Arguments(3)\n'
                'shortcut.Save\n',
                encoding="utf-8",
            )
            cscript = shutil.which("cscript.exe") or str(Path(os.environ.get("SystemRoot", "C:/Windows")) /
                                                          "System32/cscript.exe")
            pythonw = python.with_name("pythonw.exe")
            if not pythonw.is_file():
                raise CommandError("The private Python environment is missing pythonw.exe.")
            command_output((cscript, "//nologo", str(script), str(shortcut), str(pythonw),
                             str(launcher), str(self.source_dir / "desktop")),
                           timeout=30, log=log)
            return str(shortcut)

        if self.info.family == "macos":
            apps = home / "Applications"
            apps.mkdir(parents=True, exist_ok=True)
            bundle_name = f"B-Link Desktop {APP_VERSION}.app"
            existing = self._previous_shortcut(apps, bundle_name, bundle=True)
            if existing:
                log(f"Reusing the existing B-Link application shortcut: {existing}")
                return str(existing)
            bundle = _unique_path(apps / bundle_name)
            executable_dir = bundle / "Contents/MacOS"
            executable_dir.mkdir(parents=True)
            executable = executable_dir / "B-Link Desktop"
            executable.write_text(
                "#!/bin/sh\n"
                f"exec {shlex.quote(str(python))} {shlex.quote(str(launcher))}\n",
                encoding="utf-8",
            )
            executable.chmod(0o755)
            info_plist = bundle / "Contents/Info.plist"
            info_plist.write_text(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                "<plist version=\"1.0\"><dict>"
                "<key>CFBundleExecutable</key><string>B-Link Desktop</string>"
                "<key>CFBundleIdentifier</key><string>org.blink.desktop</string>"
                "<key>CFBundleName</key><string>B-Link Desktop</string>"
                "<key>CFBundlePackageType</key><string>APPL</string>"
                "<key>CFBundleVersion</key><string>0.9.1</string>"
                "</dict></plist>\n",
                encoding="utf-8",
            )
            return str(bundle)

        applications = home / ".local/share/applications"
        applications.mkdir(parents=True, exist_ok=True)
        existing = self._previous_shortcut(applications, "b-link-desktop.desktop")
        if existing:
            log(f"Reusing the existing B-Link application shortcut: {existing}")
            return str(existing)
        shortcut = _unique_path(applications / "b-link-desktop.desktop")
        executable = _desktop_quote(str(python))
        launcher_arg = _desktop_quote(str(launcher))
        shortcut.write_text(
            "[Desktop Entry]\nType=Application\nName=B-Link Desktop\n"
            f"Exec={executable} {launcher_arg}\n"
            "Terminal=false\nCategories=Network;Utility;\nStartupNotify=true\n",
            encoding="utf-8",
        )
        shortcut.chmod(0o755)
        return str(shortcut)

    def setup(self, approved: bool, progress: Progress, log: Log) -> dict[str, str]:
        if not self.info.supported:
            raise CommandError("This operating system is not supported.")
        self._report(progress, 1, "Checking system requirements")
        requirements = self.check()
        missing = [item.key for item in requirements if item.status == "missing"]
        plan = package_plan(self.info, missing)
        if self.info.family == "windows" and "libsodium" in missing:
            plan.append(("install", "Microsoft vcpkg (official pinned source)", "libsodium"))
        if plan and not approved:
            raise CommandError("System changes were not approved; no packages were installed.")
        self._ensure_managed_dir()
        self._report(progress, 2, "Installing missing system requirements")
        self._run_package_manager(plan, log)
        if self.info.family == "windows" and "libsodium" in missing:
            self._ensure_vcpkg(log)
        requirements = self.check()
        still_missing = [item for item in requirements
                         if item.status == "missing" and
                         not (self.info.family == "windows" and item.key == "libsodium")]
        if still_missing:
            details = "; ".join(f"{item.label}: {item.detail}" for item in still_missing)
            raise CommandError("Some system requirements remain unavailable: " + details)
        if self.info.family == "windows" and any(item.key == "libsodium" and item.status == "missing"
                                                  for item in requirements):
            raise CommandError("libsodium is still unavailable after the vcpkg installation.")

        self._report(progress, 3, "Preparing project files")
        self._copy_source(log)
        self._report(progress, 4, "Creating the private Python environment")
        python = self._create_venv(log)
        self._report(progress, 5, "Installing B-Link Python libraries")
        self._install_python_requirements(python, log)
        self._report(progress, 6, "Building the B-Link C++ program")
        self._configure_and_build(log)
        self._report(progress, 7, "Running B-Link smoke tests")
        self._run_smoke_tests(python, log)
        self._report(progress, 8, "Checking local network and adding a shortcut")
        network = network_diagnostics()
        shortcut = self._create_shortcut(python, log)
        report = {
            "install_dir": str(self.install_dir),
            "binary": str(self.binary),
            "python": str(python),
            "shortcut": shortcut,
            "network": network,
        }
        (self.install_dir / "setup-report.json").write_text(
            json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8"
        )
        log("Setup completed. The firewall was not changed and no network port was opened.")
        return report

    def launch(self) -> subprocess.Popen[bytes]:
        if not self.binary.is_file() or not self.python_executable:
            raise CommandError("B-Link is not ready yet. Run Setup or Repair first.")
        launcher = self._write_launcher(self.python_executable)
        env = os.environ.copy()
        env["BLINK_BIN"] = str(self.binary)
        return subprocess.Popen(
            (str(self.python_executable), str(launcher)),
            cwd=str(self.source_dir / "desktop"),
            env=env,
            shell=False,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=self.info.family != "windows",
        )


def _desktop_quote(value: str) -> str:
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"').replace("%", "%%") + '"'


def network_diagnostics(port: int = 47000) -> str:
    addresses: list[str] = []
    try:
        for result in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET, socket.SOCK_DGRAM):
            address = result[4][0]
            if not address.startswith("127.") and address not in addresses:
                addresses.append(address)
    except OSError:
        pass
    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.bind(("0.0.0.0", port))
        finally:
            probe.close()
        port_status = f"UDP {port} is available"
    except OSError:
        port_status = f"UDP {port} is already in use"
    address_status = ", ".join(addresses) if addresses else "No LAN address detected"
    return f"{address_status}; {port_status}. Firewall settings were not changed."
