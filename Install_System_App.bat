@echo off
setlocal
cd /d "%~dp0"
title LEHA AirLink v1.0.0 - System Integration Installer

echo ========================================================
echo   LEHA AirLink v1.0.0 - Windows System Integration
echo ========================================================
echo.

if exist "dist\LEHA_AirLink.exe" (
    set "TARGET_DIR=%LOCALAPPDATA%\LEHA_AirLink"
    if not exist "%TARGET_DIR%" mkdir "%TARGET_DIR%"
    copy /Y "dist\LEHA_AirLink.exe" "%TARGET_DIR%\LEHA_AirLink.exe" >nul
    echo [1/2] Installed binary to %TARGET_DIR%\LEHA_AirLink.exe
    "%TARGET_DIR%\LEHA_AirLink.exe" --install-system
    echo [2/2] Registered Start Menu, Startup background service, Right-click Share, and SendTo.
    echo.
    start "" "%TARGET_DIR%\LEHA_AirLink.exe"
    echo Done! LEHA AirLink is now active as a Windows system-integrated app.
    pause
    exit /b 0
)

if exist "LEHA_AirLink.exe" (
    set "TARGET_DIR=%LOCALAPPDATA%\LEHA_AirLink"
    if not exist "%TARGET_DIR%" mkdir "%TARGET_DIR%"
    copy /Y "LEHA_AirLink.exe" "%TARGET_DIR%\LEHA_AirLink.exe" >nul
    "%TARGET_DIR%\LEHA_AirLink.exe" --install-system
    start "" "%TARGET_DIR%\LEHA_AirLink.exe"
    echo Done! LEHA AirLink.exe installed to %TARGET_DIR% and registered in Share/SendTo/Startup.
    pause
    exit /b 0
)

echo [Info] Standalone .exe not built yet - registering current folder with Windows Share & Startup...
wscript.exe "%~dp0Setup_Windows_Share.vbs"
where py >nul 2>nul
if %errorlevel%==0 (
    py -3 "%~dp0main.py" --install-system
) else (
    python "%~dp0main.py" --install-system
)
echo.
echo Tip: Run build_exe.bat to compile a standalone LEHA_AirLink.exe, then re-run this script.
pause
