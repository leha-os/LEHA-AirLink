"""Pro system control suite: 2-way clipboard, full remote PC input/screen/power, telemetry, and Wake-on-LAN."""

import ctypes
import datetime
import io
import os
import platform
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid
import webbrowser
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from .config import ConfigManager
from .events import EventBus
from .remote_stream import map_normalized_to_screen
from .utils import get_local_ip

MAC_CLEAN_RE = re.compile(r"[^0-9A-Fa-f]")


def normalize_mac(mac: str) -> Optional[str]:
    """Validate and format a MAC address as AA:BB:CC:DD:EE:FF."""
    digits = MAC_CLEAN_RE.sub("", mac or "").upper()
    if len(digits) != 12:
        return None
    return ":".join(digits[i : i + 2] for i in range(0, 12, 2))


def get_local_mac() -> str:
    """Resolve the active network interface MAC address for Wake-on-LAN."""
    if os.name == "nt":
        try:
            proc = subprocess.run(
                ["getmac", "/fo", "csv", "/nh"],
                capture_output=True,
                text=True,
                timeout=4,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if proc.returncode == 0:
                for line in proc.stdout.splitlines():
                    if "Media disconnected" in line or "N/A" in line:
                        continue
                    m = re.search(r"([0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5})", line)
                    if m:
                        norm = normalize_mac(m.group(1))
                        if norm and norm != "00:00:00:00:00:00":
                            return norm
        except Exception:
            pass
    try:
        node = uuid.getnode()
        if (node >> 40) % 2 == 0:
            raw = f"{node:012X}"
            norm = normalize_mac(raw)
            if norm:
                return norm
    except Exception:
        pass
    return ""


def send_wol_magic_packet(mac_address: str, broadcast_ip: str = "") -> Tuple[bool, str]:
    """Broadcast an IEEE 802.3 Wake-on-LAN magic packet across local subnets on UDP ports 7 and 9."""
    norm = normalize_mac(mac_address)
    if not norm:
        return False, "Địa chỉ MAC không hợp lệ (định dạng AA:BB:CC:DD:EE:FF)."

    mac_bytes = bytes.fromhex(norm.replace(":", ""))
    magic_packet = (b"\xff" * 6) + (mac_bytes * 16)

    targets = {"255.255.255.255"}
    if broadcast_ip and broadcast_ip.strip():
        targets.add(broadcast_ip.strip())
    local_ip = get_local_ip()
    parts = local_ip.split(".")
    if len(parts) == 4 and not local_ip.startswith("127."):
        targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")

    sent_any = False
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.settimeout(1.5)
        for target in targets:
            for port in (9, 7):
                try:
                    sock.sendto(magic_packet, (target, port))
                    sent_any = True
                except OSError:
                    continue
    finally:
        sock.close()

    if sent_any:
        return True, f"Đã gửi gói đánh thức Wake-on-LAN tới {norm}."
    return False, "Không thể phát gói Wake-on-LAN trên giao diện mạng hiện tại."


def get_os_clipboard_text() -> str:
    """Read plain text from the host operating system clipboard."""
    try:
        if os.name == "nt":
            CF_UNICODETEXT = 13
            user32 = ctypes.windll.user32
            kernel32 = ctypes.windll.kernel32
            if not user32.OpenClipboard(0):
                return ""
            try:
                handle = user32.GetClipboardData(CF_UNICODETEXT)
                if not handle:
                    return ""
                ptr = kernel32.GlobalLock(handle)
                if not ptr:
                    return ""
                try:
                    return ctypes.wstring_at(ptr) or ""
                finally:
                    kernel32.GlobalUnlock(handle)
            finally:
                user32.CloseClipboard()
        elif sys.platform == "darwin":
            proc = subprocess.run(["pbpaste"], capture_output=True, text=True, timeout=3)
            return proc.stdout if proc.returncode == 0 else ""
        else:
            for cmd in (["xclip", "-o", "-selection", "clipboard"], ["xsel", "--clipboard", "--output"]):
                if shutil.which(cmd[0]):
                    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=3)
                    return proc.stdout if proc.returncode == 0 else ""
    except Exception:
        pass
    return ""


