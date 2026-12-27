@echo off
setlocal
cd /d "%~dp0"
echo ============================================================
echo   LEHA AirLink v1.4.2 - Fast Native Windows Builder (onedir)
echo ============================================================
echo.

where py >nul 2>nul
if %errorlevel%==0 (
    set PYCMD=py -3
) else (
    set PYCMD=python
)

%PYCMD% -m pip install --upgrade pyinstaller pillow pywebview bleak
if %errorlevel% neq 0 (
    echo [ERROR] Failed to install build dependencies. Verify Python 3.9+ and network access.
    pause
    exit /b 1
)

%PYCMD% -m PyInstaller --noconfirm --clean --onedir --noconsole ^
  --name "LEHA_AirLink" ^
  --icon "assets\leha_airlink.ico" ^
  --version-file "version_info.txt" ^
  --collect-submodules leha_airlink ^
  --collect-all webview ^
  --collect-all bleak ^
  --add-data "web;web" ^
  --add-data "assets;assets" ^
  main.py

if %errorlevel%==0 (
    echo.
    echo [SUCCESS] Fast instant-start bundle: dist\LEHA_AirLink\LEHA_AirLink.exe
) else (
    echo.
    echo [ERROR] PyInstaller build failed.
)
pause
