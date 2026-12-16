@echo off
setlocal
cd /d "%~dp0"
echo [LEHA AirLink] Building standalone Windows executable with brand icon...

where py >nul 2>nul
if %errorlevel%==0 (
    set PYCMD=py -3
) else (
    set PYCMD=python
)

%PYCMD% -m pip install --upgrade pyinstaller
if %errorlevel% neq 0 (
    echo Failed to install PyInstaller.
    pause
    exit /b 1
)

%PYCMD% -m PyInstaller --noconfirm --onefile --noconsole --name "LEHA_AirLink" --icon "assets\leha_airlink.ico" --add-data "web;web" --add-data "assets;assets" main.py
if %errorlevel%==0 (
    echo.
    echo Build complete: dist\LEHA_AirLink.exe
) else (
    echo Build failed.
)
pause
