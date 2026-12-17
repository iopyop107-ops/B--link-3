from __future__ import annotations

import argparse
import json
import sys
import tkinter as tk

from setup_assistant import APP_VERSION
from setup_assistant.platforms import check_requirements, detect_system


def main() -> int:
    parser = argparse.ArgumentParser(prog="B-Link Setup Assistant")
    parser.add_argument("--version", action="store_true", help="print the assistant version and exit")
    parser.add_argument("--self-check", action="store_true",
                        help="print platform and prerequisite status without opening the GUI")
    args = parser.parse_args()
    if args.version:
        if sys.stdout is not None:
            print(APP_VERSION)
        return 0
    if args.self_check:
        info = detect_system()
        result = {
            "version": APP_VERSION,
            "system": {
                "family": info.family,
                "label": info.label,
                "release": info.release,
                "architecture": info.architecture,
                "supported": info.supported,
            },
            "requirements": [requirement.__dict__ for requirement in check_requirements(info)],
        }
        if sys.stdout is not None:
            print(json.dumps(result, indent=2, ensure_ascii=False))
        return 0

    try:
        from setup_assistant.ui import SetupAssistantApp
        root = tk.Tk()
        SetupAssistantApp(root)
        root.mainloop()
    except tk.TclError as exc:
        print(f"Could not start the graphical interface: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
