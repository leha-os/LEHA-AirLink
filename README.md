<p align="center">
  <img src="assets/leha_airlink.png" alt="LEHA AirLink Logo" width="108" />
</p>

<h1 align="center">LEHA AirLink</h1>

<p align="center">
  <b>Instant Cross-Platform Wireless Transfer, Two-Way Browser Dropzones &amp; Touch Beam Suite</b><br/>
  by LEHA · Version <b>v1.4.0</b> · License: <b>Apache-2.0</b>
</p>

---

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
