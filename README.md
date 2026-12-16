# LEHA AirLink v1.0.0

A multi-device connection and sync system (Windows laptop, Android phone, Android tablet) running side by side on the same local network or remotely through an HTTPS tunnel.

- **Author:** `LEHA`
- **Version:** `1.0.0`
- **License:** `MIT License` (`Copyright (c) 2026 LEHA`)

## Key Features

- **Multi-device mesh sync (3+ devices at once):** Automatically syncs the device list (PC, phone, tablet), two-way clipboard, and direct file transfer between every device.
- **Offline file delivery (Store-and-Forward):** Send files straight to a device that is powered off or offline; as soon as the target device comes back, the files download automatically into the gallery/receive folder with a system notification.
- **Remote PC and full Android control:**
  - Low-latency MJPEG stream with the real mouse cursor (Win32 BitBlt), 4 quality levels (`Ultra Smooth`, `Balanced`, `HD Sharp`, `Ultra Sharp`), multi-monitor, 400% zoom, direct touch/virtual mouse/drag select, Vietnamese keyboard, in-session chat and file sending.
  - Direct control between phone and tablet over WiFi (`MediaProjection` + `AccessibilityService`) and 60fps mirroring on PC (`scrcpy`/`ADB`).
- **Extend Screen:** Dedicated landscape full-screen mode for tablets (Tab S9/Z Fold) combined with Windows display mode switching (`Extend`/`Clone`) and a Virtual Display Driver installer (`Install_Virtual_Display.bat`).
- **Wake-on-LAN (WOL):** Saves the PC MAC address to power it on remotely from a tablet or phone.

## Deployment

- **Windows:** Run `Setup_Windows_Share.vbs`, then open `LEHA AirLink` (or `LEHA_AirLink_Admin.vbs` when controlling windows that run as Administrator). Build the `.exe` with `BUILD_WINDOWS_EXE.bat`.
- **Android (Phone & Tablet):** Open `android_app/` in Android Studio or run `.github/workflows/build-release.yml` to produce `LEHA_AirLink_v1.0.0.apk`.

---

Personal project by Le Ha
