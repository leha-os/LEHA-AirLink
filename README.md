# LEHA AirLink

**Version:** `1.3.0` | **License:** MIT (`Copyright (c) 2026 LEHA`)

LEHA AirLink is a multi-device local-network synchronization, file transfer, remote desktop, and extended display suite built for Windows desktops and Android phones/tablets.

---

## Core Capabilities

- **Serverless Android-to-Android P2P Mode (Zero Laptop Required):** Automatic background P2P node (`TCP 53413` + `UDP 53410` Tx/Rx), local `LocalFlowStore` direct Flow Chat sync, active `/24` WiFi subnet scanning, `leha-peer://` Android-to-Android QR pairing, and direct MediaStore Gallery receiving between phones and tablets even when no PC is present.
- **Android App Info & Live Diagnostics (`AppInfoDialog.kt`):** Dedicated About/License modal with owner metadata (`LEHA`), full MIT License viewer, editable device name, live WiFi IP, and real-time service/permission health indicators.
- **Unified 3-Device Flow Chat (`leha_airlink/flow_chat.py`, `FlowChatTab.kt`):** Persistent cross-device timeline synchronizing text, clickable URLs, inline image previews, and downloadable files across PC, phone, and tablet simultaneously.
- **Full Two-Way File Manager CRUD:** Create folders, rename, cut/move, copy/paste, upload, download, and delete (with Windows Recycle Bin support and system-path protection) across PC, phone, and tablet storage.
- **3+ Device Mesh Synchronization:** Simultaneous discovery and stateful synchronization across Windows PCs, Android smartphones, and tablets (`UDP 53410`, `TCP 53411`, `HTTP 53412/53413`).
- **High-Throughput Streaming Transfers:** 1 MB TCP streaming frames with `TCP_NODELAY` and 4 MB socket buffers on desktop; 512 KB buffers with 3x concurrent pipelines on Android, auto-saving incoming media directly into the system Gallery via `MediaStore`.
- **Store-and-Forward Offline Delivery:** Queue files to offline peers from either desktop or Android; pending payloads are automatically delivered and surfaced via native notifications the moment the target comes online.
- **Low-Latency Remote Desktop & Cross-Device Control:**
  - Win32 GDI `BitBlt` capture with native hardware cursor compositing over persistent MJPEG streaming (`fast`, `balanced`, `hd`, `ultra` presets), multi-monitor switching, 400% pinch-zoom, direct touch/trackpad/drag modes, Unicode keyboard injection, in-session chat, and optional UAC Administrator elevation (`LEHA_AirLink_Admin.vbs`).
  - Zero-cable Android-to-Android and PC-to-Android screen casting via `MediaProjection` + `AccessibilityService`, plus 60fps `scrcpy`/`ADB` USB & Wireless Debugging control.
- **Extended Second Display:** Dedicated borderless landscape secondary monitor mode (`ExtendScreenActivity`) for tablets and foldables, paired with Windows `DisplaySwitch` topology controls and Virtual Display Driver setup helper (`Install_Virtual_Display.bat`).
- **Wake-on-LAN & Remote HTTPS Tunnel:** Automatic MAC capture with 102-byte IEEE 802.3 Magic Packet broadcasting (UDP ports `7`/`9`) and 1-click encrypted HTTPS tunneling for cross-network access.

---

## Architecture & Network Ports

| Service | Protocol/Port | Purpose |
| :--- | :--- | :--- |
| LAN Discovery & Mesh Beacons | `UDP 53410` | Peer presence, MAC exchange, LAN group chat |
| PC-to-PC Stream Engine | `TCP 53411` | Chunked file/folder transfer, direct chat, offline delivery |
| Mobile Bridge & Remote Stream | `TCP 53412` | QR portal, MJPEG desktop stream, PC explorer, offline inbox |
| Android Storage & Cast Agent | `TCP 53413` | 2-way Android storage server, direct P2P cast/input |
| Desktop UI Loopback Server | `TCP 53419` | Local web UI & SSE event bus (`127.0.0.1`) |
| Optional E2EE Relay Server | `TCP 53420` | Self-hosted AES-256-GCM relay (`relay_server.py`) |

---

## Quick Start

### Windows Desktop
1. Extract the archive directly into your target directory (flat 1-layer structure).
2. Run `Setup_Windows_Share.vbs` to register the Desktop shortcut, Explorer context menu, and Windows `SendTo` entry.
3. Launch `LEHA_AirLink.vbs` (or `LEHA_AirLink_Admin.vbs` for elevated Remote PC control over UAC/Admin windows).
4. Optional standalone binary: run `BUILD_WINDOWS_EXE.bat` to produce `dist/LEHA_AirLink.exe`.

### Android Client (Phone & Tablet)
- **GitHub Actions CI:** Push the extracted root directly to a repository and run **Build LEHA AirLink v1.3.0 (Windows EXE & Android APK)** under the **Actions** tab to download both `LEHA_AirLink.exe` and `LEHA_AirLink_v1.3.0.apk`.
- **Local Build:** Open `android_app/` in Android Studio (JDK 17, API 34) or run `android_app/build_apk.bat`.
