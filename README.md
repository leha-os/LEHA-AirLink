<p align="center"><img src="docs/media/02-readme-hero-banner.png" alt="LEHA AirLink" width="100%"></p>

<p align="center">
  <img alt="Version v1.4.2" src="https://img.shields.io/badge/version-v1.4.2-2563eb?style=for-the-badge">
  <img alt="Windows and Android" src="https://img.shields.io/badge/platform-Windows%20%7C%20Android-0f766e?style=for-the-badge">
  <img alt="License Apache-2.0" src="https://img.shields.io/badge/license-Apache--2.0-334155?style=for-the-badge">
  <a href="https://github.com/leha-os/LEHA-AirLink/releases/latest"><img alt="Latest release" src="https://img.shields.io/badge/download-Latest%20Release-7c3aed?style=for-the-badge"></a>
</p>

<p align="center">
  <img src="assets/leha_airlink.png" alt="LEHA AirLink Logo" width="108" />
</p>

<h1 align="center">LEHA AirLink</h1>

<p align="center">
  <b>Instant Cross-Platform Wireless Transfer, Two-Way Browser Dropzones &amp; Touch Beam Suite</b><br/>
  by LEHA · Version <b>v1.4.2</b> · License: <b>Apache-2.0</b>
</p>

---

## Core Features

<p align="center"><img src="docs/media/03-bento-core-features.png" alt="LEHA AirLink core features" width="100%"></p>

Fast, secure file transfer, screen mirroring, remote desktop and multi-device sync for Windows and Android.

## Private Share & Dropzone

<p align="center"><img src="docs/media/04-private-share-and-dropzone.png" alt="LEHA AirLink private share and browser dropzone" width="100%"></p>

Share files with private links and receive files through a two-way browser dropzone — no app required for guests.

## Touch Beam & Ecosystem

<p align="center"><img src="docs/media/05-touch-beam-and-ecosystem.png" alt="LEHA AirLink Touch Beam and ecosystem" width="100%"></p>

Bring devices together with Touch Beam and keep Windows and Android in sync across the LEHA ecosystem.

## Key Features

- **Instant Samsung Quick Share-Style Workflow (Windows & Android):**
  - **Windows:** Runs as a lightweight `--onedir` desktop daemon with a native Win32 system tray icon (no cold-extraction lag, no PowerShell toast overhead), single-instance wake-up in milliseconds, and native Explorer right-click sharing (`Send with LEHA AirLink`).
  - **Android:** Upgraded System Share Sheet (`ShareReceiverActivity`) lets you tap nearby PCs/Android devices or generate a direct browser QR link without waiting for the main UI, plus a **Quick Settings Tile** (`LEHA Quick Share`).
- **Two-Way Instant Browser Links (No App Required for Recipients/Senders):**
  - **Receive Dropzone (`/r/<slug>`):** Generate a high-speed upload portal and QR code in 1 click (over LAN or public HTTPS Cloudflare tunnel). Anyone on Windows, macOS, Android, or iOS can upload large videos or files straight into your Downloads/Gallery with live MB/s progress, optional PIN, and expiration.
  - **Instant Send Link (`/s/<slug>`):** Share single files, multi-file sets, or entire folders (zero-copy local streaming and uncompressed `ZIP_STORED` bundling) with HTTP Range resume support.
- **Head-to-Head Touch Beam (Android):**
  - Bring the top edges of two LEHA AirLink Android phones together to fuse NFC ReaderMode, close-range BLE RSSI (`>= -48 dBm`), and top-bezel proximity/accelerometer sensors with a 60 fps luminous top-edge plasma aura, shockwave ripple, and synchronized haptics.
- **Full Wireless Workspace:** High-speed LAN/P2P transfers, remote PC/Android storage browser, FlowChat, clipboard sync, screen mirroring, and wireless display extension.

## Run from Source

### Desktop (Windows / macOS / Linux)
```bash
pip install pillow pywebview bleak
python main.py
```

Optional CLI flags:
- `python main.py --minimized` — Start silently in the system tray.
- `python main.py --share <path1> [path2 ...]` — Forward files/folders to the running instance.
- `python main.py --dropzone` — Open directly into Receive Dropzone creation.
- `python main.py --quick-link` — Open directly into Instant Send Link creation.

## Build Packages

### Windows (`--onedir` + Inno Setup Installer)
```bat
BUILD_WINDOWS_EXE.bat
"C:\Program Files (x86)\Inno Setup 6\ISCC.exe" installer\leha_airlink.iss
```
Outputs:
- `dist\LEHA_AirLink\LEHA_AirLink.exe`
- `dist_setup\LEHA_AirLink_Setup.exe`

### Android APK
```bash
cd android_app
gradle assembleDebug
```
Output:
- `android_app/app/build/outputs/apk/debug/app-debug.apk`

## License

Copyright © 2026 Le Ha. Licensed under the **Apache License 2.0** — see [LICENSE](LICENSE).
