from __future__ import annotations

import ipaddress
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path
from typing import Optional
from urllib.parse import urlsplit

# حماية تطبيقات ويندوز (--noconsole) حيث تكون sys.stdout و sys.stderr بقيمة None
# وهذا يمنع تعطل مكتبات uvicorn و torch عند الطباعة في PyInstaller
if sys.stdout is None:
    sys.stdout = open(os.devnull, "w", encoding="utf-8")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w", encoding="utf-8")

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse
from starlette.background import BackgroundTask
import uvicorn

CPU_CORES = os.cpu_count() or 4
APP_DIR = Path(__file__).resolve().parent
WEB_DIR = APP_DIR / "web"
MAX_UPLOAD_MB = int(os.getenv("PUREVIDEO_MAX_UPLOAD_MB", "1024"))
app = FastAPI(title="PureVideo Web Test API", version="1.2.1")
JOBS: dict[str, dict] = {}
JOBS_LOCK = threading.Lock()

# تخزين نموذج العزل في الذاكرة مرة واحدة لتسريع المعالجة المتكررة بدون إعادة تحميل
_CACHED_SEPARATOR = None
_SEPARATOR_LOCK = threading.Lock()

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["GET", "POST"],
    allow_headers=["*"],
)


def get_cpu_separator():
    """تحميل نموذج htdemucs مرة واحدة في الذاكرة للعمل على الـ CPU بأقصى سرعة."""
    global _CACHED_SEPARATOR
    if _CACHED_SEPARATOR is None:
        with _SEPARATOR_LOCK:
            if _CACHED_SEPARATOR is None:
                import torch
                torch.set_num_threads(CPU_CORES)
                try:
                    torch.set_num_interop_threads(1)
                except Exception:
                    pass
                from demucs.api import Separator
                _CACHED_SEPARATOR = Separator(
                    model="htdemucs",
                    device="cpu",
                    jobs=CPU_CORES,
                    progress=False,
                )
    return _CACHED_SEPARATOR


def tool_command(name: str) -> str:
    """Resolve bundled Windows tools when running as a PyInstaller app."""
    if getattr(sys, "frozen", False):
        bundled = Path(getattr(sys, "_MEIPASS", APP_DIR)) / f"{name}.exe"
        if bundled.is_file():
            return str(bundled)
    return name


def run(command: list[str], timeout: Optional[int] = None) -> subprocess.CompletedProcess:
    result = subprocess.run(
        command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, timeout=timeout
    )
    if result.returncode != 0:
        raise RuntimeError((result.stdout or "فشل تنفيذ أمر المعالجة")[-4000:])
    return result


def clean_name(name: str) -> str:
    name = Path(name or "media").name
    return "".join(c for c in name if c.isalnum() or c in "._- ")[:120] or "media"


def validate_public_url(url: str) -> str:
    """Accept public HTTP(S) URLs only; reject local/private network targets."""
    parts = urlsplit((url or "").strip())
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise HTTPException(status_code=400, detail="يجب إدخال رابط HTTP أو HTTPS صالح.")
    host = parts.hostname.lower().rstrip(".")
    if host in {"localhost", "localhost.localdomain"} or host.endswith((".local", ".internal")):
        raise HTTPException(status_code=400, detail="لا يمكن معالجة روابط الشبكات المحلية.")
    try:
        addresses = {item[4][0] for item in socket.getaddrinfo(host, None)}
        if not addresses:
            raise ValueError("no DNS addresses")
        if any(not ipaddress.ip_address(address).is_global for address in addresses):
            raise HTTPException(status_code=400, detail="عنوان الرابط ليس عنوانًا عامًا.")
    except HTTPException:
        raise
    except Exception:
        raise HTTPException(status_code=400, detail="تعذر التحقق من عنوان الموقع.")
    return url.strip()


def yt_dlp_info(url: str) -> dict:
    result = run([
        tool_command("yt-dlp"), "--dump-single-json", "--no-warnings", "--no-playlist",
        "--skip-download", "--js-runtimes", "deno", url
    ], timeout=180)
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError as exc:
        raise RuntimeError("لم يُرجع مصدر الفيديو بيانات صالحة.") from exc


def quality_options(info: dict) -> list[dict]:
    heights = set()
    for item in info.get("formats") or []:
        height = item.get("height")
        video_codec = item.get("vcodec")
        if isinstance(height, int) and height > 0 and video_codec not in (None, "none"):
            heights.add(height)
    options = [{"value": "best", "label": "أفضل جودة متاحة"}]
    options.extend(
        {"value": str(height), "label": f"{height}p"}
        for height in sorted(heights, reverse=True)
    )
    return options


