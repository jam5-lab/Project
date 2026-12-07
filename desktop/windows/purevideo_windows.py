from __future__ import annotations

import os
import queue
import shutil
import subprocess
import tempfile
import threading
import time
import sys
from pathlib import Path
from urllib.parse import urlparse
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

APP_TITLE = "PureVideo"

# Common video formats supported by FFmpeg/FFprobe.
# The actual media type is detected from streams, not the filename suffix.
VIDEO_EXTENSIONS = (
    ".mp4", ".m4v", ".mkv", ".mov", ".avi", ".webm", ".wmv", ".flv",
    ".mpeg", ".mpg", ".mpe", ".m2v", ".ts", ".mts", ".m2ts", ".3gp",
    ".3g2", ".ogv", ".vob", ".asf", ".divx", ".f4v", ".mxf", ".dv",
    ".y4m", ".nut", ".rm", ".rmvb", ".mpv", ".mpg2", ".mpg4",
)
AUDIO_EXTENSIONS = (
    ".mp3", ".wav", ".m4a", ".aac", ".flac", ".ogg", ".opus",
    ".wma", ".aiff", ".aif", ".alac", ".ac3", ".eac3", ".amr",
)
BG = "#101126"
PANEL = "#1b1d3a"
TEXT = "#f4f3ff"
MUTED = "#b7b9d6"
PURPLE = "#8b5cf6"
CYAN = "#39d8f2"
CORAL = "#ff7892"


def candidate_python_paths() -> list[str]:
    local = Path(os.environ.get("LOCALAPPDATA", ""))
    candidates = [
        local / "Python" / "bin" / "python.exe",
        local / "Programs" / "Python" / "Python312" / "python.exe",
        local / "Programs" / "Python" / "Python311" / "python.exe",
    ]
    found = shutil.which("python")
    if found:
        candidates.append(Path(found))
    if not getattr(__import__("sys"), "frozen", False):
        candidates.append(Path(__import__("sys").executable))
    unique: list[str] = []
    for item in candidates:
        value = str(item)
        if item.is_file() and value not in unique:
            unique.append(value)
    return unique


def python_utf8_env() -> dict[str, str]:
    """Force UTF-8 in child Python processes, including Demucs console output."""
    env = os.environ.copy()
    env["PYTHONUTF8"] = "1"
    env["PYTHONIOENCODING"] = "utf-8:replace"
    return env


