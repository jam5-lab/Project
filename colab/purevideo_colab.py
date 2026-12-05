from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import threading
import uuid
from pathlib import Path
from typing import Optional

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse, HTMLResponse
from starlette.background import BackgroundTask
from fastapi.middleware.cors import CORSMiddleware
import uvicorn

APP_DIR = Path(__file__).resolve().parent
MAX_UPLOAD_MB = int(os.getenv("PUREVIDEO_MAX_UPLOAD_MB", "1024"))
app = FastAPI(title="PureVideo Colab API", version="1.0.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["GET", "POST"],
    allow_headers=["*"],
)

PAGE = r"""<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>PureVideo</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#10131c;color:#f5f6fa;font-family:system-ui,Arial;padding:24px}
main{max-width:620px;margin:5vh auto;background:#1b2030;border:1px solid #343b52;border-radius:22px;padding:24px}
h1{margin:0 0 8px;color:#a9b8ff}p{color:#c4c9d8;line-height:1.7}
.tabs{display:flex;gap:8px;margin:20px 0}.tabs button{flex:1}
button,.file{border:0;border-radius:12px;padding:14px;background:#6578ed;color:white;font-weight:700;font-size:15px;cursor:pointer}
input{width:100%;padding:14px;border-radius:10px;border:1px solid #48506a;background:#111624;color:white;margin:10px 0}
.panel{display:none}.panel.active{display:block}.muted{font-size:13px;color:#9ca5bd}
#status{margin-top:18px;padding:12px;border-radius:10px;background:#111624;white-space:pre-wrap}
button:disabled{opacity:.5}.note{font-size:12px;color:#9ca5bd;margin-top:16px}
</style></head>
<body><main>
<h1>PureVideo</h1><p>أزيلي الموسيقى من الفيديو أو الصوت مع محاولة الاحتفاظ بالكلام والأصوات البشرية.</p>
<div class="tabs"><button onclick="tab('upload')">رفع ملف</button><button onclick="tab('url')">رابط فيديو</button></div>
<section id="upload" class="panel active">
<label>اختاري ملف فيديو أو صوت</label><input id="media" type="file" accept="video/*,audio/*">
<button id="uploadBtn" onclick="uploadFile()">ابدأ العزل</button>
</section>
<section id="url" class="panel">
<label>الصقي رابط الفيديو</label><input id="mediaUrl" type="url" placeholder="https://...">
<button id="urlBtn" onclick="processUrl()">تنزيل ومعالجة</button>
<p class="muted">إذا رفض YouTube التنزيل برسالة "Sign in to confirm you're not a bot"، يلزم استخدام جلسة YouTube مسجّلة الدخول من متصفح، وليس جلسة تطبيق YouTube.</p>
<details class="muted"><summary style="cursor:pointer;color:#a9b8ff;padding:8px 0">طريقة تجهيز Cookies على Android</summary>
<ol>
<li>افتحي متصفحًا يدعم إضافات Chrome مثل Kiwi Browser، ثم ادخلي إلى youtube.com وسجّلي الدخول بنفس حسابك.</li>
<li>من متجر إضافات Chrome ثبّتي إضافة موثوقة لتصدير Cookies بصيغة Netscape مثل "Get cookies.txt LOCALLY".</li>
<li>وأنتِ داخل youtube.com، استخدمي الإضافة لتصدير Cookies الخاصة بالموقع إلى ملف cookies.txt.</li>
<li>ارجعي إلى PureVideo وأرفقي الملف أدناه ثم أعيدي المحاولة.</li>
</ol>
<p>ملف Cookies سرّي ويمنح وصولًا إلى جلستك. لا ترسليه لأي شخص ولا ترفعيه إلى GitHub. استخدمي إضافة موثوقة فقط، واحذفي الملف بعد الاستخدام، وسجّلي الخروج من جلسة المتصفح إذا لم تعودي بحاجة إليها. قد يظل YouTube رافضًا لبعض الروابط حتى مع Cookies صالحة.</p>
</details>
<label>ملف Cookies بصيغة Netscape (اختياري)</label><input id="cookiesFile" type="file" accept=".txt,text/plain">
</section>
<div id="status">جاهز. اختاري ملفًا أو أدخلي رابطًا.</div>
<p class="note">تتم المعالجة على جلسة Google Colab؛ قد تتوقف عند انتهاء الجلسة. جودة الفصل تعتمد على التسجيل والنموذج.</p>
</main>
<script>
function tab(id){document.querySelectorAll('.panel').forEach(x=>x.classList.remove('active'));document.getElementById(id).classList.add('active')}
function status(t){document.getElementById('status').textContent=t}
async function send(url,body,button){button.disabled=true;status('جارٍ رفع الملف وتجهيز المعالجة...');try{
const r=await fetch(url,{method:'POST',body});if(!r.ok){let m=await r.text();throw new Error(m)}
status('اكتملت المعالجة. جارٍ تنزيل الملف...');const blob=await r.blob();const a=document.createElement('a');a.href=URL.createObjectURL(blob);a.download=r.headers.get('content-disposition')?.match(/filename="?([^";]+)"?/)?.[1]||'PureVideo_output.mp4';a.click();URL.revokeObjectURL(a.href);status('تم تنزيل الملف الناتج.')}
catch(e){status('تعذرت العملية: '+e.message)}finally{button.disabled=false}}
function uploadFile(){const f=document.getElementById('media').files[0];if(!f){status('اختاري ملفًا أولاً');return}const d=new FormData();d.append('file',f);send('/api/process/upload',d,document.getElementById('uploadBtn'))}
function processUrl(){const u=document.getElementById('mediaUrl').value.trim();if(!u){status('الصقي رابطًا أولاً');return}const d=new FormData();d.append('url',u);const cookies=document.getElementById('cookiesFile').files[0];if(cookies)d.append('cookies',cookies);send('/api/process/url',d,document.getElementById('urlBtn'))}
</script></body></html>"""

