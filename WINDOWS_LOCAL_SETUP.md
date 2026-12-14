# PureVideo Windows — Local Dependencies Edition

## Included
- Small PureVideo.exe launcher.
- PureVideo application source and web interface.
- No bundled FFmpeg, FFprobe, Python, PyTorch, Demucs, yt-dlp, or Deno binaries.

## Required on the PC
- Python with: fastapi, uvicorn[standard], python-multipart, numpy, demucs, torch, torchaudio.
- FFmpeg and FFprobe available on Windows PATH.
- Optional for public links: yt-dlp and Deno available on PATH.

## Start
1. Extract the complete ZIP to a normal folder.
2. Double-click PureVideo.exe.
3. Keep the console window open while using PureVideo.
4. The browser opens at http://127.0.0.1:8000.
5. Press Ctrl+C in the console to stop the app.

The launcher checks the project .venv\Scripts\python.exe first, then %USERPROFILE%\Desktop\PureVideo\.venv\Scripts\python.exe, then Python on PATH. It checks the required Python imports and FFmpeg tools before starting.

## Privacy and operation
- Local files are processed on this PC through 127.0.0.1.
- Local files are not uploaded to a cloud service.
- Public links require internet access for source download; separation is still performed locally.
- The original file is not deleted.
- The launcher does not install or replace dependencies.

## Limitations
- Model: Demucs htdemucs.
- CUDA is used when PyTorch detects it; otherwise CPU is used.
- Separation quality depends on the source recording; complete removal of every trace of music is not guaranteed.
- DRM/login-protected sources are not bypassed.
