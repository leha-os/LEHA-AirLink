"""Desktop application runtime coordinator, native Win32 icon binding, and window launcher."""

import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import webbrowser
from pathlib import Path
from typing import List, Optional

from . import __app_name__, __version__
from .api_server import LocalAPIServer
from .chat import ChatManager
from .config import ConfigManager
from .ble_nearby import BleNearbyScanner
from .discovery import PeerDiscovery
from .events import EventBus
from .extend_display import ExtendDisplayManager
from .flow_chat import FlowChatManager
from .fs_explorer import PCFileExplorer, PhoneExplorerHub
from .mesh import MeshDeviceRegistry, OfflineQueueManager
from .mobile_server import MobileBridgeServer
from .phone_mirror import PhoneMirrorManager
from .pro_tools import ClipboardSyncHub
from .tray_win32 import WindowsTrayController
from .tunnel import RemoteTunnelManager
from .transfer import TransferEngine
from .utils import open_folder_in_os, set_windows_startup

APP_USER_MODEL_ID = "LEHA.AirLink.Desktop.1"


def _set_process_app_id() -> None:
    """Register an explicit Windows AppUserModelID so the taskbar separates LEHA AirLink from browsers."""
    if os.name != "nt":
        return
    try:
        import ctypes

        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(APP_USER_MODEL_ID)
    except Exception:
        pass


BLOCKED_BROWSER_EXES = {"vivaldi.exe", "firefox.exe", "opera.exe", "brave.exe", "arc.exe", "waterfox.exe", "thorium.exe"}


def _get_process_image_name(pid: int) -> str:
    """Resolve the lowercase executable basename for a Windows PID."""
    if os.name != "nt" or pid <= 0:
        return ""
    try:
        from ctypes import wintypes

        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        kernel32 = ctypes.windll.kernel32
        hproc = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, wintypes.DWORD(pid))
        if not hproc:
            return ""
        try:
            buf = ctypes.create_unicode_buffer(1024)
            size = wintypes.DWORD(1024)
            if kernel32.QueryFullProcessImageNameW(hproc, 0, buf, ctypes.byref(size)):
                return os.path.basename(buf.value).lower()
        finally:
            kernel32.CloseHandle(hproc)
    except Exception:
        pass
    return ""


def _find_app_hwnds(
    title_keyword: str = "LEHA AirLink",
    allowed_pids: Optional[set] = None,
    allowed_exe_name: str = "",
) -> List[int]:
    """Enumerate visible top-level Win32 windows strictly owned by LEHA AirLink's dedicated window runtime."""
    if os.name != "nt":
        return []
    try:
        import ctypes
        from ctypes import wintypes

        user32 = ctypes.windll.user32
        hwnds: List[int] = []
        WNDENUMPROC = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
        target_exe = allowed_exe_name.lower().strip()

        def _cb(hwnd, _lparam):
            if not user32.IsWindowVisible(hwnd):
                return True
            length = user32.GetWindowTextLengthW(hwnd)
            if length <= 0:
                return True
            buf = ctypes.create_unicode_buffer(length + 1)
            user32.GetWindowTextW(hwnd, buf, length + 1)
            title = buf.value
            if not title.startswith(title_keyword):
                return True

            pid = wintypes.DWORD(0)
            user32.GetWindowThreadProcessId(ctypes.c_void_p(hwnd), ctypes.byref(pid))
            pid_int = int(pid.value)
            exe_name = _get_process_image_name(pid_int)

            # Hard exclusion: never modify Vivaldi or other third-party user browsers
            if exe_name in BLOCKED_BROWSER_EXES:
                return True
            if allowed_pids and pid_int not in allowed_pids:
                if not target_exe or exe_name != target_exe:
                    return True
            elif target_exe and exe_name and exe_name != target_exe:
                return True

            # Verify Chromium app-mode windows do not have regular tabbed browser suffixes
            if any(bad in title.lower() for bad in (" - vivaldi", " - google chrome", " - microsoft edge", " - mozilla firefox")):
                return True

            hwnds.append(int(hwnd))
            return True

        user32.EnumWindows(WNDENUMPROC(_cb), 0)
        return hwnds
    except Exception:
        return []


