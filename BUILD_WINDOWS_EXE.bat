@echo off
setlocal
cd /d "%~dp0"
echo ============================================================
echo   LEHA AirLink v1.1.0 - Standalone Windows Executable Builder
echo ============================================================
echo.

where py >nul 2>nul
if %errorlevel%==0 (
    set PYCMD=py -3
) else (
    set PYCMD=python
)

%PYCMD% -m pip install --upgrade pyinstaller pillow
if %errorlevel% neq 0 (
    echo [ERROR] Failed to install PyInstaller. Verify Python 3.9+ and network access.
    pause
    exit /b 1
)

%PYCMD% -m PyInstaller --noconfirm --clean --onefile --noconsole ^
  --name "LEHA_AirLink" ^
  --icon "assets\leha_airlink.ico" ^
  --collect-submodules leha_airlink ^
  --add-data "web;web" ^
  --add-data "assets;assets" ^
  main.py

if %errorlevel%==0 (
    echo.
    echo [SUCCESS] Build output: dist\LEHA_AirLink.exe
) else (
    echo.
    echo [ERROR] PyInstaller build failed.
)
pause
