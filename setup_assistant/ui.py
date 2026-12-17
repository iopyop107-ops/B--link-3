from __future__ import annotations

import locale
import queue
import threading
import tkinter as tk
from tkinter import messagebox, scrolledtext, ttk
from typing import Any

from .engine import SetupEngine
from .platforms import CommandError, Requirement, package_plan

try:
    import arabic_reshaper
    from bidi.algorithm import get_display

    _RESHAPER = arabic_reshaper.ArabicReshaper({"support_ligatures": True})

    def _shape(text: str, language: str) -> str:
        if language != "ar":
            return text
        return get_display(_RESHAPER.reshape(text), base_dir="R")
except ImportError:
    def _shape(text: str, language: str) -> str:
        return text


TEXT: dict[str, dict[str, str]] = {
    "en": {
        "title": "B-Link Setup Assistant",
        "welcome": "Set up B-Link Desktop",
        "welcome_detail": "We will check your computer first, then prepare only what is missing.",
        "language": "Language",
        "system": "This computer",
        "requirements": "Requirements",
        "component": "Component",
        "status": "Status",
        "details": "Details",
        "ready": "Ready",
        "missing": "Missing",
        "pending": "Will be prepared",
        "error": "Unsupported",
        "checking": "Checking…",
        "setup": "Set up B-Link automatically",
        "repair": "Retry / Repair",
        "launch": "Launch B-Link",
        "logs": "Show detailed log",
        "hide_logs": "Hide detailed log",
        "setup_confirm": "The assistant will make these changes:",
        "app_changes": "It will copy B-Link into a private folder, create or repair a private Python environment, build and test B-Link, and add a user shortcut. Existing personal files will not be overwritten.",
        "no_system_changes": "No system packages are missing. B-Link files, a private Python environment, and a user shortcut will be created or repaired.",
        "consent_footer": "System package managers may ask for administrator approval. B-Link will not change firewall settings, open ports, or replace your personal files.",
        "cancelled": "No changes were made.",
        "working": "Working…",
        "failed": "Setup needs attention",
        "complete": "B-Link is ready",
        "complete_detail": "Choose Launch B-Link to open the desktop app.",
        "unsupported": "This computer is not supported. Use x64 Windows 10/11, Ubuntu/Debian Linux, or macOS.",
        "pairing": "Connect your phone",
        "pairing_detail": "Connect both devices to the same trusted Wi-Fi. In Desktop, open Receive phone screen; in B-Link on Android, start sending the screen, scan the QR shown by Desktop, and approve Android's screen-sharing prompt. Enable Accessibility only if you want remote touch controls; microphone/audio permissions are optional.",
        "network": "Network check",
        "retry": "Retry",
        "close": "Close",
        "plan": "Planned packages / actions:",
        "probe_failed": "Could not check the system",
        "log_path": "Detailed log",
        "save_notice": "The detailed log is saved in the B-Link Setup Assistant data folder.",
    },
    "ar": {
        "title": "مساعد إعداد B-Link",
        "welcome": "إعداد B-Link على الكمبيوتر",
        "welcome_detail": "سنتحقق من الكمبيوتر أولاً، ثم نجهّز المتطلبات الناقصة فقط.",
        "language": "اللغة",
        "system": "هذا الكمبيوتر",
        "requirements": "المتطلبات",
        "component": "المكوّن",
        "status": "الحالة",
        "details": "التفاصيل",
        "ready": "جاهز",
        "missing": "ناقص",
        "pending": "سيتم تجهيزه",
        "error": "غير مدعوم",
        "checking": "جارٍ الفحص…",
        "setup": "إعداد B-Link تلقائياً",
        "repair": "إعادة المحاولة / إصلاح",
        "launch": "تشغيل B-Link",
        "logs": "عرض السجل التفصيلي",
        "hide_logs": "إخفاء السجل التفصيلي",
        "setup_confirm": "سينفّذ المساعد التغييرات التالية:",
        "app_changes": "سينسخ B-Link إلى مجلد خاص، وينشئ أو يصلح بيئة Python خاصة، ثم يبني التطبيق ويختبره ويضيف اختصاراً للمستخدم. لن يستبدل ملفاتك الشخصية.",
        "no_system_changes": "لا توجد حزم نظام ناقصة. ستُنشأ أو تُصلح ملفات B-Link وبيئة Python خاصة واختصار للمستخدم.",
        "consent_footer": "قد يطلب مدير الحزم صلاحية المسؤول. لن يغيّر B-Link إعدادات الجدار الناري، ولن يفتح منافذ، ولن يستبدل ملفاتك الشخصية.",
        "cancelled": "لم يتم إجراء أي تغييرات.",
        "working": "جارٍ التنفيذ…",
        "failed": "الإعداد يحتاج إلى انتباه",
        "complete": "أصبح B-Link جاهزاً",
        "complete_detail": "اضغط «تشغيل B-Link» لفتح تطبيق الكمبيوتر.",
        "unsupported": "هذا الكمبيوتر غير مدعوم. استخدم Windows 10/11 بمعمارية x64 أو Ubuntu/Debian Linux أو macOS.",
        "pairing": "ربط الهاتف",
        "pairing_detail": "صِل الجهازين بشبكة Wi-Fi موثوقة واحدة. في نسخة الكمبيوتر افتح «استقبال شاشة الهاتف»، ثم ابدأ إرسال الشاشة من تطبيق B-Link على Android وامسح رمز QR الظاهر ووافق على مشاركة الشاشة. فعّل خدمة إمكانية الوصول فقط إذا أردت التحكم باللمس عن بُعد؛ أذونات الميكروفون والصوت اختيارية.",
        "network": "فحص الشبكة",
        "retry": "إعادة المحاولة",
        "close": "إغلاق",
        "plan": "الحزم والإجراءات المخططة:",
        "probe_failed": "تعذّر فحص النظام",
        "log_path": "السجل التفصيلي",
        "save_notice": "يُحفظ السجل التفصيلي في مجلد بيانات مساعد إعداد B-Link.",
    },
}