def _apply_win32_property_store_icon(hwnd: int, icon_path: Path, relaunch_cmd: str) -> None:
    """Bind explicit AppUserModel properties onto HWND so Windows taskbar never falls back to a browser icon."""
    if os.name != "nt":
        return
    try:
        import ctypes
        from ctypes import wintypes

        class GUID(ctypes.Structure):
            _fields_ = [
                ("Data1", wintypes.DWORD),
                ("Data2", wintypes.WORD),
                ("Data3", wintypes.WORD),
                ("Data4", ctypes.c_ubyte * 8),
            ]

        class PROPERTYKEY(ctypes.Structure):
            _fields_ = [("fmtid", GUID), ("pid", wintypes.DWORD)]

        class PROPVARIANT(ctypes.Structure):
            _fields_ = [
                ("vt", wintypes.WORD),
                ("r1", wintypes.WORD),
                ("r2", wintypes.WORD),
                ("r3", wintypes.WORD),
                ("val", ctypes.c_void_p),
                ("pad", ctypes.c_void_p),
            ]

        iid_ps = GUID(0x886D8EEB, 0x8CF2, 0x4446, (ctypes.c_ubyte * 8)(0x8D, 0x02, 0xCD, 0xBA, 0x1D, 0xBD, 0xCF, 0x99))
        fmtid_aum = GUID(0x9F4C2855, 0x9F79, 0x4B39, (ctypes.c_ubyte * 8)(0xA8, 0xD0, 0xE1, 0xD4, 0x2D, 0xE1, 0xD5, 0xF3))

        pkey_cmd = PROPERTYKEY(fmtid_aum, 2)       # PKEY_AppUserModel_RelaunchCommand
        pkey_icon = PROPERTYKEY(fmtid_aum, 3)      # PKEY_AppUserModel_RelaunchIconResource
        pkey_name = PROPERTYKEY(fmtid_aum, 4)      # PKEY_AppUserModel_RelaunchDisplayNameResource
        pkey_id = PROPERTYKEY(fmtid_aum, 5)        # PKEY_AppUserModel_ID

        shell32 = ctypes.windll.shell32
        ole32 = ctypes.windll.ole32
        ole32.CoTaskMemAlloc.argtypes = [ctypes.c_size_t]
        ole32.CoTaskMemAlloc.restype = ctypes.c_void_p
        ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
        ole32.CoTaskMemFree.restype = None

        hr_co = ole32.CoInitialize(None)
        ps_ptr = ctypes.c_void_p()
        try:
            hr = shell32.SHGetPropertyStoreForWindow(
                ctypes.c_void_p(hwnd),
                ctypes.byref(iid_ps),
                ctypes.byref(ps_ptr),
            )
            if hr != 0 or not ps_ptr.value:
                return

            vtable = ctypes.cast(
                ctypes.cast(ps_ptr, ctypes.POINTER(ctypes.c_void_p))[0],
                ctypes.POINTER(ctypes.c_void_p),
            )
            set_value_fn = ctypes.WINFUNCTYPE(
                ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(PROPERTYKEY), ctypes.POINTER(PROPVARIANT)
            )(vtable[6])
            commit_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p)(vtable[7])
            release_fn = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(vtable[2])

            VT_LPWSTR = 31

            def set_str(pkey: PROPERTYKEY, text: str) -> None:
                raw = text.encode("utf-16le") + b"\x00\x00"
                mem = ole32.CoTaskMemAlloc(len(raw))
                if not mem:
                    return
                try:
                    ctypes.memmove(mem, raw, len(raw))
                    pv = PROPVARIANT()
                    pv.vt = VT_LPWSTR
                    pv.val = mem
                    set_value_fn(ps_ptr, ctypes.byref(pkey), ctypes.byref(pv))
                finally:
                    ole32.CoTaskMemFree(mem)

            set_str(pkey_id, APP_USER_MODEL_ID)
            set_str(pkey_icon, f"{str(icon_path)},0")
            set_str(pkey_name, __app_name__)
            if relaunch_cmd:
                set_str(pkey_cmd, relaunch_cmd)
            commit_fn(ps_ptr)
            release_fn(ps_ptr)
        finally:
            if hr_co in (0, 1):
                ole32.CoUninitialize()
    except Exception:
        return


