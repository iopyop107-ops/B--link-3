from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from setup_assistant.engine import (
    SetupEngine,
    _desktop_quote,
    _is_managed,
    _unique_path,
    command_output,
)
from setup_assistant.platforms import (
    CommandError,
    CommandResult,
    SystemInfo,
    detect_system,
    package_plan,
    parse_os_release,
    parse_version,
    version_at_least,
)


class PlatformTests(unittest.TestCase):
    def test_windows_10_and_11_are_distinguished_by_build(self) -> None:
        win10 = detect_system("Windows", "10", "10.0.19045", "AMD64")
        win11 = detect_system("Windows", "10", "10.0.22631", "AMD64")
        self.assertEqual(win10.family, "windows")
        self.assertIn("Windows 10", win10.label)
        self.assertIn("Windows 11", win11.label)
        self.assertTrue(win10.supported)
        self.assertTrue(win11.supported)

    def test_linux_detection_limits_package_manager_to_ubuntu_and_debian(self) -> None:
        ubuntu = detect_system("Linux", "6.8", "generic", "x86_64",
                              'ID=ubuntu\nPRETTY_NAME="Ubuntu 24.04 LTS"\n')
        debian = detect_system("Linux", "6.1", "generic", "x86_64", "ID=debian\n")
        arch = detect_system("Linux", "6.9", "generic", "x86_64", "ID=arch\n")
        self.assertEqual(ubuntu.package_manager, "apt-get")
        self.assertTrue(debian.supported)
        self.assertFalse(arch.supported)

    def test_os_release_parser_does_not_evaluate_values(self) -> None:
        parsed = parse_os_release('ID=ubuntu\nNAME="Ubuntu Linux"\nEVIL=$(touch /tmp/not-run)\n')
        self.assertEqual(parsed["NAME"], "Ubuntu Linux")
        self.assertEqual(parsed["EVIL"], "$(touch /tmp/not-run)")

    def test_version_parser_and_minimum_comparison(self) -> None:
        self.assertEqual(parse_version("cmake version 3.29.2"), (3, 29, 2))
        self.assertTrue(version_at_least((3, 20), (3, 20)))
        self.assertFalse(version_at_least((3, 19, 9), (3, 20)))
        self.assertFalse(version_at_least(None, (3, 20)))

    def test_unsupported_system_never_gets_a_package_plan(self) -> None:
        system = SystemInfo("unsupported", "FreeBSD", "14", "x86_64")
        with self.assertRaises(CommandError):
            package_plan(system, ["cmake"])

    def test_windows_plan_uses_exact_winget_ids_and_no_shell(self) -> None:
        system = SystemInfo("windows", "Windows 11", "10", "AMD64", package_manager="winget", supported=True)
        with mock.patch("setup_assistant.platforms.shutil.which", return_value="C:/Windows/System32/winget.exe"):
            commands = package_plan(system, ["python", "cmake", "compiler", "ffmpeg", "libsodium"])
        rendered = [arg for command in commands for arg in command]
        self.assertIn("Python.Python.3.12", rendered)
        self.assertIn("Kitware.CMake", rendered)
        self.assertIn("Microsoft.VisualStudio.2022.BuildTools", rendered)
        self.assertIn("Gyan.FFmpeg.Shared", rendered)
        self.assertNotIn("powershell", " ".join(rendered).lower())
        self.assertTrue(all(isinstance(command, tuple) for command in commands))

    def test_linux_plan_only_includes_missing_packages(self) -> None:
        system = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with mock.patch("setup_assistant.platforms.shutil.which", return_value="/usr/bin/apt-get"), \
             mock.patch("setup_assistant.platforms.os.geteuid", return_value=0, create=True):
            commands = package_plan(system, ["ffmpeg"])
        self.assertEqual(commands[0], ("apt-get", "update"))
        self.assertEqual(commands[1][-1], "ffmpeg")
        self.assertNotIn("cmake", commands[1])

    def test_linux_full_install_plan_contains_required_native_packages_once(self) -> None:
        system = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with mock.patch("setup_assistant.platforms.shutil.which", return_value="/usr/bin/apt-get"), \
             mock.patch("setup_assistant.platforms.os.geteuid", return_value=0, create=True):
            commands = package_plan(system, ["python", "cmake", "compiler", "libsodium", "ffmpeg"])
        packages = commands[1][4:]
        self.assertEqual(len(packages), len(set(packages)))
        for required in ("python3-tk", "python3-venv", "build-essential", "cmake", "libsodium-dev", "ffmpeg"):
            self.assertIn(required, packages)

    def test_linux_without_gui_privilege_helper_fails_before_running_commands(self) -> None:
        system = SystemInfo("linux", "Debian", "12", "x86_64", "debian", "apt-get", True)
        with mock.patch("setup_assistant.platforms.shutil.which",
                        side_effect=lambda name: "/usr/bin/apt-get" if name == "apt-get" else None), \
             mock.patch("setup_assistant.platforms.os.geteuid", return_value=1000, create=True):
            with self.assertRaisesRegex(CommandError, "administrator approval"):
                package_plan(system, ["cmake"])


