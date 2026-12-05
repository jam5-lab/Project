from __future__ import annotations

import ipaddress
import json
import os
import shutil
import socket
import subprocess
import tempfile
import threading
from pathlib import Path
from typing import Optional
from urllib.parse import urlsplit

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse, HTMLResponse
from starlette.background import BackgroundTask
from fastapi.middleware.cors import CORSMiddleware
import uvicorn

APP_DIR = Path(__file__).resolve().parent
WEB_DIR = APP_DIR / "web"
MAX_UPLOAD_MB = int(os.getenv("PUREVIDEO_MAX_UPLOAD_MB", "1024"))
app = FastAPI(title="PureVideo Web Test API", version="1.1.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["GET", "POST"],
    allow_headers=["*"],
)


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
        "yt-dlp", "--dump-single-json", "--no-warnings", "--no-playlist",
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
    # Demucs extracts vocals. It cannot guarantee perfect environmental-sound preservation.
    stem_dir = work / "separated"
    run([
        "python", "-m", "demucs", "-n", "htdemucs", "--two-stems=vocals",
        "-o", str(stem_dir), str(source)
    ], timeout=60 * 60)
    vocal = stem_dir / "htdemucs" / source.stem / "vocals.wav"
    if not vocal.exists() or vocal.stat().st_size == 0:
        raise RuntimeError("لم يُنتج نموذج الفصل مسار الكلام.")
    return vocal


def is_video(path: Path) -> bool:
    result = run([
        "ffprobe", "-v", "error", "-select_streams", "v:0",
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
            "ffmpeg", "-y", "-i", str(source), "-i", str(vocal),
            "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
            "-c:a", "aac", "-b:a", "192k", "-shortest",
            "-movflags", "+faststart", str(output)
        ], timeout=60 * 60)
    else:
        run([
            "ffmpeg", "-y", "-i", str(vocal), "-vn",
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
        "version": "1.1.0",
        "engine": "Demucs htdemucs",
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


@app.post("/api/process/upload")
async def process_upload(file: UploadFile = File(...)):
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
    return response_for(source, name, work)


@app.post("/api/process/url")
def process_url(url: str = Form(...), quality: str = Form("best")):
    safe_url = validate_public_url(url)
    if quality != "best":
        if not quality.isdigit() or not 144 <= int(quality) <= 4320:
            raise HTTPException(status_code=400, detail="اختيار الجودة غير صالح.")
        height = int(quality)
        format_selector = f"bv*[height<={height}]+ba/b[height<={height}]"
    else:
        format_selector = "bv*+ba/b"

    work = Path(tempfile.mkdtemp(prefix="purevideo_"))
    template = str(work / "download.%(ext)s")
    try:
        run([
            "yt-dlp", "--no-playlist", "--max-filesize", f"{MAX_UPLOAD_MB}M",
            "--js-runtimes", "deno", "-f", format_selector,
            "--merge-output-format", "mp4", "-o", template, safe_url
        ], timeout=60 * 30)
        candidates = [
            path for path in work.iterdir()
            if path.is_file() and path.name.startswith("download.")
            and not path.name.endswith((".part", ".ytdl"))
        ]
        if not candidates:
            raise RuntimeError("لم يتم العثور على ملف فيديو قابل للتنزيل.")
        source = max(candidates, key=lambda path: path.stat().st_size)
        return response_for(source, source.name, work)
    except HTTPException:
        shutil.rmtree(work, ignore_errors=True)
        raise
    except Exception as exc:
        shutil.rmtree(work, ignore_errors=True)
        raise HTTPException(
            status_code=400,
            detail=("تعذر تنزيل الرابط أو اختيار الجودة. لا يدعم PureVideo تجاوز DRM أو تسجيل الدخول أو قيود الوصول. " + str(exc))[-3500:],
        )


def start_server(port: int = 8000):
    config = uvicorn.Config(app, host="0.0.0.0", port=port, log_level="info")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    return thread