def _watch_windows_window_icon(
    icon_path: Path,
    stop_event: threading.Event,
    relaunch_cmd: str = "",
    title_keyword: str = "LEHA AirLink",
    allowed_pids: Optional[set] = None,
    allowed_exe_name: str = "",
) -> None:
    """Continuously enforce the native .ico icon on LEHA AirLink windows until shutdown."""
    if os.name != "nt" or not icon_path.is_file():
        return
    try:
        import ctypes

        user32 = ctypes.windll.user32
        IMAGE_ICON = 1
        LR_LOADFROMFILE = 0x0010
        WM_SETICON = 0x0080
        WM_GETICON = 0x007F
        ICON_SMALL = 0
        ICON_BIG = 1

        hicon_small = user32.LoadImageW(None, str(icon_path), IMAGE_ICON, 16, 16, LR_LOADFROMFILE)
        hicon_big = user32.LoadImageW(None, str(icon_path), IMAGE_ICON, 48, 48, LR_LOADFROMFILE)
        if not hicon_small and not hicon_big:
            return

        user32.SendMessageW.argtypes = [ctypes.c_void_p, ctypes.c_uint, ctypes.c_void_p, ctypes.c_void_p]
        user32.SendMessageW.restype = ctypes.c_void_p

        applied_props = set()
        ticks = 0
        while not stop_event.is_set():
            for hwnd in _find_app_hwnds(title_keyword, allowed_pids=allowed_pids, allowed_exe_name=allowed_exe_name):
                hwnd_p = ctypes.c_void_p(hwnd)
                if hicon_small:
                    cur_sm = user32.SendMessageW(hwnd_p, WM_GETICON, ctypes.c_void_p(ICON_SMALL), ctypes.c_void_p(0))
                    if cur_sm != hicon_small:
                        user32.SendMessageW(hwnd_p, WM_SETICON, ctypes.c_void_p(ICON_SMALL), ctypes.c_void_p(hicon_small))
                if hicon_big:
                    cur_bg = user32.SendMessageW(hwnd_p, WM_GETICON, ctypes.c_void_p(ICON_BIG), ctypes.c_void_p(0))
                    if cur_bg != hicon_big:
                        user32.SendMessageW(hwnd_p, WM_SETICON, ctypes.c_void_p(ICON_BIG), ctypes.c_void_p(hicon_big))
                if hwnd not in applied_props:
                    _apply_win32_property_store_icon(hwnd, icon_path, relaunch_cmd)
                    applied_props.add(hwnd)
            ticks += 1
            stop_event.wait(0.35 if ticks < 20 else 1.2)
    except Exception:
        return


def _focus_windows_app_window(title_keyword: str = "LEHA AirLink") -> None:
    """Restore and bring an existing LEHA AirLink window to the foreground."""
    if os.name != "nt":
        return
    try:
        import ctypes

        user32 = ctypes.windll.user32
        SW_RESTORE = 9
        for hwnd in _find_app_hwnds(title_keyword):
            user32.ShowWindow(hwnd, SW_RESTORE)
            user32.SetForegroundWindow(hwnd)
    except Exception:
        pass