def separate_media(source: Path, work: Path) -> Path:
    """عزل الصوت على الـ CPU فقط بأقصى سرعة مع الحفاظ على جودة htdemucs الأصلية 100%."""
    import torch
    from demucs.audio import save_audio

    stem_dir = work / "separated" / "htdemucs" / source.stem
    stem_dir.mkdir(parents=True, exist_ok=True)
    vocal = stem_dir / "vocals.wav"

    separator = get_cpu_separator()

    with torch.inference_mode():
        _, separated = separator.separate_audio_file(source)

    save_audio(
        separated["vocals"],
        str(vocal),
        samplerate=separator.samplerate,
        clip="rescale",
    )

    if not vocal.exists() or vocal.stat().st_size == 0:
        raise RuntimeError("لم يُنتج نموذج الفصل مسار الكلام.")
    return vocal


def is_video(path: Path) -> bool:
    result = run([
        tool_command("ffprobe"), "-v", "error", "-select_streams", "v:0",
        "-show_entries", "stream=codec_type", "-of", "csv=p=0", str(path)
    ])
    return bool(result.stdout.strip())


def process_file(source: Path, original_name: str, work: Path) -> Path:
    vocal = separate_media(source, work)
    output = work / (
        "PureVideo_" + clean_name(Path(original_name).stem)
        + (".mp4" if is_video(source) else ".mp3")
    )
    if is_video(source):
        run([
            tool_command("ffmpeg"), "-y", "-i", str(source), "-i", str(vocal),
            "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
            "-c:a", "aac", "-b:a", "192k", "-shortest",
            "-movflags", "+faststart", str(output)
        ], timeout=60 * 60)
    else:
        run([
            tool_command("ffmpeg"), "-y", "-i", str(vocal), "-vn",
            "-c:a", "libmp3lame", "-b:a", "192k", str(output)
        ], timeout=60 * 60)
    if not output.exists() or output.stat().st_size == 0:
        raise RuntimeError("لم يتم إنشاء ملف ناتج.")
    return output


def response_for(source: Path, original_name: str, work: Path):
    try:
        output = process_file(source, original_name, work)
    except Exception as exc:
        shutil.rmtree(work, ignore_errors=True)
        raise HTTPException(status_code=500, detail=str(exc)[-4000:])
    return FileResponse(
        output,
        media_type="video/mp4" if output.suffix == ".mp4" else "audio/mpeg",
        filename=output.name,
        background=BackgroundTask(shutil.rmtree, work, ignore_errors=True),
    )


@app.get("/", response_class=HTMLResponse)
def home():
    page = WEB_DIR / "index.html"
    if not page.is_file():
        raise HTTPException(status_code=500, detail="واجهة الموقع غير موجودة.")
    return HTMLResponse(page.read_text(encoding="utf-8"))


@app.get("/api/status")
def status():
    return {
        "ok": True,
        "service": "PureVideo",
        "version": "1.2.1",
        "engine": f"Demucs htdemucs (CPU x{CPU_CORES})",
        "link_inspection": True,
    }


@app.post("/api/info")
def inspect_url(url: str = Form(...)):
    safe_url = validate_public_url(url)
    try:
        info = yt_dlp_info(safe_url)
        if info.get("_type") == "playlist":
            raise HTTPException(status_code=400, detail="روابط قوائم التشغيل غير مدعومة؛ استخدمي رابط فيديو واحدًا.")
        return {
            "title": info.get("title") or "فيديو",
            "duration": info.get("duration"),
            "thumbnail": info.get("thumbnail"),
            "extractor": info.get("extractor_key") or info.get("extractor") or "مصدر فيديو",
            "qualities": quality_options(info),
        }
    except HTTPException:
        raise
    except Exception as exc:
        raise HTTPException(
            status_code=400,
            detail=("تعذر استخراج بيانات الفيديو. قد يكون الرابط خاصًا أو يتطلب تسجيل دخول أو غير مدعوم. " + str(exc))[-2500:],
        )


@app.post("/api/process/upload/start")
async def process_upload_start(file: UploadFile = File(...)):
    name = clean_name(file.filename or "upload.bin")
    work = Path(tempfile.mkdtemp(prefix="purevideo_"))
    source = work / name
    size = 0
    try:
        with source.open("wb") as out:
            while chunk := await file.read(1024 * 1024):
                size += len(chunk)
                if size > MAX_UPLOAD_MB * 1024 * 1024:
                    raise HTTPException(status_code=413, detail="حجم الملف يتجاوز الحد المسموح.")
                out.write(chunk)
    except Exception:
        shutil.rmtree(work, ignore_errors=True)
        raise
    finally:
        await file.close()
    if size == 0:
        shutil.rmtree(work, ignore_errors=True)
        raise HTTPException(status_code=400, detail="الملف فارغ.")
    return create_job(work, lambda: process_file(source, name, work))