def run(command: list[str], timeout: Optional[int] = None) -> subprocess.CompletedProcess:
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, timeout=timeout)
    if result.returncode != 0:
        raise RuntimeError((result.stdout or "فشل تنفيذ أمر المعالجة")[-5000:])
    return result

def clean_name(name: str) -> str:
    name = Path(name or "media").name
    return "".join(c for c in name if c.isalnum() or c in "._- ")[:120] or "media"

def separate_media(source: Path, work: Path) -> Path:
    # Demucs separates the vocal stem; this is not perfect preservation of every
    # environmental sound and cannot guarantee removal of 100% of the music.
    stem_dir = work / "separated"
    run(["python", "-m", "demucs", "-n", "htdemucs", "--two-stems=vocals",
         "-o", str(stem_dir), str(source)], timeout=60 * 60)
    vocal = stem_dir / "htdemucs" / source.stem / "vocals.wav"
    if not vocal.exists() or vocal.stat().st_size == 0:
        raise RuntimeError("لم يُنتج نموذج الفصل مسار الكلام.")
    return vocal

def is_video(path: Path) -> bool:
    probe = run(["ffprobe", "-v", "error", "-select_streams", "v:0",
                 "-show_entries", "stream=codec_type", "-of", "csv=p=0", str(path)])
    return bool(probe.stdout.strip())

def process_file(source: Path, original_name: str, work: Path) -> Path:
    vocal = separate_media(source, work)
    output = work / ("PureVideo_" + clean_name(Path(original_name).stem) +
                     (".mp4" if is_video(source) else ".mp3"))
    if is_video(source):
        # Copy video without re-encoding; replace audio with the separated vocal stem.
        run(["ffmpeg", "-y", "-i", str(source), "-i", str(vocal),
             "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
             "-c:a", "aac", "-b:a", "192k", "-shortest", "-movflags", "+faststart",
             str(output)], timeout=60 * 60)
    else:
        run(["ffmpeg", "-y", "-i", str(vocal), "-vn", "-c:a", "libmp3lame",
             "-b:a", "192k", str(output)], timeout=60 * 60)
    if not output.exists() or output.stat().st_size == 0:
        raise RuntimeError("لم يتم إنشاء ملف ناتج.")
    return output

def response_for(source: Path, original_name: str, work: Path):
    try:
        output = process_file(source, original_name, work)
    except Exception as exc:
        shutil.rmtree(work, ignore_errors=True)
        raise HTTPException(status_code=500, detail=str(exc)[-5000:])
    return FileResponse(
        output,
        media_type="video/mp4" if output.suffix == ".mp4" else "audio/mpeg",
        filename=output.name,
        background=BackgroundTask(shutil.rmtree, work, ignore_errors=True),
    )

@app.get("/", response_class=HTMLResponse)
def home():
    return PAGE

@app.get("/api/status")
def status():
    return {"ok": True, "service": "PureVideo", "engine": "Demucs htdemucs"}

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
async def process_url(url: str = Form(...), cookies: UploadFile | None = File(None)):
    if not url.startswith(("https://", "http://")):
        raise HTTPException(status_code=400, detail="الرابط غير صالح.")
    work = Path(tempfile.mkdtemp(prefix="purevideo_"))
    template = str(work / "download.%(ext)s")
    try:
        command = ["yt-dlp", "--no-playlist", "--max-filesize", f"{MAX_UPLOAD_MB}M",
                   "--js-runtimes", "deno", "-f", "bv*+ba/b",
                   "--merge-output-format", "mp4", "-o", template]
        if cookies is not None:
            cookie_path = work / "youtube_cookies.txt"
            cookie_size = 0
            with cookie_path.open("wb") as cookie_out:
                while chunk := await cookies.read(64 * 1024):
                    cookie_size += len(chunk)
                    if cookie_size > 5 * 1024 * 1024:
                        raise RuntimeError("ملف Cookies أكبر من الحد المسموح (5 MB).")
                    cookie_out.write(chunk)
            await cookies.close()
            if cookie_size == 0:
                raise RuntimeError("ملف Cookies فارغ.")
            cookie_text = cookie_path.read_text(encoding="utf-8", errors="ignore")
            if "youtube.com" not in cookie_text.lower() or not any(
                line.strip() and not line.lstrip().startswith("#")
                for line in cookie_text.splitlines()
            ):
                raise RuntimeError("ملف Cookies لا يبدو بصيغة Netscape أو لا يحتوي Cookies خاصة بـ YouTube. صدّريه من جلسة youtube.com المسجّلة الدخول.")
            command.extend(["--cookies", str(cookie_path)])
        command.append(url)
        run(command, timeout=60 * 30)
        candidates = [p for p in work.iterdir() if p.name.startswith("download.")]
        if not candidates:
            raise RuntimeError("لم يتم العثور على ملف قابل للتنزيل من هذا الرابط.")
        source = candidates[0]
        return response_for(source, source.name, work)
    except HTTPException:
        raise
    except Exception as exc:
        shutil.rmtree(work, ignore_errors=True)
        raise HTTPException(status_code=400, detail=str(exc)[-4000:])

def start_server(port: int = 8000):
    config = uvicorn.Config(app, host="0.0.0.0", port=port, log_level="info")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    return thread
