"""Pro productivity utilities: 2-way clipboard sync, screen capture, and remote PC controls."""

import ctypes
import datetime
import os
import platform
import shutil
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from .config import ConfigManager
from .events import EventBus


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
    """Maintains shared PC <-> Phone clipboard history and optional live OS clipboard watcher."""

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
            return False, "Clipboard trên máy tính hiện đang trống.", None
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


def capture_pc_screenshot(output_dir: Path) -> Tuple[bool, str, Optional[Path]]:
    """Capture a full-screen PNG snapshot on the host machine."""
    output_dir.mkdir(parents=True, exist_ok=True)
    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    dest = output_dir / f"LEHA_Screen_{ts}.png"

    # Attempt PIL ImageGrab first
    try:
        from PIL import ImageGrab  # type: ignore

        img = ImageGrab.grab(all_screens=True)
        img.save(dest, format="PNG")
        if dest.is_file() and dest.stat().st_size > 0:
            return True, "Captured screenshot", dest
    except Exception:
        pass

    # Windows PowerShell System.Drawing fallback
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

    return False, "Screen capture is not supported in this headless session.", None


def execute_remote_pc_action(action: str) -> Tuple[bool, str]:
    """Execute a safe media, volume, or lock-screen command requested by an authorized mobile device."""
    act = (action or "").strip().lower()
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
        if act == "lock_screen":
            try:
                user32.LockWorkStation()
                return True, "Đã khóa màn hình máy tính."
            except Exception as exc:
                return False, str(exc)
        if act in VK_MAP:
            vk = VK_MAP[act]
            KEYEVENTF_KEYUP = 0x0002
            user32.keybd_event(vk, 0, 0, 0)
            user32.keybd_event(vk, 0, KEYEVENTF_KEYUP, 0)
            return True, f"Đã thực thi lệnh: {act}"
        return False, f"Lệnh không được hỗ trợ: {act}"

    if sys.platform == "darwin":
        if act == "lock_screen":
            subprocess.Popen(["pmset", "displaysleepnow"])
            return True, "Đã khóa màn hình macOS."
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
