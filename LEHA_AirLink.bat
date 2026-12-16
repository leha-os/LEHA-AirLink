@echo off
setlocal
cd /d "%~dp0"
title LEHA AirLink v1.0.0

where pythonw >nul 2>nul
if %errorlevel%==0 (
    start "" pythonw "%~dp0main.py"
    exit /b 0
)

where pyw >nul 2>nul
if %errorlevel%==0 (
    start "" pyw -3 "%~dp0main.py"
    exit /b 0
)

where python >nul 2>nul
if %errorlevel%==0 (
    python "%~dp0main.py"
    exit /b 0
)

where py >nul 2>nul
if %errorlevel%==0 (
    py -3 "%~dp0main.py"
    exit /b 0
)

echo.
echo [LEHA AirLink] Python 3.9+ is required to run this application.
echo Download Python at: https://www.python.org/downloads/
echo Enable "Add Python to PATH" during installation.
echo.
pause
exit /b 1