def set_os_clipboard_text(text: str) -> bool:
    """Write plain text into the host operating system clipboard."""
    if not text:
        return False
    try:
        if os.name == "nt":
            CF_UNICODETEXT = 13
            GMEM_MOVEABLE = 0x0002
            user32 = ctypes.windll.user32
            kernel32 = ctypes.windll.kernel32
            data = text.encode("utf-16le") + b"\x00\x00"
            h_mem = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
            if not h_mem:
                return False
            ptr = kernel32.GlobalLock(h_mem)
            if not ptr:
                kernel32.GlobalFree(h_mem)
                return False
            ctypes.memmove(ptr, data, len(data))
            kernel32.GlobalUnlock(h_mem)
            if not user32.OpenClipboard(0):
                kernel32.GlobalFree(h_mem)
                return False
            try:
                user32.EmptyClipboard()
                user32.SetClipboardData(CF_UNICODETEXT, h_mem)
                return True
            finally:
                user32.CloseClipboard()
        elif sys.platform == "darwin":
            proc = subprocess.run(["pbcopy"], input=text, text=True, timeout=3)
            return proc.returncode == 0
        else:
            for cmd in (["xclip", "-i", "-selection", "clipboard"], ["xsel", "--clipboard", "--input"]):
                if shutil.which(cmd[0]):
                    proc = subprocess.run(cmd, input=text, text=True, timeout=3)
                    return proc.returncode == 0
    except Exception:
        pass
    return False


class ClipboardSyncHub:
    """Maintains shared PC-Phone clipboard history and optional live OS clipboard watcher."""

    MAX_ITEMS = 40

    def __init__(self, config: ConfigManager, bus: EventBus) -> None:
        self._config = config
        self._bus = bus
        self._lock = threading.RLock()
        self._items: List[Dict] = []
        self._last_seen_os_text = ""
        self._running = False

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        self._last_seen_os_text = get_os_clipboard_text()
        threading.Thread(target=self._watch_loop, name="leha-clip-watch", daemon=True).start()

    def stop(self) -> None:
        self._running = False

    def list_items(self) -> List[Dict]:
        with self._lock:
            return list(self._items)

    def clear(self) -> None:
        with self._lock:
            self._items.clear()
        self._bus.publish("clipboard_updated", {"items": []})

    def push_text(self, text: str, source: str = "PC", write_to_pc_os: bool = False) -> Optional[Dict]:
        clean = (text or "").strip()
        if not clean:
            return None
        if len(clean) > 32768:
            clean = clean[:32768]

        if write_to_pc_os:
            set_os_clipboard_text(clean)
            self._last_seen_os_text = clean

        entry = {
            "id": uuid.uuid4().hex[:10],
            "text": clean,
            "source": source,
            "is_url": clean.startswith(("http://", "https://")),
            "timestamp": time.time(),
        }
        with self._lock:
            if self._items and self._items[0]["text"] == clean:
                self._items[0]["timestamp"] = entry["timestamp"]
                self._items[0]["source"] = source
                snapshot = list(self._items)
                entry = dict(self._items[0])
            else:
                self._items.insert(0, entry)
                del self._items[self.MAX_ITEMS:]
                snapshot = list(self._items)

        self._bus.publish("clipboard_updated", {"items": snapshot, "latest": entry})
        return entry

    def capture_pc_clipboard(self) -> Tuple[bool, str, Optional[Dict]]:
        txt = get_os_clipboard_text()
        if not txt.strip():
            return False, "Clipboard trên máy tính hiện trống.", None
        self._last_seen_os_text = txt
        item = self.push_text(txt, source=self._config.get("device_name", "PC"), write_to_pc_os=False)
        return True, "Đã đồng bộ clipboard máy tính.", item

    def _watch_loop(self) -> None:
        while self._running:
            time.sleep(1.5)
            if not self._config.get("clipboard_auto_sync", False):
                continue
            current = get_os_clipboard_text()
            if current and current != self._last_seen_os_text:
                self._last_seen_os_text = current
                self.push_text(current, source=self._config.get("device_name", "PC"), write_to_pc_os=False)


