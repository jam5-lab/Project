@echo off
setlocal
cd /d "%~dp0"

REM Prefer the project-local environment, then the setup folder created earlier.
set "PV_PYTHON=%~dp0.venv\Scripts\python.exe"
if not exist "%PV_PYTHON%" set "PV_PYTHON=%USERPROFILE%\Desktop\PureVideo\.venv\Scripts\python.exe"

if not exist "%PV_PYTHON%" (
  echo [ERROR] Python virtual environment was not found.
  echo Expected one of:
  echo   %~dp0.venv
  echo   %USERPROFILE%\Desktop\PureVideo\.venv
  echo.
  echo Create the environment and install the PureVideo dependencies first.
  pause
  exit /b 1
)

for %%D in ("%PV_PYTHON%") do set "PV_SCRIPTS=%%~dpD"
set "PATH=%PV_SCRIPTS%;%PATH%"

echo Checking PureVideo dependencies...
"%PV_PYTHON%" -c "import fastapi, uvicorn, multipart, demucs, torch, torchaudio, numpy" >nul 2>&1
if errorlevel 1 (
  echo [ERROR] One or more Python packages are missing in:
  echo %PV_PYTHON%
  echo Install the dependencies in this environment, then run this file again.
  pause
  exit /b 1
)

where ffmpeg >nul 2>&1
if errorlevel 1 (
  echo [ERROR] FFmpeg was not found in Windows PATH.
  echo Install FFmpeg or add its bin folder to PATH.
  pause
  exit /b 1
)
where ffprobe >nul 2>&1
if errorlevel 1 (
  echo [ERROR] FFprobe was not found in Windows PATH.
  echo Install FFmpeg including FFprobe or add its bin folder to PATH.
  pause
  exit /b 1
)

where yt-dlp >nul 2>&1
if errorlevel 1 (
  echo [WARNING] yt-dlp was not found. Local-file processing can still work,
  echo but public-link inspection and downloads will not.
)
where deno >nul 2>&1
if errorlevel 1 (
  echo [WARNING] Deno was not found. Some public video sites may not work.
)

if not exist "%~dp0colab\purevideo_colab.py" (
  echo [ERROR] Application file colab\purevideo_colab.py is missing.
  pause
  exit /b 1
)
if not exist "%~dp0colab\web\index.html" (
  echo [ERROR] Web interface colab\web\index.html is missing.
  pause
  exit /b 1
)

echo.
echo Starting PureVideo locally...
echo The app will open at http://127.0.0.1:8000
echo Keep this window open while using PureVideo.
echo Press Ctrl+C here to stop the app.
echo.
"%PV_PYTHON%" "%~dp0colab\purevideo_colab.py"
if errorlevel 1 (
  echo.
  echo [ERROR] PureVideo stopped with an error.
  pause
)
endlocal
