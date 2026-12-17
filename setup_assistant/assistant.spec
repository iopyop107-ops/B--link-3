from pathlib import Path
import sys

from PyInstaller.building.build_main import Analysis
from PyInstaller.building.api import EXE, PYZ
if sys.platform == "darwin":
    from PyInstaller.building.osx import BUNDLE


assistant_dir = Path(SPECPATH).resolve()
repo_root = assistant_dir.parent
data_dirs = ("core", "desktop", "tools", "tests/desktop", "tests/e2e")
datas = []
for relative in data_dirs:
    source = repo_root / relative
    for path in source.rglob("*"):
        if not path.is_file() or "__pycache__" in path.parts or path.suffix in {".pyc", ".pyo"}:
            continue
        datas.append((str(path), str(Path("source") / path.relative_to(repo_root).parent)))

icon = repo_root / "desktop/assets/b-link-nova.ico" if sys.platform == "win32" else None
analysis = Analysis(
    [str(assistant_dir / "main.py")],
    pathex=[str(repo_root)],
    binaries=[],
    datas=datas,
    hiddenimports=["arabic_reshaper", "bidi.algorithm"],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[],
    noarchive=False,
)
pyz = PYZ(analysis.pure)
exe = EXE(
    pyz,
    analysis.scripts,
    analysis.binaries,
    analysis.datas,
    [],
    name="B-Link Setup Assistant",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=str(icon) if icon else None,
)
if sys.platform == "darwin":
    app = BUNDLE(
        exe,
        name="B-Link Setup Assistant.app",
        icon=None,
        bundle_identifier="org.blink.setupassistant",
        info_plist={"NSHighResolutionCapable": "True"},
    )
