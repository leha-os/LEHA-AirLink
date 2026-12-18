# Changelog

All notable changes to **LEHA AirLink** are documented in this file.

## [1.3.0] - 2026-12-18

### Added
- **Serverless Android-to-Android P2P Mesh (`PhoneFileServer.kt`, `LanBridgeClient.kt`):** Every Android client now auto-starts an embedded P2P node on launch (`TCP 53413` + `UDP 53410` broadcaster & listener) so phones and tablets (e.g., Galaxy Z Fold 7 and Galaxy Tab S9) automatically discover, pair, transfer files directly to MediaStore Gallery, browse/edit each other's storage, and remote-control each other with zero PC required.
- **Direct Android-to-Android QR Pairing & Active WiFi Subnet Scan (`AppInfoDialog.kt`, `MainActivity.kt`):** Added ZXing-powered `leha-peer://` QR code generation on Android, mutual peer handshake (`/api/peer/hello`), active `/24` subnet scanning on port `53413`, and manual Android IP pairing.
- **Serverless Direct Flow Chat (`LocalFlowStore.kt`, `FlowChatTab.kt`):** Flow Chat now operates seamlessly in hybrid mode—syncing 3-way through the PC Hub when online and automatically falling back to direct peer-to-peer Android Flow synchronization (text, links, images, and files) when no laptop is connected.
- **Professional Android App Info, Live Diagnostics & MIT License (`AppInfoDialog.kt`):** Added top-bar Info button and Tab 4 device profile displaying brand lockup, version `1.3.0 (Build 5)`, author (`LEHA`), package/protocol specs, editable device name, local WiFi IP, live P2P/UDP/storage/accessibility health checks, and full MIT License text.

### Fixed
- Automatically selects an online Android peer in `Truyền tệp` and `Duyệt tệp` when the laptop is offline, eliminating dead-end PC-disconnected prompts during direct phone-tablet sessions.

## [1.2.0] - 2026-12-16

### Added
- **Unified 3-Device Flow Chat (`leha_airlink/flow_chat.py`, `FlowChatTab.kt`):** Persistent multi-device timeline synchronized across Windows PCs, Android smartphones, and tablets with text messages, clickable links, inline image thumbnails, file attachments, 1-tap Gallery saving, and message deletion.
- **Full Two-Way File Manager CRUD (`leha_airlink/fs_explorer.py`, `PhoneFileServer.kt`, `FileBrowserTab.kt`):** Added `mkdir`, `rename`, `move` (cut/paste), `copy` (copy/paste), and `delete` operations across PC-to-Phone, Phone-to-PC, and direct Android-to-Android storage (port `53413`).
- **Windows Recycle Bin & Path Guard:** Deleting PC items from remote devices moves them safely to the Windows Recycle Bin (`SHFileOperationW` `FOF_ALLOWUNDO`) while strictly blocking operations on drive roots, home root, and critical Windows directories.
- **5-Tab Android Navigation (`MainActivity.kt`):** Clean white Material 3 bottom bar (`Flow`, `Truyền tệp`, `Duyệt tệp`, `Remote`, `Thiết bị`) with zero lavender tint and transparent active indicator.

## [1.1.1] - 2026-12-16

### Fixed
- **Edge/Chromium Extension & Auto-Sync Isolation (`leha_airlink/app.py`):** Hardened the standalone desktop app-window launcher with `--disable-extensions`, `--disable-component-extensions-with-background-pages`, `--disable-default-apps`, `--disable-sync`, `--disable-background-networking`, `--disable-component-update`, and `--disable-features=TranslateUI,msImplicitSignIn,msEdgeAccountConsistency,msEdgeFRE,msEdgeSidebarV2,msHubApps,EdgeDiscover,AutofillServerCommunication`.
- **Sterile Dedicated Runtime Profile:** Migrated the desktop UI shell to a clean isolated profile (`leha_airlink_isolated_ui`) pre-seeded with a `First Run` sentinel and hardened `Default/Preferences` (`signin.allowed=false`, `sync.suppress_start=true`, `browser.has_seen_welcome_page=true`) while purging any cached `Extensions/` artifacts on startup to prevent Edge from opening extension welcome tabs or syncing cloud add-ons.

## [1.1.0] - 2026-12-16

### Added
- **Multi-Device Mesh Registry (`leha_airlink/mesh.py`):** Persistent 3+ device synchronization across Windows PCs, Android phones, and Android tablets with live Online/Offline state tracking.
- **Store-and-Forward Offline Queue:** Persistent outbox on both Windows (`OfflineQueueManager`) and Android (`OfflineOutboxManager`) that automatically delivers queued files upon device reconnection with native OS notifications.
- **Extended Second Screen (`ExtendScreenActivity.kt`, `leha_airlink/extend_display.py`):** Borderless landscape secondary monitor client for tablets/foldables with Windows `DisplaySwitch` controls and `Install_Virtual_Display.bat`.
- **Zero-Cable Cross-Android Remote Control:** `MediaProjection` screen casting (`AndroidScreenCaster.kt`) and `AccessibilityService` touch/swipe/navigation injection (`LehaRemoteAccessibilityService.kt`).
- **Low-Latency MJPEG Remote Desktop (`leha_airlink/remote_stream.py`, `RemoteDesktopScreen.kt`):** Win32 GDI `BitBlt` capture with real hardware cursor overlay, 4 quality presets, multi-monitor switching, pinch-to-zoom up to 400%, in-session chat, and UAC Admin elevation (`LEHA_AirLink_Admin.vbs`).
- **Wake-on-LAN (WOL):** Automatic MAC resolution and UDP Magic Packet waking from both Android and Windows clients.

### Changed
- Upgraded visual palette across Desktop, Mobile Web, Android APK, and brand assets to Deep Emerald (`#0F766E`) on neutral light surfaces (`#F2F5F4`/`#FFFFFF`), removing all legacy lavender surfaces and emojis.
- Increased TCP/HTTP streaming throughput to 1 MB desktop chunks with `TCP_NODELAY` + 4 MB kernel buffers and 512 KB x 3 concurrent Android streams with automatic `MediaStore` Gallery saving.
- Repackaged release archive as a flat single-layer root compatible with direct GitHub repository import.

### Fixed
- Resolved 26 Kotlin compilation errors caused by outer labeled `return@` statements inside non-inline Compose gesture and SAM lambdas (`RemoteDesktopScreen.kt`, `ExtendScreenActivity.kt`, `PeerAndroidRemoteDialog.kt`, `AndroidScreenCaster.kt`).
- Replaced `mutableStateSetOf` in `MainActivity.kt` with `HashSet<String>()` for Compose BOM `2024.06.00` compatibility.
- Hardened `.github/workflows/build-release.yml` with explicit Android SDK 34 provisioning and license acceptance.
- Isolated Win32 `WM_SETICON` window binding by process PID and executable name to prevent icon bleed into Vivaldi and third-party browsers.
- Replaced legacy Windows folder tree picker with native Win32 COM `IFileOpenDialog` (`FOS_PICKFOLDERS`).

## [1.0.0] - 2026-12-16
- Initial release with LAN TCP file transfer, zero-install QR mobile bridge, two-way remote file explorer, and LAN/E2EE chat.
