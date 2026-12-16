@echo off
setlocal
cd /d "%~dp0"
echo [LEHA AirLink Android] Building APK...

if exist gradlew.bat (
    call gradlew.bat assembleDebug
) else (
    where gradle >nul 2>nul
    if %errorlevel% neq 0 (
        echo.
        echo Gradle / Android SDK is not installed on this machine.
        echo Option 1: Open this android_app folder in Android Studio -> Build -> Build APK.
        echo Option 2: Push to a private GitHub repo to auto-build via .github/workflows/build-apk.yml.
        echo.
        pause
        exit /b 1
    )
    gradle assembleDebug
)

if exist app\build\outputs\apk\debug\app-debug.apk (
    copy /Y app\build\outputs\apk\debug\app-debug.apk ..\assets\LEHA_AirLink_v1.0.0.apk >nul
    echo.
    echo [SUCCESS] APK ready at: assets\LEHA_AirLink_v1.0.0.apk
)
pause