def capture_pc_screen_jpeg(max_width: int = 1280, quality: int = 58) -> Optional[bytes]:
    """Capture the primary desktop screen as a compressed JPEG buffer for low-latency remote viewing."""
    max_w = max(320, min(1920, int(max_width or 1280)))
    qual = max(25, min(92, int(quality or 58)))

    try:
        from PIL import Image, ImageGrab  # type: ignore

        img = ImageGrab.grab()
        if img.width > max_w:
            ratio = max_w / float(img.width)
            img = img.resize((max_w, max(1, int(img.height * ratio))), Image.Resampling.BILINEAR)
        if img.mode != "RGB":
            img = img.convert("RGB")
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=qual, optimize=False)
        return buf.getvalue()
    except Exception:
        pass

    if os.name == "nt":
        try:
            ps = (
                "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; "
                "$s = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds; "
                "$bmp = New-Object System.Drawing.Bitmap($s.Width, $s.Height); "
                "$g = [System.Drawing.Graphics]::FromImage($bmp); "
                "$g.CopyFromScreen($s.Left, $s.Top, 0, 0, $bmp.Size); "
                "$ms = New-Object System.IO.MemoryStream; "
                "$bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Jpeg); "
                "$g.Dispose(); $bmp.Dispose(); "
                "[Convert]::ToBase64String($ms.ToArray())"
            )
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-Command", ps],
                capture_output=True,
                text=True,
                timeout=8,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if proc.returncode == 0 and proc.stdout.strip():
                import base64

                return base64.b64decode(proc.stdout.strip())
        except Exception:
            pass

    return None


def capture_pc_screenshot(output_dir: Path) -> Tuple[bool, str, Optional[Path]]:
    """Capture a full-screen PNG snapshot on the host machine."""
    output_dir.mkdir(parents=True, exist_ok=True)
    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    dest = output_dir / f"LEHA_Screen_{ts}.png"

    try:
        from PIL import ImageGrab  # type: ignore

        img = ImageGrab.grab(all_screens=True)
        img.save(dest, format="PNG")
        if dest.is_file() and dest.stat().st_size > 0:
            return True, "Captured screenshot", dest
    except Exception:
        pass

    if os.name == "nt":
        try:
            escaped = str(dest).replace("'", "''")
            ps = (
                "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; "
                "$b = [System.Windows.Forms.SystemInformation]::VirtualScreen; "
                "$bmp = New-Object System.Drawing.Bitmap($b.Width, $b.Height); "
                "$g = [System.Drawing.Graphics]::FromImage($bmp); "
                "$g.CopyFromScreen($b.Left, $b.Top, 0, 0, $bmp.Size); "
                f"$bmp.Save('{escaped}', [System.Drawing.Imaging.ImageFormat]::Png); "
                "$g.Dispose(); $bmp.Dispose()"
            )
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-Command", ps],
                capture_output=True,
                timeout=10,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if proc.returncode == 0 and dest.is_file() and dest.stat().st_size > 0:
                return True, "Captured screenshot", dest
        except Exception as exc:
            return False, str(exc), None

    return False, "Chụp màn hình không khả dụng trong phiên này.", None


def _win32_send_unicode_text(text: str) -> None:
    """Inject full Unicode text (including Vietnamese) via Win32 SendInput."""
    from ctypes import wintypes

    INPUT_KEYBOARD = 1
    KEYEVENTF_UNICODE = 0x0004
    KEYEVENTF_KEYUP = 0x0002

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [
            ("wVk", wintypes.WORD),
            ("wScan", wintypes.WORD),
            ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD),
            ("dwExtraInfo", ctypes.c_void_p),
        ]

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [
            ("dx", wintypes.LONG),
            ("dy", wintypes.LONG),
            ("mouseData", wintypes.DWORD),
            ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD),
            ("dwExtraInfo", ctypes.c_void_p),
        ]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [("ki", KEYBDINPUT), ("mi", MOUSEINPUT)]

    class INPUT(ctypes.Structure):
        _fields_ = [("type", wintypes.DWORD), ("u", _INPUT_UNION)]

    user32 = ctypes.windll.user32
    utf16 = text.encode("utf-16le")
    code_units = [int.from_bytes(utf16[i : i + 2], "little") for i in range(0, len(utf16), 2)]
    events = (INPUT * (len(code_units) * 2))()
    idx = 0
    for cu in code_units:
        events[idx].type = INPUT_KEYBOARD
        events[idx].u.ki = KEYBDINPUT(0, cu, KEYEVENTF_UNICODE, 0, None)
        idx += 1
        events[idx].type = INPUT_KEYBOARD
        events[idx].u.ki = KEYBDINPUT(0, cu, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, 0, None)
        idx += 1
    if idx > 0:
        user32.SendInput(idx, ctypes.byref(events), ctypes.sizeof(INPUT))


