# Changelog

## [1.4.2] - 2026-12-28

### Added
- **Private Share Mode & Granular Time/Day Expiration (PC & Android):**
  - **Private Vault Lock Screen:** Private links hide filenames and file details until the recipient enters the passcode/PIN (supports custom PIN or automatic 6-digit PIN generation).
  - **Burn After Read / Download Quota:** Optional `1× Burn`, `3×`, `5×`, or `10×` download limits that automatically close the link once reached.
  - **Flexible Time & Day Limits:** Presets from `10m` to `30 Days`, custom numeric duration (`Minutes / Hours / Days`), and 1-click `+1 Day` extension on Desktop.
- **Silent Windows Auto-Start, Persistent Pairing & Auto-Download Notifications:**
  - Enabled `start_with_windows` + `start_minimized` by default and auto-synced Windows Registry `Run` entry so LEHA AirLink stays awake silently in the system tray after every reboot.
  - Persisted `mobile_bridge_token` in `settings.json` so paired phones never lose authorization across PC restarts.
  - Added `flow_auto_save_downloads` (default `true`) to automatically save incoming mobile Flow files directly into `Downloads/LEHA_AirLink/Flow`.
  - Added native Win32 system tray notifications + subtle chime + click-to-open-folder (`NIN_BALLOONUSERCLICK`) for all incoming mobile uploads, Flow files, PC transfers, and Dropzone deliveries even while minimized in the tray.

### Fixed
- Eliminated all stale `1.3.0` / `1.4.x` hardcoded version strings and `MIT` license text across Desktop HTML/JS/CSS, Windows scripts, Python modules, and Android; wired dynamic version binding from `/api/bootstrap`.

## [1.4.1] - 2026-12-28

### Added
- **Save / Download QR Card Everywhere:** Added 1-tap `Save QR` (saves branded 1024×1260 PNG card to `Pictures/LEHA AirLink` Gallery) on Android Quick Links, Share Sheet, and P2P Device tab, plus `Download QR` PNG export on Desktop Quick Share cards.
- **4-Layer Zero-Laptop Discovery (AirDrop / Samsung Quick Share Speed):** Embedded 6-byte IPv4+Port endpoint inside BLE Manufacturer Data (`0x4C48`) for instant `<300ms` phone-to-tablet connection on detection, added Android NSD/mDNS (`_leha-airlink._tcp.`), faster 1.0s UDP beacons, reactive `peersFlow` UI updates, and automatic `/24` LAN fallback sweep.
- **Real Interactive Head-to-Head Touch Beam Protocol:** Implemented two-way `/api/touch/offer`, `/api/touch/status`, and `/api/touch/progress` session workflow with full Accept / Decline interactive overlay, live synchronized MB/s progress bars on both phones, and direct TCP 53413 streaming (no premature auto-dismiss).
- **Flagship Luxury Web Share Portals & Batch Multi-File Dropzone:** Served official LEHA logo on Android (`/logo.png`), added image thumbnails + `Download All (.zip)` on Send Links, and upgraded Dropzones (PC & Android) with dedicated `Photos & Videos`, `All Files & Docs`, and `Upload Entire Folder` pickers, 3x parallel uploads, retry buttons, and query-parameter metadata fallback for restricted in-app browsers.

### Fixed
- Fixed squished vertical `Close` button and tab wrapping in `AndroidQuickLinkDialog.kt`.
- Fixed corrupted license constant identifier in `AppInfoDialog.kt` (clean `APACHE_LICENSE_TEXT`).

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
