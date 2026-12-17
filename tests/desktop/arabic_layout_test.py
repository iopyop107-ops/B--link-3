#!/usr/bin/env python3
"""Integration test for real Arabic shaping and bidirectional layout dependencies."""
import importlib
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "desktop"))

try:
    import arabic_reshaper
    from bidi.algorithm import get_display
except ImportError as error:
    raise SystemExit(
        "Arabic UI integration dependencies are missing. Install desktop/requirements.txt first."
    ) from error

app = importlib.import_module("app")
assert app.ARABIC_LAYOUT_AVAILABLE, "desktop.app fell back to non-Arabic rendering"

samples = [
    "العربية",
    "رمز QR: 1234",
    "اتصال مشفر عبر الشبكة المحلية",
]
for sample in samples:
    shaped = app._ARABIC_RESHAPER.reshape(sample)
    displayed = get_display(shaped, base_dir="R")
    rendered = app.ui_text(sample)
    assert shaped, f"Arabic shaping returned an empty value for {sample!r}"
    assert displayed, f"Bidi reordering returned an empty value for {sample!r}"
    assert rendered == displayed, f"app.ui_text did not use the actual libraries for {sample!r}"
    assert isinstance(rendered, str)

# Latin-only labels should not be modified by the UI shaping adapter.
assert app.ui_text("B-Link Nova") == "B-Link Nova"
print("DESKTOP REAL ARABIC SHAPING + BIDI INTEGRATION: PASS")
