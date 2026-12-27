# Changelog

## [1.4.0] - 2026-12-27

### Added
- **Instant Background Daemon & Native Win32 System Tray (`tray_win32.py`):** Switched Windows packaging from `--onefile` to instant-start `--onedir`, added hide-to-tray window persistence (`pywebview`), single-instance loopback wake-up (`POST /api/window/focus`), and pure-Win32 tray notifications with zero PowerShell subprocess spawning.
- **Two-Way Instant Browser Links — Receive Dropzones (`/r/<slug>`) & Send Links (`/s/<slug>`):**
  - Create 1-click Receive Dropzones with QR codes, optional PIN, expiration, and optional public HTTPS Cloudflare tunnel so external senders can upload large files directly to your Downloads/Gallery from any browser with live MB/s progress.
  - Create zero-copy Instant Send Links for single files, multiple files, or directories (streamed with uncompressed `ZIP_STORED` bundles and HTTP Range support).
  - Hosted natively on both Windows PC (`mobile_server.py`) and Android (`PhoneFileServer.kt`).
- **Samsung Quick Share-Inspired Android Share Sheet (`ShareReceiverActivity.kt`) & Quick Settings Tile (`QuickShareTileService.kt`):** Tap any nearby PC or Android peer directly from the Android System Share sheet, generate an Instant Send Link & QR in 1 tap, or toggle background reception from the Android Quick Settings shade.
- **Head-to-Head Phone Touch Beam (`ProximityTouchEngine.kt` & `HeadToHeadTouchOverlay.kt`):** Fuses NFC ReaderMode, ultra-close BLE RSSI (`>= -48 dBm`), top-bezel proximity/accelerometer detection, and `/api/touch/beam` P2P handshake to display an iPhone NameDrop-inspired luminous top-edge plasma aura, shockwave ripple, and progressive haptics before beaming files.

### Changed
- Standardized copyright (`Copyright © 2026 Le Ha`), branding (`by LEHA`), and license to **Apache License 2.0** across `LICENSE`, `pyproject.toml`, `version_info.txt`, Android metadata, and CI/CD workflows.