def _resolve_app_runtime() -> Optional[str]:
    """Locate an installed Chromium-based runtime for dedicated desktop app-window framing."""
    if os.name == "nt":
        candidates = [
            os.path.expandvars(r"%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"),
            os.path.expandvars(r"%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"),
            os.path.expandvars(r"%ProgramFiles%\Google\Chrome\Application\chrome.exe"),
            os.path.expandvars(r"%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe"),
            os.path.expandvars(r"%LocalAppData%\Google\Chrome\Application\chrome.exe"),
        ]
        for path in candidates:
            if path and os.path.isfile(path):
                return path
    elif sys.platform == "darwin":
        for path in (
            "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
        ):
            if os.path.isfile(path):
                return path
    else:
        for cmd in ("microsoft-edge", "google-chrome", "chromium", "chromium-browser"):
            found = shutil.which(cmd)
            if found:
                return found
    return None


def _prepare_isolated_runtime_profile() -> Path:
    """Create and harden a dedicated browser profile with sign-in, sync, and extensions disabled."""
    profile_dir = Path(tempfile.gettempdir()) / "leha_airlink_isolated_ui"
    default_dir = profile_dir / "Default"
    default_dir.mkdir(parents=True, exist_ok=True)

    # Sentinel file prevents Edge/Chrome First Run Experience (FRE) wizards and welcome tabs
    first_run = profile_dir / "First Run"
    if not first_run.exists():
        try:
            first_run.write_text("", encoding="utf-8")
        except OSError:
            pass

    # Purge any cached extension directory inside the isolated app shell profile
    ext_dir = default_dir / "Extensions"
    if ext_dir.exists():
        shutil.rmtree(ext_dir, ignore_errors=True)

    # Seed sterile Preferences to suppress implicit account sign-in, sync, and welcome pages
    prefs_path = default_dir / "Preferences"
    prefs: dict = {}
    if prefs_path.is_file():
        try:
            prefs = json.loads(prefs_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            prefs = {}

    prefs.setdefault("browser", {})
    prefs["browser"]["has_seen_welcome_page"] = True
    prefs["browser"]["check_default_browser"] = False

    prefs.setdefault("signin", {})
    prefs["signin"]["allowed"] = False
    prefs["signin"]["allowed_on_next_startup"] = False

    prefs.setdefault("sync", {})
    prefs["sync"]["suppress_start"] = True

    prefs.setdefault("extensions", {})
    prefs["extensions"]["ui"] = {"developer_mode": False}
    prefs["first_run_tabs"] = []

    try:
        tmp_prefs = prefs_path.with_suffix(".tmp")
        tmp_prefs.write_text(json.dumps(prefs, separators=(",", ":")), encoding="utf-8")
        os.replace(tmp_prefs, prefs_path)
    except OSError:
        pass

    return profile_dir


def _build_chromium_app_cmd(runtime: str, url: str, profile_dir: Path) -> List[str]:
    """Construct hardened Chromium/Edge CLI arguments for an isolated, extension-free app window."""
    disabled_features = ",".join(
        [
            "TranslateUI",
            "msImplicitSignIn",
            "msEdgeAccountConsistency",
            "msEdgeFRE",
            "msEdgeSidebarV2",
            "msHubApps",
            "EdgeDiscover",
            "AutofillServerCommunication",
        ]
    )
    return [
        runtime,
        f"--app={url}",
        "--window-size=1280,820",
        f"--user-data-dir={profile_dir}",
        "--disable-extensions",
        "--disable-component-extensions-with-background-pages",
        "--disable-default-apps",
        "--disable-sync",
        "--disable-background-networking",
        "--disable-component-update",
        "--disable-domain-reliability",
        "--no-first-run",
        "--no-default-browser-check",
        "--no-service-autorun",
        "--password-store=basic",
        f"--disable-features={disabled_features}",
    ]



def _wait_local_http_ready(port: int, timeout: float = 5.0) -> None:
    import socket as _sock
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        s = _sock.socket(_sock.AF_INET, _sock.SOCK_STREAM)
        s.settimeout(0.25)
        try:
            if s.connect_ex(("127.0.0.1", port)) == 0:
                return
        except OSError:
            pass
        finally:
            try:
                s.close()
            except OSError:
                pass
        time.sleep(0.1)


def _show_windows_nearby_toast(title: str, body: str) -> None:
    """Fallback notification hook when Win32 tray controller is unavailable."""
    return

class LehaAirLinkApp:
    """Manages lifecycle of all network daemons and desktop presentation window."""

    def __init__(
        self,
        base_dir: Optional[Path] = None,
        headless: bool = False,
        minimized: bool = False,
        initial_share_paths: Optional[List[str]] = None,
    ) -> None:
        _set_process_app_id()
        self._base_dir = base_dir or Path(__file__).resolve().parent.parent
        self._web_dir = self._base_dir / "web"
        self._assets_dir = self._base_dir / "assets"
        self._headless = headless
        self._minimized = minimized
        self._initial_share_paths = initial_share_paths or []
        self._stop_event = threading.Event()
        self._url = ""

        self.config = ConfigManager()
        self.bus = EventBus()
        self.chat = ChatManager(self.config, self.bus)
        self.transfer = TransferEngine(self.config, self.bus, self.chat)
        self.pc_explorer = PCFileExplorer(self.config)
        self.phone_hub = PhoneExplorerHub(self.config, self.bus, self.transfer)
        self.clipboard = ClipboardSyncHub(self.config, self.bus)
        self.mesh = MeshDeviceRegistry(self.config, self.bus)
        self.offline_queue = OfflineQueueManager(self.config, self.bus, self.mesh)
        self.extend_display = ExtendDisplayManager(self._base_dir)
        self.flow_chat = FlowChatManager(self.config, self.bus)
        def _on_agent_beacon(msg: dict) -> None:
            did = msg.get("device_id", msg.get("sender_ip", "android"))
            name = msg.get("name", "Android")
            ip = msg.get("sender_ip", "")
            port = int(msg.get("port", 53413))
            dtype = msg.get("device_type") or ("tablet" if "tab" in name.lower() else "phone")
            self.phone_hub.register_native_agent(did, name, ip, port)
            self.mesh.upsert_device(
                device_id=did,
                name=name,
                device_type=dtype,
                ip=ip,
                os_name="Android",
                agent_port=port,
                online=True,
                remote_screen_active=bool(msg.get("remote_screen_active", False)),
            )
            self._notify_nearby(did, name, dtype, ip=ip, via="Wi-Fi")

        def _on_peer_seen(peer: dict) -> None:
            self.mesh.upsert_device(
                device_id=peer.get("device_id", ""),
                name=peer.get("name", ""),
                device_type="pc",
                ip=peer.get("ip", ""),
                os_name=peer.get("os", "PC"),
                transfer_port=int(peer.get("port", 53411)),
                mac=peer.get("mac", ""),
                online=bool(peer.get("online", True)),
            )
            if peer.get("online", True):
                self._notify_nearby(peer.get("device_id", ""), peer.get("name", "PC"), "pc", ip=peer.get("ip", ""), via="Wi-Fi")

        self.discovery = PeerDiscovery(
            self.config,
            self.bus,
            on_group_chat=self.chat.handle_incoming_group_chat,
            on_phone_agent=_on_agent_beacon,
            on_peer_seen=_on_peer_seen,
        )
        self.chat.bind_discovery(self.discovery)
        self.mobile = MobileBridgeServer(
            self.config,
            self.bus,
            self.transfer,
            self._web_dir,
            self.pc_explorer,
            self.phone_hub,
            self.clipboard,
            self.chat,
            self.mesh,
            self.offline_queue,
            self.extend_display,
            self.flow_chat,
        )
        self.tunnel = RemoteTunnelManager(self._base_dir, self.bus, lambda: self.mobile.token)
        self.mirror = PhoneMirrorManager(self._base_dir, self.bus)
        self.api = LocalAPIServer(
            config=self.config,
            bus=self.bus,
            discovery=self.discovery,
            transfer=self.transfer,
            chat=self.chat,
            mobile=self.mobile,
            pc_explorer=self.pc_explorer,
            phone_hub=self.phone_hub,
            clipboard_hub=self.clipboard,
            tunnel=self.tunnel,
            mirror=self.mirror,
            mesh=self.mesh,
            offline_queue=self.offline_queue,
            extend_display=self.extend_display,
            flow_chat=self.flow_chat,
            web_dir=self._web_dir,
            on_shutdown=self.shutdown,
            on_focus_window=self.focus_or_reopen_window,
        )
        self._ui_proc: Optional[subprocess.Popen] = None
        self._ui_launched_at: float = 0.0
        self._wv_window = None
        self._force_exit: bool = False
        self._nearby_seen: dict = {}
        self._nearby_alerts: list = []
        self.ble_radar = BleNearbyScanner(self._on_ble_nearby)
        self.tray = WindowsTrayController(
            icon_path=self._assets_dir / "leha_airlink.ico",
            tooltip=f"{__app_name__} v{__version__} by LEHA",
            on_open=self.focus_or_reopen_window,
            on_send_link=lambda: self._open_quick_modal("send"),
            on_dropzone=lambda: self._open_quick_modal("dropzone"),
            on_toggle_tunnel=self._toggle_public_tunnel,
            on_exit=self.shutdown,
        )

    def _notify_nearby(self, device_id: str, name: str, device_type: str, ip: str = "", via: str = "Wi-Fi", rssi=None) -> None:
        if not device_id or device_id == self.config.get("device_id"):
            return
        now = time.time()
        last = self._nearby_seen.get(device_id, 0.0)
        self._nearby_seen[device_id] = now
        if now - last < 45.0:
            return
        alert = {
            "device_id": device_id,
            "name": name or "Thiết bị LEHA AirLink",
            "device_type": device_type,
            "ip": ip,
            "via": via,
            "rssi": rssi,
            "ts": now,
        }
        self._nearby_alerts = ([alert] + self._nearby_alerts)[:15]
        self.bus.publish("peer_nearby_alert", alert)
        sub = f"Nearby via {via}" + (f" ({ip})" if ip else "")
        self.tray.show_toast(f"LEHA AirLink · {alert['name']}", sub)

    def _on_ble_nearby(self, info: dict) -> None:
        self._notify_nearby(
            device_id=info.get("device_id", ""),
            name=info.get("name", "Android"),
            device_type=info.get("device_type", "phone"),
            ip=info.get("ip", ""),
            via=info.get("via", "Bluetooth BLE"),
            rssi=info.get("rssi"),
        )

    def start_services(self) -> str:
        if os.name == "nt" and bool(self.config.get("start_with_windows", True)):
            set_windows_startup(True, minimized=bool(self.config.get("start_minimized", True)))
        self.tray.start()
        threading.Thread(target=self._watch_dropzone_toasts, name="leha-dz-toast", daemon=True).start()
        self.discovery.start()
        self.ble_radar.start()
        self.transfer.start()
        self.chat.start()
        self.mobile.start()
        self.clipboard.start()
        self.mesh.start()
        self.offline_queue.start()
        port = self.api.start()
        _wait_local_http_ready(port)
        self._url = f"http://127.0.0.1:{port}"
        if self._initial_share_paths:
            self.api.enqueue_shared_paths(self._initial_share_paths)
        return self._url

    def _open_quick_modal(self, tab: str) -> None:
        self.focus_or_reopen_window()
        self.bus.publish("open_quick_share_modal", {"tab": tab})

    def _toggle_public_tunnel(self) -> None:
        st = self.tunnel.get_state()
        if st.get("active") or st.get("status") in {"starting", "downloading"}:
            self.tunnel.stop_tunnel()
            self.tray.show_toast("LEHA AirLink", "Public HTTPS tunnel stopped.")
        else:
            self.tunnel.start_tunnel()
            self.tray.show_toast("LEHA AirLink", "Starting public HTTPS tunnel...")

    def _watch_dropzone_toasts(self) -> None:
        """Background notification dispatcher for ALL incoming transfers, Flow files, and Dropzone uploads."""
        q = self.bus.subscribe()
        notified_transfers = set()
        notified_flow = set()
        my_id = self.config.get("device_id", "")
        try:
            while not self._stop_event.is_set():
                try:
                    raw = q.get(timeout=1.5)
                    evt = json.loads(raw)
                    etype = evt.get("type")
                    data = evt.get("data") or {}
                    play_snd = bool(self.config.get("sound_transfer", True))

                    if etype == "dropzone_file_received":
                        frec = data.get("file") or {}
                        dz = data.get("dropzone") or {}
                        dest_dir = dz.get("dest_dir") or self.config.get("receive_dir", "")
                        self.tray.show_toast(
                            f"Received via {dz.get('title', 'Dropzone')}",
                            f"{frec.get('filename', 'File')} ({frec.get('size_text', '')}) · Click to open folder",
                            on_click=(lambda d=dest_dir: open_folder_in_os(d)),
                            play_sound=play_snd,
                        )
                    elif etype == "transfer_updated":
                        tr = data.get("transfer") or {}
                        tid = tr.get("id", "")
                        if (
                            tid
                            and tid not in notified_transfers
                            and tr.get("direction") == "receive"
                            and tr.get("status") == "completed"
                        ):
                            notified_transfers.add(tid)
                            if len(notified_transfers) > 400:
                                notified_transfers.clear()
                            saved_dir = tr.get("saved_dir") or self.config.get("receive_dir", "")
                            sender = tr.get("peer_name") or "Device"
                            label = tr.get("label") or "File"
                            self.tray.show_toast(
                                f"Received from {sender}",
                                f"Saved {label} to Downloads · Click to open folder",
                                on_click=(lambda d=saved_dir: open_folder_in_os(d)),
                                play_sound=play_snd,
                            )
                    elif etype == "flow_updated":
                        latest = data.get("latest") or {}
                        mid = latest.get("id", "")
                        if mid and mid not in notified_flow and latest.get("sender_id") != my_id:
                            notified_flow.add(mid)
                            if len(notified_flow) > 400:
                                notified_flow.clear()
                            sender = latest.get("sender_name") or "Phone"
                            if latest.get("has_file"):
                                saved_p = latest.get("saved_path") or ""
                                open_dir = str(Path(saved_p).parent) if saved_p else self.config.get("receive_dir", "")
                                fname = latest.get("file_name") or "File"
                                self.tray.show_toast(
                                    f"Auto-Saved from {sender}",
                                    f"{fname} saved to Downloads/LEHA_AirLink/Flow · Click to open",
                                    on_click=(lambda d=open_dir: open_folder_in_os(d)),
                                    play_sound=play_snd,
                                )
                            elif latest.get("text"):
                                snippet = str(latest.get("text"))[:110]
                                self.tray.show_toast(
                                    f"Flow from {sender}",
                                    snippet,
                                    on_click=self.focus_or_reopen_window,
                                    play_sound=bool(self.config.get("sound_chat", True)),
                                )
                except Exception:
                    continue
        finally:
            self.bus.unsubscribe(q)

    def focus_or_reopen_window(self) -> None:
        if self._headless:
            return
        if self._wv_window is not None:
            try:
                self._wv_window.show()
                self._wv_window.restore()
            except Exception:
                pass
            _focus_windows_app_window(__app_name__)
            return
        if self._ui_proc is not None and self._ui_proc.poll() is None:
            _focus_windows_app_window(__app_name__)
        elif self._url:
            self._open_window(self._url)

    def shutdown(self) -> None:
        self._force_exit = True
        if self._stop_event.is_set():
            return
        self._stop_event.set()
        self.tray.stop()
        self.mirror.stop_all_mirrors()
        self.tunnel.stop_tunnel()
        self.offline_queue.stop()
        self.mesh.stop()
        self.clipboard.stop()
        self.mobile.stop()
        self.transfer.stop()
        self.ble_radar.stop()
        self.discovery.stop()
        self.chat.stop()
        self.api.stop()
        if self._ui_proc and self._ui_proc.poll() is None:
            try:
                self._ui_proc.terminate()
            except OSError:
                pass

    def run(self) -> None:
        url = self.start_services()
        signal.signal(signal.SIGINT, lambda *_: self.shutdown())
        if hasattr(signal, "SIGTERM"):
            signal.signal(signal.SIGTERM, lambda *_: self.shutdown())

        if self._headless:
            print(f"{__app_name__} v{__version__} listening at {url}")
            while not self._stop_event.is_set():
                self._stop_event.wait(0.5)
            return

        self._open_window(url)

        while not self._stop_event.is_set():
            if self._ui_proc is not None and self._ui_proc.poll() is not None:
                if time.monotonic() - self._ui_launched_at < 6.0:
                    self._ui_proc = None
                elif not self.config.get("keep_background_service", False):
                    self.shutdown()
                    break
                else:
                    self._ui_proc = None
            self._stop_event.wait(0.5)

    def _open_window(self, url: str) -> None:
        icon_file = self._assets_dir / "leha_airlink.ico"

        try:
            import webview  # type: ignore

            threading.Thread(target=self._close_webview_on_stop, args=(webview,), daemon=True).start()
            relaunch_cmd = (
                f'"{sys.executable}"'
                if getattr(sys, "frozen", False)
                else f'wscript.exe "{self._base_dir / "LEHA_AirLink.vbs"}"'
            )
            threading.Thread(
                target=_watch_windows_window_icon,
                args=(icon_file, self._stop_event, relaunch_cmd, __app_name__, {os.getpid()}, os.path.basename(sys.executable)),
                daemon=True,
            ).start()
            win = webview.create_window(
                f"{__app_name__} v{__version__}",
                url,
                width=1280,
                height=820,
                min_size=(980, 640),
                hidden=self._minimized,
            )
            self._wv_window = win

            def _on_closing():
                if not self._force_exit and self.config.get("keep_background_service", True):
                    try:
                        win.hide()
                    except Exception:
                        pass
                    return False
                return True

            try:
                win.events.closing += _on_closing
            except Exception:
                pass

            webview.start()
            self._wv_window = None
            self.shutdown()
            return
        except Exception:
            pass

        if self._minimized:
            return
        runtime = _resolve_app_runtime()
        if runtime:
            profile_dir = _prepare_isolated_runtime_profile()
            cmd = _build_chromium_app_cmd(runtime, url, profile_dir)
            try:
                self._ui_launched_at = time.monotonic()
                self._ui_proc = subprocess.Popen(cmd)
                relaunch_cmd = (
                    f'"{sys.executable}"'
                    if getattr(sys, "frozen", False)
                    else f'wscript.exe "{self._base_dir / "LEHA_AirLink.vbs"}"'
                )
                threading.Thread(
                    target=_watch_windows_window_icon,
                    args=(icon_file, self._stop_event, relaunch_cmd, __app_name__, {self._ui_proc.pid}, os.path.basename(runtime)),
                    daemon=True,
                ).start()
                return
            except OSError:
                pass

        webbrowser.open(url)

    def _close_webview_on_stop(self, webview_mod) -> None:
        self._stop_event.wait()
        try:
            for win in list(webview_mod.windows):
                win.destroy()
        except Exception:
            pass