def locate_python() -> str | None:
    for candidate in candidate_python_paths():
        try:
            result = subprocess.run(
                [candidate, "-m", "demucs", "--help"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=15,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if result.returncode == 0:
                return candidate
        except Exception:
            pass
    return None


def locate_ytdlp() -> str | None:
    candidates = []
    for base in (Path(sys.executable).resolve().parent, Path(sys.argv[0]).resolve().parent,
                 Path(__file__).resolve().parent):
        candidates.append(base / "yt-dlp.exe")
    found = shutil.which("yt-dlp.exe") or shutil.which("yt-dlp")
    if found:
        candidates.append(Path(found))
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)
    return None


def locate_binary(name: str) -> str | None:
    found = shutil.which(name)
    if found:
        return found
    local = Path(os.environ.get("LOCALAPPDATA", ""))
    patterns = [
        str(local / "Microsoft" / "WinGet" / "Packages" / "Gyan.FFmpeg*" / "**" / "bin" / f"{name}.exe"),
        str(Path("C:/ffmpeg/bin") / f"{name}.exe"),
    ]
    import glob
    for pattern in patterns:
        matches = glob.glob(pattern, recursive=True)
        if matches:
            return matches[0]
    return None


class PureVideoApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("PureVideo | Windows")
        self.root.geometry("760x650")
        self.root.minsize(680, 590)
        self.root.configure(bg=BG)
        self.events: queue.Queue[tuple[str, str]] = queue.Queue()
        self.worker: threading.Thread | None = None
        self.process: subprocess.Popen | None = None
        self.cancel_requested = False
        self.source = tk.StringVar()
        self.output_dir = tk.StringVar(value=str(Path.home() / "Videos"))
        self.status = tk.StringVar(value="جارٍ فحص الأدوات المثبتة...")
        self.python = locate_python()
        self.ffmpeg = locate_binary("ffmpeg")
        self.ffprobe = locate_binary("ffprobe")
        self.ytdlp = locate_ytdlp()
        self.url = tk.StringVar()
        self.model = "htdemucs_6s"

        self._build_ui()
        self.root.after(150, self._poll_events)
        self.root.after(250, self._show_environment)

    def _build_ui(self):
        style = ttk.Style()
        style.theme_use("clam")
        style.configure("PV.Horizontal.TProgressbar", troughcolor=PANEL,
                        background=CYAN, bordercolor=PANEL, lightcolor=CYAN,
                        darkcolor=CYAN)

        header = tk.Frame(self.root, bg=BG)
        header.pack(fill="x", padx=28, pady=(22, 12))
        tk.Label(header, text="PV", fg=CYAN, bg=BG,
                 font=("Segoe UI", 25, "bold")).pack(side="left", padx=(0, 14))
        titlebox = tk.Frame(header, bg=BG)
        titlebox.pack(side="left")
        tk.Label(titlebox, text="PureVideo", fg=TEXT, bg=BG,
                 font=("Segoe UI", 24, "bold")).pack(anchor="w")
        tk.Label(titlebox, text="نسخة Windows — معالجة محلية على الجهاز",
                 fg=MUTED, bg=BG, font=("Segoe UI", 10)).pack(anchor="w")

        link_card = tk.Frame(self.root, bg=PANEL, padx=20, pady=14)
        link_card.pack(fill="x", padx=28, pady=(4, 8))
        tk.Label(link_card, text="رابط فيديو عام", fg=TEXT, bg=PANEL,
                 font=("Segoe UI", 11, "bold")).pack(anchor="w")
        tk.Label(link_card, text="الصقي رابطًا عامًا تدعمه yt-dlp. لا يدعم DRM أو المحتوى الذي يتطلب تسجيل دخول.",
                 fg=MUTED, bg=PANEL, font=("Segoe UI", 9), wraplength=680,
                 justify="left").pack(anchor="w", pady=(3, 8))
        tk.Entry(link_card, textvariable=self.url, bg="#252849", fg=TEXT,
                 insertbackground=TEXT, relief="flat", font=("Segoe UI", 10)).pack(fill="x", ipady=9)

        card = tk.Frame(self.root, bg=PANEL, padx=20, pady=18)
        card.pack(fill="x", padx=28, pady=10)
        tk.Label(card, text="اختيار ملف", fg=TEXT, bg=PANEL,
                 font=("Segoe UI", 13, "bold")).pack(anchor="w")
        tk.Label(card, text="اختاري فيديو أو ملفًا صوتيًا من الكمبيوتر.",
                 fg=MUTED, bg=PANEL, font=("Segoe UI", 10)).pack(anchor="w", pady=(4, 12))
        row = tk.Frame(card, bg=PANEL)
        row.pack(fill="x")
        self.file_entry = tk.Entry(row, textvariable=self.source, state="readonly",
                                   readonlybackground="#252849", fg=TEXT,
                                   insertbackground=TEXT, relief="flat",
                                   font=("Segoe UI", 10))
        self.file_entry.pack(side="left", fill="x", expand=True, ipady=10, padx=(0, 8))
        self._button(row, "استعراض", self._choose_file, CYAN, BG).pack(side="right")

        tk.Label(card, text="مجلد حفظ النتيجة", fg=TEXT, bg=PANEL,
                 font=("Segoe UI", 10, "bold")).pack(anchor="w", pady=(16, 6))
        outrow = tk.Frame(card, bg=PANEL)
        outrow.pack(fill="x")
        tk.Entry(outrow, textvariable=self.output_dir, state="readonly",
                 readonlybackground="#252849", fg=TEXT, relief="flat",
                 font=("Segoe UI", 9)).pack(side="left", fill="x", expand=True,
                                           ipady=9, padx=(0, 8))
        self._button(outrow, "تغيير", self._choose_output, PURPLE, TEXT).pack(side="right")

        actions = tk.Frame(self.root, bg=BG)
        actions.pack(fill="x", padx=28, pady=(8, 10))
        self.start_button = self._button(actions, "ابدئي العزل", self._start, PURPLE, TEXT)
        self.start_button.pack(side="left", fill="x", expand=True, ipady=5, padx=(0, 8))
        self.cancel_button = self._button(actions, "إلغاء", self._cancel, CORAL, BG)
        self.cancel_button.pack(side="right", ipady=5)
        self.cancel_button.configure(state="disabled")

        status_card = tk.Frame(self.root, bg=PANEL, padx=18, pady=14)
        status_card.pack(fill="x", padx=28, pady=8)
        tk.Label(status_card, text="حالة العملية", fg=CYAN, bg=PANEL,
                 font=("Segoe UI", 10, "bold")).pack(anchor="w")
        tk.Label(status_card, textvariable=self.status, fg=TEXT, bg=PANEL,
                 font=("Segoe UI", 10), wraplength=660, justify="left").pack(anchor="w", pady=(7, 8))
        self.progress = ttk.Progressbar(status_card, mode="indeterminate",
                                        style="PV.Horizontal.TProgressbar")
        self.progress.pack(fill="x")

        log_card = tk.Frame(self.root, bg=PANEL, padx=14, pady=12)
        log_card.pack(fill="both", expand=True, padx=28, pady=(8, 16))
        tk.Label(log_card, text="تفاصيل التنفيذ", fg=TEXT, bg=PANEL,
                 font=("Segoe UI", 10, "bold")).pack(anchor="w", pady=(0, 7))
        self.log = tk.Text(log_card, height=9, bg="#11142b", fg=MUTED,
                           insertbackground=TEXT, relief="flat", wrap="word",
                           font=("Consolas", 9), state="disabled")
        self.log.pack(fill="both", expand=True)
        tk.Label(self.root,
                 text="الملفات المحلية لا تغادر الكمبيوتر. هذه النسخة لا تغيّر تطبيق Android.",
                 fg=MUTED, bg=BG, font=("Segoe UI", 9)).pack(pady=(0, 12))

    def _button(self, parent, label, command, color, foreground):
        return tk.Button(parent, text=label, command=command, bg=color,
                         fg=foreground, activebackground=color,
                         activeforeground=foreground, relief="flat",
                         borderwidth=0, cursor="hand2",
                         font=("Segoe UI", 10, "bold"), padx=18, pady=9)

    def _log(self, text: str):
        self.log.configure(state="normal")
        self.log.insert("end", text.rstrip() + "\n")
        self.log.see("end")
        self.log.configure(state="disabled")

    def _show_environment(self):
        missing = []
        if not self.python:
            missing.append("Python مع Demucs")
        if not self.ffmpeg or not self.ffprobe:
            missing.append("FFmpeg وFFprobe")
        if missing:
            self.status.set("الأدوات غير مكتملة: " + "، ".join(missing))
            self._log("تعذر العثور على: " + "، ".join(missing))
            self._log("لم يتم تثبيت أو تنزيل أي أداة تلقائيًا.")
        else:
            self.status.set("جاهز. تم العثور على Python وDemucs وFFmpeg.")
            self._log("Python: " + self.python)
            self._log("FFmpeg: " + self.ffmpeg)
            self._log("Demucs جاهز. سيُستخدم CPU وملف واحد في كل مرة.")
            self._log("yt-dlp: " + (self.ytdlp if self.ytdlp else "غير موجود؛ ميزة الروابط غير متاحة."))
            self._log("النموذج الافتراضي: htdemucs_6s، مع الرجوع إلى htdemucs إذا لم يكن مدعومًا.")

    def _choose_file(self):
        video_patterns = " ".join("*" + ext for ext in VIDEO_EXTENSIONS)
        audio_patterns = " ".join("*" + ext for ext in AUDIO_EXTENSIONS)
        media_patterns = video_patterns + " " + audio_patterns
        path = filedialog.askopenfilename(
            title="اختيار فيديو أو صوت",
            filetypes=[
                ("كل ملفات الفيديو الشائعة", video_patterns),
                ("كل ملفات الصوت الشائعة", audio_patterns),
                ("جميع ملفات الوسائط", media_patterns),
                ("كل الملفات — بما فيها الامتدادات الأخرى", "*.*"),
            ],
        )
        if path:
            self.source.set(path)

    def _choose_output(self):
        path = filedialog.askdirectory(title="اختيار مجلد حفظ النتيجة")
        if path:
            self.output_dir.set(path)

    def _start(self):
        if self.worker and self.worker.is_alive():
            return
        if not self.python or not self.ffmpeg or not self.ffprobe:
            messagebox.showerror("الأدوات غير مكتملة",
                                 "تأكدي من وجود Python وDemucs وFFmpeg وFFprobe على الجهاز.")
            return
        url = self.url.get().strip()
        source = Path(self.source.get()) if self.source.get().strip() else None
        out_dir = Path(self.output_dir.get())
        if url:
            parsed = urlparse(url)
            if parsed.scheme not in ("http", "https") or not parsed.netloc:
                messagebox.showwarning("الرابط غير صالح", "أدخلي رابطًا يبدأ بـ http:// أو https://")
                return
            if not self.ytdlp:
                messagebox.showerror("أداة الروابط غير موجودة", "لم يتم العثور على yt-dlp.exe بجانب التطبيق.")
                return
        elif source is None or not source.is_file():
            messagebox.showwarning("اختيار الملف", "اختاري ملفًا من الجهاز أو الصقي رابطًا عامًا.")
            return
        if not out_dir.is_dir():
            messagebox.showwarning("مجلد الحفظ", "اختاري مجلد حفظ موجودًا.")
            return
        self.cancel_requested = False
        self.start_button.configure(state="disabled")
        self.cancel_button.configure(state="normal")
        self.progress.start(12)
        self.status.set("بدأ تجهيز الملف...")
        self.worker = threading.Thread(target=self._process, args=(source, out_dir, url or None), daemon=True)
        self.worker.start()

    def _cancel(self):
        self.cancel_requested = True
        if self.process and self.process.poll() is None:
            try:
                self.process.terminate()
            except Exception:
                pass
        self.status.set("جارٍ إيقاف العملية...")

    def _run_stream(self, command: list[str], stage: str):
        self.events.put(("log", "$ " + subprocess.list2cmdline(command)))
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        self.process = subprocess.Popen(
            command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, encoding="utf-8", errors="replace", bufsize=1,
            env=python_utf8_env(),
            creationflags=creationflags
        )
        assert self.process.stdout is not None
        for line in self.process.stdout:
            if line.strip():
                self.events.put(("log", line.rstrip()))
        code = self.process.wait()
        self.process = None
        if self.cancel_requested:
            raise InterruptedError("أُلغيت العملية بواسطة المستخدم.")
        if code != 0:
            raise RuntimeError(f"فشل {stage} (رمز الخروج {code}). راجعي سجل التنفيذ.")
    
    def _process(self, source: Path | None, out_dir: Path, url: str | None = None):
        started = time.perf_counter()
        work = Path(tempfile.mkdtemp(prefix="PureVideo_work_"))
        try:
            if url:
                download_dir = work / "download"
                download_dir.mkdir(parents=True, exist_ok=True)
                self.events.put(("status", "جارٍ جلب الفيديو من الرابط العام..."))
                self._run_stream(
                    [self.ytdlp, "--no-playlist", "--newline", "--progress", "--no-warnings",
                     "-f", "bv*+ba/b", "--merge-output-format", "mp4",
                     "--ffmpeg-location", self.ffmpeg,
                     "-o", str(download_dir / "%(title).180B.%(ext)s"), url],
                    "تنزيل الفيديو من الرابط"
                )
                candidates = [
                    p for p in download_dir.iterdir()
                    if p.is_file()
                    and p.suffix.lower() not in {
                        ".part", ".ytdl", ".json", ".description", ".jpg",
                        ".jpeg", ".png", ".webp", ".vtt", ".srt",
                    }
                ]
                if not candidates:
                    raise RuntimeError("لم يعثر yt-dlp على ملف فيديو بعد التنزيل. قد يكون الرابط غير مدعوم أو يتطلب تسجيل دخول.")
                source = max(candidates, key=lambda p: p.stat().st_mtime)
                self.events.put(("log", "تم تنزيل: " + source.name))
            if source is None or not source.is_file():
                raise RuntimeError("لم يتم العثور على ملف صالح للمعالجة.")
            self.events.put(("status", "جارٍ فحص الملف وتجهيز نموذج العزل..."))
            probe = subprocess.run(
                [self.ffprobe, "-v", "error", "-select_streams", "v:0",
                 "-show_entries", "stream=codec_type", "-of", "csv=p=0", str(source)],
                capture_output=True, text=True, encoding="utf-8", errors="replace",
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)
            )
            if probe.returncode != 0:
                raise RuntimeError("تعذر قراءة الملف بواسطة FFprobe: " + probe.stderr[-1000:])
            is_video = bool(probe.stdout.strip())

            model_check = subprocess.run(
                [self.python, "-X", "utf8", "-m", "demucs", "--list-models"],
                env=python_utf8_env(), capture_output=True, text=True, encoding="utf-8", errors="replace",
                timeout=60, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)
            )
            available_models = model_check.stdout + model_check.stderr
            model = "htdemucs_6s" if "htdemucs_6s" in available_models else "htdemucs"
            self.events.put(("log", "النموذج المستخدم: " + model))
            self.events.put(("status", "جارٍ عزل المسارات الصوتية. قد تستغرق العملية وقتًا على CPU..."))

            stem_root = work / "stems"
            self._run_stream(
                [self.python, "-X", "utf8", "-m", "demucs", "-n", model, "--device", "cpu",
                 "--jobs", "1", "-o", str(stem_root), str(source)],
                "Demucs"
            )
            stem_dir = stem_root / model / source.stem
            vocal = stem_dir / "vocals.wav"
            other = stem_dir / "other.wav"
            if not vocal.is_file() or not other.is_file():
                raise RuntimeError("لم يعثر التطبيق على مساري vocals.wav وother.wav الناتجين من Demucs.")

            mixed = work / "preserved_voice_and_other.wav"
            self.events.put(("status", "اكتمل الفصل. جارٍ دمج الصوت البشري والمؤثرات المحفوظة..."))
            self._run_stream(
                [self.ffmpeg, "-y", "-i", str(vocal), "-i", str(other),
                 "-filter_complex", "[0:a][1:a]amix=inputs=2:duration=longest:normalize=0[a]",
                 "-map", "[a]", "-c:a", "pcm_s16le", str(mixed)],
                "دمج المسارات الصوتية"
            )

            suffix = ".mp4" if is_video else ".mp3"
            base_name = "PureVideo_" + source.stem
            output = out_dir / (base_name + suffix)
            counter = 2
            while output.exists():
                output = out_dir / f"{base_name}_{counter}{suffix}"
                counter += 1

            self.events.put(("status", "جارٍ إنشاء الملف النهائي..."))
            if is_video:
                # Try a lossless video stream copy first. If the original codec
                # cannot be muxed into MP4, fall back to high-quality H.264.
                copy_command = [
                    self.ffmpeg, "-y", "-i", str(source), "-i", str(mixed),
                    "-map", "0:v:0", "-map", "1:a:0", "-map_metadata", "0",
                    "-c:v", "copy", "-c:a", "aac", "-b:a", "192k",
                    "-shortest", "-movflags", "+faststart", str(output),
                ]
                try:
                    self._run_stream(copy_command, "حفظ الفيديو دون إعادة ترميز")
                except RuntimeError as copy_error:
                    self.events.put((
                        "log",
                        "تعذر وضع ترميز الفيديو الأصلي داخل MP4؛ ستتم إعادة ترميز الفيديو إلى H.264 بجودة عالية. "
                        + str(copy_error),
                    ))
                    self._run_stream(
                        [
                            self.ffmpeg, "-y", "-i", str(source), "-i", str(mixed),
                            "-map", "0:v:0", "-map", "1:a:0", "-map_metadata", "0",
                            "-c:v", "libx264", "-preset", "medium", "-crf", "18",
                            "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k",
                            "-shortest", "-movflags", "+faststart", str(output),
                        ],
                        "تحويل الفيديو إلى MP4 متوافق بجودة عالية",
                    )
            else:
                self._run_stream(
                    [self.ffmpeg, "-y", "-i", str(mixed), "-vn",
                     "-c:a", "libmp3lame", "-b:a", "192k", str(output)],
                    "إنشاء صوت MP3"
                )
            if not output.is_file() or output.stat().st_size == 0:
                raise RuntimeError("لم يتم إنشاء ملف ناتج صالح.")
            elapsed = time.perf_counter() - started
            self.events.put(("done", f"اكتملت المعالجة خلال {elapsed / 60:.1f} دقيقة.\nالملف: {output}"))
        except InterruptedError:
            self.events.put(("error", "تم إلغاء المعالجة."))
        except Exception as exc:
            self.events.put(("error", str(exc)))
        finally:
            self.process = None
            shutil.rmtree(work, ignore_errors=True)

    def _poll_events(self):
        try:
            while True:
                kind, value = self.events.get_nowait()
                if kind == "log":
                    self._log(value)
                elif kind == "status":
                    self.status.set(value)
                elif kind == "done":
                    self.progress.stop()
                    self.status.set(value)
                    self._log(value)
                    self._finish_ui()
                    messagebox.showinfo("PureVideo", value)
                elif kind == "error":
                    self.progress.stop()
                    self.status.set(value)
                    self._log(value)
                    self._finish_ui()
                    if value != "تم إلغاء المعالجة.":
                        messagebox.showerror("تعذرت المعالجة", value)
        except queue.Empty:
            pass
        self.root.after(150, self._poll_events)

    def _finish_ui(self):
        self.start_button.configure(state="normal")
        self.cancel_button.configure(state="disabled")

    def close(self):
        if self.worker and self.worker.is_alive():
            if not messagebox.askyesno("إغلاق PureVideo", "المعالجة تعمل. هل تريدين إيقافها وإغلاق التطبيق؟"):
                return
            self._cancel()
        self.root.destroy()


def main():
    root = tk.Tk()
    app = PureVideoApp(root)
    root.protocol("WM_DELETE_WINDOW", app.close)
    root.mainloop()


if __name__ == "__main__":
    main()