def download_and_process_url(safe_url: str, quality: str, work: Path) -> Path:
    if quality != "best":
        if not quality.isdigit() or not 144 <= int(quality) <= 4320:
            raise ValueError("اختيار الجودة غير صالح.")
        format_selector = f"bv*[height<={int(quality)}]+ba/b[height<={int(quality)}]"
    else:
        format_selector = "bv*+ba/b"
    template = str(work / "download.%(ext)s")
    run([tool_command("yt-dlp"), "--no-playlist", "--max-filesize", f"{MAX_UPLOAD_MB}M",
         "--js-runtimes", "deno", "-f", format_selector,
         "--merge-output-format", "mp4", "-o", template, safe_url], timeout=60 * 30)
    candidates = [p for p in work.iterdir() if p.is_file() and p.name.startswith("download.")
                  and not p.name.endswith((".part", ".ytdl"))]
    if not candidates:
        raise RuntimeError("لم يتم العثور على ملف فيديو قابل للتنزيل.")
    source = max(candidates, key=lambda p: p.stat().st_size)
    return process_file(source, source.name, work)


@app.post("/api/process/url/start")
def process_url_start(url: str = Form(...), quality: str = Form("best")):
    safe_url = validate_public_url(url)
    if quality != "best" and (not quality.isdigit() or not 144 <= int(quality) <= 4320):
        raise HTTPException(status_code=400, detail="اختيار الجودة غير صالح.")
    work = Path(tempfile.mkdtemp(prefix="purevideo_"))
    return create_job(work, lambda: download_and_process_url(safe_url, quality, work))


def create_job(work: Path, worker):
    job_id = uuid.uuid4().hex
    with JOBS_LOCK:
        JOBS[job_id] = {"state": "queued", "stage": "في قائمة الانتظار", "error": None,
                        "output": None, "work": str(work)}

    def execute():
        try:
            with JOBS_LOCK:
                JOBS[job_id].update(state="running", stage="جارٍ تنزيل الفيديو أو تجهيز الملف")
            output = worker()
            with JOBS_LOCK:
                JOBS[job_id].update(state="completed", stage="اكتملت المعالجة، جارٍ تجهيز التنزيل",
                                    output=str(output))
        except Exception as exc:
            shutil.rmtree(work, ignore_errors=True)
            with JOBS_LOCK:
                JOBS[job_id].update(state="failed", stage="تعذرت المعالجة", error=str(exc)[-3500:])
    threading.Thread(target=execute, daemon=True).start()
    return {"job_id": job_id, "state": "queued"}


@app.get("/api/jobs/{job_id}")
def job_status(job_id: str):
    with JOBS_LOCK:
        job = JOBS.get(job_id)
        if not job:
            raise HTTPException(status_code=404, detail="مهمة المعالجة غير موجودة أو انتهت الجلسة.")
        return {k: job[k] for k in ("state", "stage", "error")}


@app.get("/api/jobs/{job_id}/download")
def job_download(job_id: str):
    with JOBS_LOCK:
        job = JOBS.get(job_id)
        if not job or job["state"] != "completed" or not job["output"]:
            raise HTTPException(status_code=409, detail="الملف الناتج غير جاهز.")
        output, work = Path(job["output"]), Path(job["work"])
    if not output.is_file():
        raise HTTPException(status_code=404, detail="الملف الناتج غير موجود.")
    return FileResponse(output, media_type="video/mp4" if output.suffix == ".mp4" else "audio/mpeg",
                        filename=output.name,
                        background=BackgroundTask(shutil.rmtree, work, ignore_errors=True))


def start_server(port: int = 8000, host: str = "0.0.0.0"):
    config = uvicorn.Config(app, host=host, port=port, log_level="warning")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    return thread


def _warm_up_model():
    """تجهيز النموذج في الذاكرة بهدوء بعد إقلاع السيرفر دون تعطيل استجابة الواجهة."""
    time.sleep(4.0)
    try:
        get_cpu_separator()
    except Exception:
        pass


if __name__ == "__main__":
    # Keep the desktop API local to this PC; do not expose it to the LAN.
    if getattr(sys, "frozen", False):
        bundled_dir = Path(getattr(sys, "_MEIPASS", APP_DIR))
        os.environ["PATH"] = str(bundled_dir) + os.pathsep + os.environ.get("PATH", "")
    server_thread = start_server(host="127.0.0.1")
    threading.Thread(target=_warm_up_model, daemon=True).start()
    import webbrowser
    time.sleep(1.0)
    webbrowser.open("http://127.0.0.1:8000")
    server_thread.join()