def _win32_press_combo(vks: List[int]) -> None:
    user32 = ctypes.windll.user32
    KEYEVENTF_KEYUP = 0x0002
    for vk in vks:
        user32.keybd_event(vk, 0, 0, 0)
    for vk in reversed(vks):
        user32.keybd_event(vk, 0, KEYEVENTF_KEYUP, 0)


def execute_remote_input(payload: Dict[str, Any]) -> Tuple[bool, str]:
    """Execute full mouse, trackpad, scroll, keyboard, and shortcut input on the host PC."""
    kind = str(payload.get("kind") or "").strip().lower()
    if os.name != "nt":
        return False, f"Điều khiển chuột/phím chưa hỗ trợ trên {platform.system()}."

    user32 = ctypes.windll.user32
    MOUSEEVENTF_MOVE = 0x0001
    MOUSEEVENTF_LEFTDOWN = 0x0002
    MOUSEEVENTF_LEFTUP = 0x0004
    MOUSEEVENTF_RIGHTDOWN = 0x0008
    MOUSEEVENTF_RIGHTUP = 0x0010
    MOUSEEVENTF_MIDDLEDOWN = 0x0020
    MOUSEEVENTF_MIDDLEUP = 0x0040
    MOUSEEVENTF_WHEEL = 0x0800

    try:
        if kind == "mouse_move":
            dx = int(float(payload.get("dx", 0)))
            dy = int(float(payload.get("dy", 0)))
            user32.mouse_event(MOUSEEVENTF_MOVE, dx, dy, 0, 0)
            return True, "ok"

        mon_id = int(payload.get("monitor", 0))

        if kind == "mouse_move_abs":
            sx, sy = map_normalized_to_screen(float(payload.get("nx", 0.5)), float(payload.get("ny", 0.5)), mon_id)
            user32.SetCursorPos(sx, sy)
            return True, "ok"

        if kind == "mouse_down_abs":
            sx, sy = map_normalized_to_screen(float(payload.get("nx", 0.5)), float(payload.get("ny", 0.5)), mon_id)
            user32.SetCursorPos(sx, sy)
            btn = str(payload.get("button", "left")).lower()
            user32.mouse_event(MOUSEEVENTF_RIGHTDOWN if btn == "right" else MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
            return True, "ok"

        if kind == "mouse_up_abs":
            sx, sy = map_normalized_to_screen(float(payload.get("nx", 0.5)), float(payload.get("ny", 0.5)), mon_id)
            user32.SetCursorPos(sx, sy)
            btn = str(payload.get("button", "left")).lower()
            user32.mouse_event(MOUSEEVENTF_RIGHTUP if btn == "right" else MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
            return True, "ok"

        if kind == "mouse_tap_abs":
            sx, sy = map_normalized_to_screen(float(payload.get("nx", 0.5)), float(payload.get("ny", 0.5)), mon_id)
            user32.SetCursorPos(sx, sy)
            button = str(payload.get("button", "left")).lower()
            if button == "right":
                user32.mouse_event(MOUSEEVENTF_RIGHTDOWN, 0, 0, 0, 0)
                user32.mouse_event(MOUSEEVENTF_RIGHTUP, 0, 0, 0, 0)
            elif button == "double":
                for _ in range(2):
                    user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
                    user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
            else:
                user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
                user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
            return True, "ok"

        if kind == "left_click":
            user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
            user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
            return True, "ok"

        if kind == "right_click":
            user32.mouse_event(MOUSEEVENTF_RIGHTDOWN, 0, 0, 0, 0)
            user32.mouse_event(MOUSEEVENTF_RIGHTUP, 0, 0, 0, 0)
            return True, "ok"

        if kind == "double_click":
            for _ in range(2):
                user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
                user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
            return True, "ok"

        if kind == "middle_click":
            user32.mouse_event(MOUSEEVENTF_MIDDLEDOWN, 0, 0, 0, 0)
            user32.mouse_event(MOUSEEVENTF_MIDDLEUP, 0, 0, 0, 0)
            return True, "ok"

        if kind == "scroll":
            delta = int(float(payload.get("delta", 0)))
            user32.mouse_event(MOUSEEVENTF_WHEEL, 0, 0, delta, 0)
            return True, "ok"

        if kind == "type_text":
            txt = str(payload.get("text", ""))
            if txt:
                _win32_send_unicode_text(txt)
            return True, "ok"

        if kind == "key":
            key_name = str(payload.get("key", "")).strip().lower()
            SINGLE_VKS = {
                "enter": [0x0D],
                "backspace": [0x08],
                "tab": [0x09],
                "esc": [0x1B],
                "space": [0x20],
                "win": [0x5B],
                "up": [0x26],
                "down": [0x28],
                "left": [0x25],
                "right": [0x27],
                "delete": [0x2E],
                "f5": [0x74],
                "f11": [0x7A],
                "alt_tab": [0x12, 0x09],
                "alt_f4": [0x12, 0x73],
                "ctrl_c": [0x11, 0x43],
                "ctrl_v": [0x11, 0x56],
                "ctrl_x": [0x11, 0x58],
                "ctrl_z": [0x11, 0x5A],
                "ctrl_a": [0x11, 0x41],
                "ctrl_s": [0x11, 0x53],
                "ctrl_w": [0x11, 0x57],
                "show_desktop": [0x5B, 0x44],
                "task_mgr": [0x11, 0x10, 0x1B],
            }
            combo = SINGLE_VKS.get(key_name)
            if not combo:
                return False, f"Phím không hỗ trợ: {key_name}"
            _win32_press_combo(combo)
            return True, "ok"

        return False, f"Loại lệnh không hợp lệ: {kind}"
    except Exception as exc:
        return False, str(exc)


def execute_remote_power(action: str) -> Tuple[bool, str]:
    """Execute full power management commands (Lock, Sleep, Monitor Off, Restart, Shutdown, Cancel)."""
    act = (action or "").strip().lower()
    if os.name == "nt":
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        if act in {"lock", "lock_screen"}:
            ctypes.windll.user32.LockWorkStation()
            return True, "Đã khóa màn hình máy tính."
        if act == "monitor_off":
            HWND_BROADCAST = 0xFFFF
            WM_SYSCOMMAND = 0x0112
            SC_MONITORPOWER = 0xF170
            ctypes.windll.user32.SendMessageW(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, 2)
            return True, "Đã tắt màn hình máy tính."
        if act == "sleep":
            subprocess.Popen(["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"], creationflags=flags)
            return True, "Đang đưa máy tính vào chế độ Ngủ."
        if act == "restart":
            subprocess.Popen(["shutdown", "/r", "/t", "5"], creationflags=flags)
            return True, "Máy tính sẽ khởi động lại sau 5 giây."
        if act == "shutdown":
            subprocess.Popen(["shutdown", "/s", "/t", "5"], creationflags=flags)
            return True, "Máy tính sẽ tắt sau 5 giây."
        if act == "cancel_power":
            subprocess.Popen(["shutdown", "/a"], creationflags=flags)
            return True, "Đã hủy lịch tắt/khởi động lại."
        return False, f"Lệnh nguồn không hợp lệ: {act}"

    if sys.platform == "darwin":
        if act in {"lock", "lock_screen", "monitor_off"}:
            subprocess.Popen(["pmset", "displaysleepnow"])
            return True, "Đã khóa màn hình macOS."
        if act == "sleep":
            subprocess.Popen(["pmset", "sleepnow"])
            return True, "Đang đưa macOS vào chế độ Ngủ."
    return False, f"Lệnh '{act}' chưa hỗ trợ trên {platform.system()}."


def execute_remote_app(action: str, target: str = "") -> Tuple[bool, str]:
    """Launch quick apps or open URLs on the host PC."""
    act = (action or "").strip().lower()
    if act == "open_url":
        url = (target or "").strip()
        if not url.startswith(("http://", "https://")):
            url = "https://" + url
        webbrowser.open(url)
        return True, f"Đã mở liên kết trên PC: {url}"

    if os.name == "nt":
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        APP_MAP = {
            "explorer": ["explorer.exe"],
            "taskmgr": ["taskmgr.exe"],
            "notepad": ["notepad.exe"],
            "calc": ["calc.exe"],
            "settings": ["cmd", "/c", "start", "ms-settings:"],
        }
        cmd = APP_MAP.get(act)
        if cmd:
            subprocess.Popen(cmd, creationflags=flags)
            return True, f"Đã mở {act} trên máy tính."
    return False, f"Ứng dụng không hợp lệ: {act}"


def execute_remote_pc_action(action: str) -> Tuple[bool, str]:
    """Execute media, volume, or power command requested by an authorized mobile client."""
    act = (action or "").strip().lower()
    if act in {"lock", "lock_screen", "monitor_off", "sleep", "restart", "shutdown", "cancel_power"}:
        return execute_remote_power(act)

    if os.name == "nt":
        user32 = ctypes.windll.user32
        VK_MAP = {
            "vol_mute": 0xAD,
            "vol_down": 0xAE,
            "vol_up": 0xAF,
            "media_next": 0xB0,
            "media_prev": 0xB1,
            "media_play_pause": 0xB3,
        }
        if act in VK_MAP:
            _win32_press_combo([VK_MAP[act]])
            return True, f"Đã thực thi lệnh: {act}"
        return False, f"Lệnh không được hỗ trợ: {act}"

    if sys.platform == "darwin":
        if act == "vol_mute":
            subprocess.run(["osascript", "-e", "set volume output muted not (output muted of (get volume settings))"])
            return True, "Đã bật/tắt tiếng."
        if act == "vol_up":
            subprocess.run(["osascript", "-e", "set volume output volume ((output volume of (get volume settings)) + 10)"])
            return True, "Đã tăng âm lượng."
        if act == "vol_down":
            subprocess.run(["osascript", "-e", "set volume output volume ((output volume of (get volume settings)) - 10)"])
            return True, "Đã giảm âm lượng."
    return False, f"Lệnh '{act}' chưa hỗ trợ trên {platform.system()}."


def get_host_telemetry() -> Dict[str, Any]:
    """Collect lightweight host system telemetry (memory, disk, uptime, IP, MAC)."""
    disk_total, disk_used, disk_free = 0, 0, 0
    try:
        usage = shutil.disk_usage(str(Path.home()))
        disk_total, disk_used, disk_free = usage.total, usage.used, usage.free
    except OSError:
        pass

    ram_percent = 0
    ram_total_gb = 0.0
    uptime_sec = 0

    if os.name == "nt":
        try:
            class MEMORYSTATUSEX(ctypes.Structure):
                _fields_ = [
                    ("dwLength", ctypes.c_ulong),
                    ("dwMemoryLoad", ctypes.c_ulong),
                    ("ullTotalPhys", ctypes.c_ulonglong),
                    ("ullAvailPhys", ctypes.c_ulonglong),
                    ("ullTotalPageFile", ctypes.c_ulonglong),
                    ("ullAvailPageFile", ctypes.c_ulonglong),
                    ("ullTotalVirtual", ctypes.c_ulonglong),
                    ("ullAvailVirtual", ctypes.c_ulonglong),
                    ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
                ]

            stat = MEMORYSTATUSEX()
            stat.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
            if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat)):
                ram_percent = int(stat.dwMemoryLoad)
                ram_total_gb = round(stat.ullTotalPhys / (1024**3), 1)
            uptime_sec = int(ctypes.windll.kernel32.GetTickCount64() // 1000)
        except Exception:
            pass
    else:
        try:
            with open("/proc/uptime", "r", encoding="utf-8") as fp:
                uptime_sec = int(float(fp.read().split()[0]))
        except OSError:
            pass

    return {
        "hostname": socket.gethostname(),
        "os": f"{platform.system()} {platform.release()}",
        "ip": get_local_ip(),
        "mac": get_local_mac(),
        "ram_percent": ram_percent,
        "ram_total_gb": ram_total_gb,
        "disk_used_pct": int((disk_used * 100) / disk_total) if disk_total else 0,
        "disk_free_gb": round(disk_free / (1024**3), 1) if disk_total else 0.0,
        "uptime_sec": uptime_sec,
    }