STATUS_KEYS = {"ok": "ready", "missing": "missing", "pending": "pending", "error": "error"}


class SetupAssistantApp:
    def __init__(self, root: tk.Tk, engine: SetupEngine | None = None) -> None:
        self.root = root
        self.engine = engine or SetupEngine()
        self.language = self._initial_language()
        self.events: queue.Queue[tuple[str, Any]] = queue.Queue()
        self.requirements: list[Requirement] = []
        self.package_plan: list[tuple[str, ...]] = []
        self.report: dict[str, str] | None = None
        self.busy = False
        self.logs_visible = False
        self.log_file = self.engine.install_dir / "logs" / "setup.log"
        self._texts: dict[str, tk.Widget] = {}
        self._build()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        if self.engine.has_managed_install and self.log_file.is_file():
            try:
                self.log_text.insert("end", self.log_file.read_text(encoding="utf-8", errors="replace")[-120_000:])
                self.log_text.see("end")
            except OSError as exc:
                self.log_text.insert("end", f"Could not read the previous setup log: {exc}\n")
        self.root.after(120, self._drain_events)
        self._start_preflight()

    @staticmethod
    def _initial_language() -> str:
        try:
            current = locale.getlocale()[0] or ""
        except (ValueError, TypeError):
            current = ""
        return "ar" if current.lower().startswith("ar") else "en"

    def t(self, key: str) -> str:
        return _shape(TEXT[self.language].get(key, key), self.language)

    def _build(self) -> None:
        self.root.title(self.t("title"))
        self.root.geometry("1020x740")
        self.root.minsize(820, 620)
        self.root.configure(bg="#0b1220")
        style = ttk.Style(self.root)
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass
        style.configure("TFrame", background="#0b1220")
        style.configure("Card.TFrame", background="#111d31")
        style.configure("TLabel", background="#0b1220", foreground="#ecf2ff", font=("TkDefaultFont", 10))
        style.configure("Card.TLabel", background="#111d31", foreground="#ecf2ff", font=("TkDefaultFont", 10))
        style.configure("Title.TLabel", background="#0b1220", foreground="#f4f7ff",
                        font=("TkDefaultFont", 21, "bold"))
        style.configure("Subtitle.TLabel", background="#0b1220", foreground="#a7b5ca")
        style.configure("Accent.TButton", font=("TkDefaultFont", 10, "bold"))
        style.configure("Treeview", rowheight=32, background="#111d31", foreground="#ecf2ff",
                        fieldbackground="#111d31")
        style.configure("Treeview.Heading", background="#1a2a43", foreground="#ffffff")

        container = ttk.Frame(self.root, padding=(22, 18))
        container.pack(fill="both", expand=True)
        header = ttk.Frame(container)
        header.pack(fill="x")
        brand = ttk.Frame(header)
        brand.pack(side="left", fill="x", expand=True)
        self._label(brand, "welcome", "Title.TLabel").pack(anchor="w")
        self._label(brand, "welcome_detail", "Subtitle.TLabel").pack(anchor="w", pady=(5, 0))
        language_frame = ttk.Frame(header)
        language_frame.pack(side="right", anchor="ne")
        self._label(language_frame, "language", "TLabel").pack(anchor="e")
        self.language_var = tk.StringVar(value=self.language)
        self.language_combo = ttk.Combobox(language_frame, width=15, state="readonly",
                                           textvariable=self.language_var, values=("English", "العربية"))
        self.language_combo.set("العربية" if self.language == "ar" else "English")
        self.language_combo.pack(anchor="e", pady=(4, 0))
        self.language_combo.bind("<<ComboboxSelected>>", self._change_language)

        self.system_card = ttk.Frame(container, style="Card.TFrame", padding=(16, 12))
        self.system_card.pack(fill="x", pady=(18, 12))
        self._label(self.system_card, "system", "Card.TLabel").pack(anchor="w")
        self.system_value = ttk.Label(self.system_card, text=self.engine.info.label, style="Card.TLabel")
        self.system_value.pack(anchor="w", pady=(4, 0))
        self.status_value = ttk.Label(self.system_card, text=self.t("checking"), style="Card.TLabel")
        self.status_value.pack(anchor="w", pady=(4, 0))

        self._label(container, "requirements", "Title.TLabel").configure(font=("TkDefaultFont", 14, "bold"))
        self._texts["requirements"].pack(anchor="w", pady=(4, 8))
        self.tree = ttk.Treeview(container, columns=("status", "detail"), show="tree headings", height=7)
        self.tree.heading("#0", text=self.t("component"), anchor="w")
        self.tree.heading("status", text=self.t("status"), anchor="center")
        self.tree.heading("detail", text=self.t("details"), anchor="w")
        self.tree.column("#0", width=230, minwidth=170, anchor="w")
        self.tree.column("status", width=150, minwidth=120, anchor="center")
        self.tree.column("detail", width=550, minwidth=250, anchor="w")
        self.tree.tag_configure("ok", foreground="#47d7a4")
        self.tree.tag_configure("missing", foreground="#ffbd69")
        self.tree.tag_configure("pending", foreground="#91a6c4")
        self.tree.tag_configure("error", foreground="#ff8390")
        self.tree.pack(fill="both", expand=True)

        self.progress_label = ttk.Label(container, text=self.t("checking"), style="Subtitle.TLabel")
        self.progress_label.pack(anchor="w", pady=(14, 4))
        self.progress = ttk.Progressbar(container, maximum=8, mode="determinate")
        self.progress.pack(fill="x")

        self.completion_card = ttk.Frame(container, style="Card.TFrame", padding=(14, 10))
        self.completion_title = ttk.Label(self.completion_card, text="", style="Card.TLabel",
                                          font=("TkDefaultFont", 12, "bold"))
        self.completion_title.pack(anchor="w")
        self.completion_detail = ttk.Label(self.completion_card, text="", style="Card.TLabel",
                                           wraplength=950, justify="left")
        self.completion_detail.pack(anchor="w", pady=(4, 0))
        self.network_label = ttk.Label(self.completion_card, text="", style="Card.TLabel", wraplength=950)
        self.network_label.pack(anchor="w", pady=(4, 0))
        self.pairing_title = ttk.Label(self.completion_card, text="", style="Card.TLabel",
                                       font=("TkDefaultFont", 10, "bold"))
        self.pairing_title.pack(anchor="w", pady=(8, 0))
        self.pairing_detail = ttk.Label(self.completion_card, text="", style="Card.TLabel", wraplength=950,
                                        justify="left")
        self.pairing_detail.pack(anchor="w", pady=(3, 0))

        self.log_panel = ttk.Frame(container, style="Card.TFrame", padding=8)
        self.log_text = scrolledtext.ScrolledText(self.log_panel, height=8, wrap="word",
                                                  bg="#08111f", fg="#d5e0f1", insertbackground="white",
                                                  relief="flat", font=("TkFixedFont", 9))
        self.log_text.pack(fill="both", expand=True)

        controls = ttk.Frame(container)
        controls.pack(fill="x", pady=(14, 0))
        self.setup_button = ttk.Button(controls, text=self.t("setup"), style="Accent.TButton",
                                       command=self._start_setup)
        self.setup_button.pack(side="left")
        self.repair_button = ttk.Button(controls, text=self.t("repair"), command=self._start_setup)
        self.repair_button.pack(side="left", padx=(8, 0))
        self.launch_button = ttk.Button(controls, text=self.t("launch"), command=self._launch, state="disabled")
        self.launch_button.pack(side="left", padx=(8, 0))
        self.logs_button = ttk.Button(controls, text=self.t("logs"), command=self._toggle_logs)
        self.logs_button.pack(side="right")
        self.close_button = ttk.Button(controls, text=self.t("close"), command=self._on_close)
        self.close_button.pack(side="right", padx=(0, 8))

    def _label(self, parent: tk.Widget, key: str, style: str) -> ttk.Label:
        label = ttk.Label(parent, text=self.t(key), style=style)
        self._texts[key] = label
        return label

    def _change_language(self, _event: object = None) -> None:
        self.language = "ar" if self.language_combo.get() == "العربية" else "en"
        self._refresh_static_text()
        self._render_requirements()

    def _refresh_static_text(self) -> None:
        self.root.title(self.t("title"))
        for key, widget in self._texts.items():
            widget.configure(text=self.t(key))
        self.setup_button.configure(text=self.t("setup"))
        self.repair_button.configure(text=self.t("repair"))
        self.launch_button.configure(text=self.t("launch"))
        self.logs_button.configure(text=self.t("hide_logs") if self.logs_visible else self.t("logs"))
        self.close_button.configure(text=self.t("close"))
        self.tree.heading("#0", text=self.t("component"))
        self.tree.heading("status", text=self.t("status"))
        self.tree.heading("detail", text=self.t("details"))
        if self.report:
            self.completion_title.configure(text=self.t("complete"))
            self.completion_detail.configure(text=self.t("complete_detail"))
            self.network_label.configure(text=f"{self.t('network')}: {self.report.get('network', '')}")
            self.pairing_title.configure(text=self.t("pairing"))
            self.pairing_detail.configure(text=self.t("pairing_detail"))

    def _render_requirements(self) -> None:
        self.tree.delete(*self.tree.get_children())
        labels = {
            "python": ("Python 3.10+ and Tkinter", "Python 3.10+ وTkinter"),
            "cmake": ("CMake 3.20+", "CMake 3.20+"),
            "compiler": ("C++17 compiler", "مترجم C++17"),
            "libsodium": ("libsodium", "مكتبة libsodium"),
            "ffmpeg": ("FFmpeg / FFplay", "FFmpeg / FFplay"),
            "python_packages": ("B-Link Python libraries", "مكتبات Python المطلوبة"),
            "system": ("Operating system", "نظام التشغيل"),
        }
        for requirement in self.requirements:
            label = labels.get(requirement.key, (requirement.label, requirement.label))
            name = label[1] if self.language == "ar" else label[0]
            self.tree.insert("", "end", text=name,
                             values=(self.t(STATUS_KEYS.get(requirement.status, "pending")), requirement.detail),
                             tags=(requirement.status,))

    def _start_preflight(self) -> None:
        self._set_busy(True)

        def work() -> None:
            try:
                requirements = self.engine.check()
                self.events.put(("checks", requirements))
                missing = [item.key for item in requirements if item.status == "missing"]
                plan = package_plan(self.engine.info, missing)
                if self.engine.info.family == "windows" and "libsodium" in missing:
                    plan.append(("install", "Microsoft vcpkg (official pinned source)", "libsodium"))
                self.events.put(("plan", plan))
                for item in requirements:
                    self.events.put(("log", f"{item.label}: {item.status} — {item.detail}"))
                self.events.put(("preflight_done", None))
            except Exception as exc:
                self.events.put(("error", str(exc)))
                self.events.put(("preflight_done", None))

        threading.Thread(target=work, daemon=True).start()

    def _start_setup(self) -> None:
        if self.busy:
            return
        if not self.engine.info.supported:
            messagebox.showerror(self.t("probe_failed"), self.t("unsupported"), parent=self.root)
            return
        if not self.requirements:
            messagebox.showinfo(self.t("checking"), self.t("checking"), parent=self.root)
            return
        if any(item.status == "error" for item in self.requirements):
            messagebox.showerror(self.t("probe_failed"), self.t("unsupported"), parent=self.root)
            return
        package_lines = [self._friendly_action(command) for command in self.package_plan]
        content = self.t("setup_confirm") + "\n\n"
        content += "\n".join(f"• {line}" for line in package_lines) if package_lines else self.t("no_system_changes")
        content += "\n\n" + self.t("app_changes") + "\n\n" + self.t("consent_footer")
        if not messagebox.askyesno(self.t("setup"), content, parent=self.root):
            self.status_value.configure(text=self.t("cancelled"))
            return
        self._set_busy(True)
        self.progress.configure(value=0)
        self.completion_card.pack_forget()

        def progress(current: int, total: int, label: str) -> None:
            self.events.put(("progress", (current, total, label)))

        def log(line: str) -> None:
            self.events.put(("log", line))

        def work() -> None:
            try:
                report = self.engine.setup(approved=True, progress=progress, log=log)
                self.events.put(("done", report))
                self.events.put(("checks", self.engine.check()))
            except Exception as exc:
                self.events.put(("error", str(exc)))
            finally:
                self.events.put(("finished", None))

        threading.Thread(target=work, daemon=True).start()

    @staticmethod
    def _friendly_action(command: tuple[str, ...]) -> str:
        if command and command[0] == "install":
            return "Prepare libsodium using the official, commit-pinned Microsoft vcpkg source"
        if not command:
            return "No system changes"
        if command[0] == "apt-get" or (len(command) > 1 and command[1] == "apt-get"):
            if command[-1] == "update":
                return "Refresh the official Ubuntu/Debian package index"
            packages = [item for item in command if not item.startswith("-") and
                        item not in {"pkexec", "apt-get", "install", "update", "no-install-recommends"}]
            return "Ubuntu/Debian packages: " + " ".join(packages)
        if command[0] == "winget":
            package_id = command[command.index("--id") + 1] if "--id" in command else "system component"
            return f"Windows package: {package_id}"
        if command[0] == "brew":
            return "Homebrew packages: " + " ".join(command[2:])
        if command[0] == "xcode-select":
            return "Apple Xcode Command Line Tools"
        return " ".join(command[:5])

    def _launch(self) -> None:
        try:
            self.engine.launch()
            self._log("Started B-Link Desktop.")
        except CommandError as exc:
            messagebox.showerror(self.t("failed"), str(exc), parent=self.root)

    def _on_close(self) -> None:
        if self.busy:
            messagebox.showinfo(self.t("working"), self.t("working"), parent=self.root)
            return
        self.root.destroy()

    def _toggle_logs(self) -> None:
        self.logs_visible = not self.logs_visible
        if self.logs_visible:
            self.log_panel.pack(fill="both", expand=True, pady=(10, 0), before=self.progress_label)
        else:
            self.log_panel.pack_forget()
        self.logs_button.configure(text=self.t("hide_logs") if self.logs_visible else self.t("logs"))

    def _set_busy(self, busy: bool) -> None:
        self.busy = busy
        state = "disabled" if busy else "normal"
        self.setup_button.configure(state=state)
        self.repair_button.configure(state=state)
        if busy:
            self.launch_button.configure(state="disabled")
            self.status_value.configure(text=self.t("working"))
        else:
            if self.report:
                self.launch_button.configure(state="normal")
            if self.requirements:
                self.setup_button.configure(state="normal")
                self.repair_button.configure(state="normal")

    def _log(self, line: str) -> None:
        self.log_text.insert("end", line + "\n")
        self.log_text.see("end")
        try:
            if self.engine.has_managed_install:
                self.log_file.parent.mkdir(parents=True, exist_ok=True)
                with self.log_file.open("a", encoding="utf-8") as log_file:
                    log_file.write(line + "\n")
        except OSError as exc:
            self.log_text.insert("end", f"Could not save detailed log: {exc}\n")
            self.log_text.see("end")

    def _drain_events(self) -> None:
        try:
            while True:
                event, value = self.events.get_nowait()
                if event == "log":
                    self._log(str(value))
                elif event == "checks":
                    self.requirements = value
                    self._render_requirements()
                    ready = sum(item.status == "ok" for item in self.requirements)
                    self.status_value.configure(
                        text=f"{self.t('ready')}: {ready} / {len(self.requirements)}"
                    )
                elif event == "plan":
                    self.package_plan = value
                elif event == "preflight_done":
                    self._set_busy(False)
                    if not self.engine.info.supported:
                        self.status_value.configure(text=self.t("unsupported"))
                        self.setup_button.configure(state="disabled")
                        self.repair_button.configure(state="disabled")
                elif event == "progress":
                    current, total, label = value
                    self.progress.configure(maximum=total, value=current)
                    self.progress_label.configure(text=f"{current}/{total}  {label}")
                elif event == "done":
                    self.report = value
                    self.completion_title.configure(text=self.t("complete"))
                    self.completion_detail.configure(text=self.t("complete_detail"))
                    self.network_label.configure(text=f"{self.t('network')}: {value.get('network', '')}")
                    self.pairing_title.configure(text=self.t("pairing"))
                    self.pairing_detail.configure(text=self.t("pairing_detail"))
                    self.completion_card.pack(fill="x", pady=(10, 0))
                    self.launch_button.configure(state="normal")
                    self.progress.configure(value=8)
                    self.progress_label.configure(text=self.t("complete"))
                elif event == "error":
                    self.status_value.configure(text=self.t("failed"))
                    self._log(f"ERROR: {value}")
                    if not self.logs_visible:
                        self.logs_visible = True
                        self.log_panel.pack(fill="both", expand=True, pady=(10, 0), before=self.progress_label)
                        self.logs_button.configure(text=self.t("hide_logs"))
                    messagebox.showerror(self.t("failed"), str(value), parent=self.root)
                elif event == "finished":
                    self._set_busy(False)
        except queue.Empty:
            pass
        self.root.after(120, self._drain_events)