class SafetyTests(unittest.TestCase):
    def test_command_runner_uses_argument_vector_and_surfaces_failure(self) -> None:
        import sys

        result = command_output((sys.executable, "-c", "print('safe')"))
        self.assertEqual(result.stdout.strip(), "safe")
        with self.assertRaisesRegex(CommandError, "exited with code 7"):
            command_output((sys.executable, "-c", "raise SystemExit(7)"))

    def test_command_timeout_is_reported(self) -> None:
        import sys

        with self.assertRaisesRegex(CommandError, "timed out"):
            command_output((sys.executable, "-c", "import time; time.sleep(2)"), timeout=0)

    def test_existing_unmanaged_install_path_is_not_claimed_or_overwritten(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            existing = base / "0.9.0-dev"
            existing.mkdir()
            (existing / "user-file.txt").write_text("keep", encoding="utf-8")
            with mock.patch("setup_assistant.engine.user_data_base", return_value=base):
                engine = SetupEngine(info=info, source=Path(temp))
            self.assertNotEqual(engine.install_dir, existing)
            self.assertEqual((existing / "user-file.txt").read_text(encoding="utf-8"), "keep")
            self.assertFalse(engine.install_dir.exists())

    def test_unapproved_setup_does_not_create_install_files(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        missing = [
            mock.Mock(key="cmake", status="missing", label="CMake", detail="not found"),
        ]
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            source = base / "source"
            source.mkdir()
            with mock.patch("setup_assistant.engine.user_data_base", return_value=base), \
                 mock.patch("setup_assistant.engine.check_requirements", return_value=missing), \
                 mock.patch("setup_assistant.engine.package_plan", return_value=[("apt-get", "install", "cmake")]):
                engine = SetupEngine(info=info, source=source)
                with self.assertRaisesRegex(CommandError, "not approved"):
                    engine.setup(False, lambda *_: None, lambda _: None)
            self.assertFalse(engine.install_dir.exists())

    def test_healthy_system_plan_skips_package_manager(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with tempfile.TemporaryDirectory() as temp:
            with mock.patch("setup_assistant.engine.user_data_base", return_value=Path(temp)):
                engine = SetupEngine(info=info, source=Path(temp))
            log_lines: list[str] = []
            with mock.patch("setup_assistant.engine.command_output") as run:
                engine._run_package_manager([], log_lines.append)
            run.assert_not_called()
            self.assertTrue(any("skipping" in line for line in log_lines))

    def test_failed_system_package_download_is_reported(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with tempfile.TemporaryDirectory() as temp:
            with mock.patch("setup_assistant.engine.user_data_base", return_value=Path(temp)):
                engine = SetupEngine(info=info, source=Path(temp))
            with mock.patch("setup_assistant.engine.command_output",
                            side_effect=CommandError("apt-get exited with code 100")):
                with self.assertRaisesRegex(CommandError, "code 100"):
                    engine._run_package_manager([("apt-get", "install", "cmake")], lambda _: None)

    def test_broken_managed_virtualenv_is_repaired_in_place(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with tempfile.TemporaryDirectory() as temp:
            with mock.patch("setup_assistant.engine.user_data_base", return_value=Path(temp)):
                engine = SetupEngine(info=info, source=Path(temp))
            engine.install_dir.mkdir(parents=True)
            (engine.install_dir / ".setup-assistant.json").write_text(
                '{"owner":"B-Link Setup Assistant","schema":1,"version":"0.9.0-dev"}',
                encoding="utf-8",
            )
            engine.venv_dir.mkdir()
            (engine.venv_dir / "pyvenv.cfg").write_text("home = /missing", encoding="utf-8")
            python = engine.venv_dir / "bin/python"
            python.parent.mkdir(parents=True)
            python.touch()
            with mock.patch("setup_assistant.platforms._read_command",
                            return_value=CommandResult(1, "broken")), \
                 mock.patch("setup_assistant.platforms.find_python", return_value=("/usr/bin/python3",)), \
                 mock.patch("setup_assistant.engine.command_output") as run:
                result = engine._create_venv(lambda _: None)
            self.assertEqual(result, python)
            self.assertEqual(run.call_args.args[0][2:4], ("venv", "--clear"))

    def test_completed_repair_reuses_only_shortcut_recorded_in_managed_install(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            with mock.patch("setup_assistant.engine.user_data_base", return_value=base / "data"):
                engine = SetupEngine(info=info, source=base)
            applications = base / "applications"
            applications.mkdir()
            shortcut = applications / "b-link-desktop.desktop"
            shortcut.write_text("[Desktop Entry]\n", encoding="utf-8")
            engine.install_dir.mkdir(parents=True)
            (engine.install_dir / "setup-report.json").write_text(
                json.dumps({"shortcut": str(shortcut)}), encoding="utf-8"
            )
            self.assertEqual(engine._previous_shortcut(applications, shortcut.name), shortcut)
            self.assertIsNone(engine._previous_shortcut(base, shortcut.name))

    def test_project_source_is_installed_once_and_reused_on_repair(self) -> None:
        info = SystemInfo("linux", "Ubuntu", "24.04", "x86_64", "ubuntu", "apt-get", True)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "bundled"
            for folder in ("core", "desktop", "tools", "tests"):
                (source / folder).mkdir(parents=True)
                (source / folder / "keep.txt").write_text(folder, encoding="utf-8")
            base = root / "data"
            with mock.patch("setup_assistant.engine.user_data_base", return_value=base):
                engine = SetupEngine(info=info, source=source)
            engine._ensure_managed_dir()
            engine._copy_source(lambda _: None)
            installed_source = engine.source_dir
            with mock.patch("setup_assistant.engine.user_data_base", return_value=base):
                repair = SetupEngine(info=info, source=source)
            repair._copy_source(lambda _: None)
            self.assertEqual(repair.source_dir, installed_source)
            self.assertEqual(len(list(base.glob("0.9.0-dev/source-staging-*"))), 0)

    def test_managed_marker_and_user_paths_with_spaces_and_arabic(self) -> None:
        with tempfile.TemporaryDirectory(prefix="B-Link مساحة ") as temp:
            path = Path(temp) / "بيانات المستخدم"
            path.mkdir()
            self.assertNotEqual(_unique_path(path), path)
            (path / ".setup-assistant.json").write_text(
                '{"owner":"B-Link Setup Assistant","schema":1}', encoding="utf-8"
            )
            self.assertTrue(_is_managed(path))
            self.assertEqual(_desktop_quote('/home/user/مساحة 100%/B-Link'),
                             '"/home/user/مساحة 100%%/B-Link"')


if __name__ == "__main__":
    unittest.main()
