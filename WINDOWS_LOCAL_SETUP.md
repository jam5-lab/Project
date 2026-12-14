# PureVideo for Windows — local Python launch

This launcher runs the existing FastAPI + Demucs application with the Python environment already installed on the PC. It does not package Python, PyTorch, or Demucs into a large PyInstaller folder.

## Start

1. Keep the repository folders together, including `colab/purevideo_colab.py` and `colab/web/index.html`.
2. Make sure the Python environment contains: `fastapi`, `uvicorn[standard]`, `python-multipart`, `numpy`, `demucs`, `torch`, `torchaudio`, and `yt-dlp`.
3. Make sure `ffmpeg` and `ffprobe` are available on Windows PATH.
4. Double-click `run_purevideo_windows.bat`.

The launcher checks the project-local `.venv` first, then `%USERPROFILE%\Desktop\PureVideo\.venv`. It adds that environment's Scripts folder to PATH so command-line tools installed by pip can be found.

## Local processing and links

- The app binds to `127.0.0.1`; it is intended to stay on the local PC.
- Local file processing uses the installed Python packages and FFmpeg.
- Public-link inspection/download additionally requires `yt-dlp`; some sites may also require Deno.
- Keep the console window open while using the app. Close it with Ctrl+C when finished.

## Important

This launcher does not install dependencies automatically and does not change the Demucs `htdemucs` model or its accuracy settings. The first successful run should be tested with a short local media file before using long videos.
