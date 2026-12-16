"""Direct Android screen mirroring and interactive PC control via ADB and scrcpy."""

import io
import json
import os
import re
import shutil
import subprocess
import threading
import urllib.request
import zipfile
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from .events import EventBus

SCRCPY_RELEASES_API = "https://api.github.com/repos/Genymobile/scrcpy/releases/latest"
SCRCPY_FALLBACK_WIN64 = "https://github.com/Genymobile/scrcpy/releases/download/v2.7/scrcpy-win64-v2.7.zip"
IP_RE = re.compile(r"inet\s+(\d+\.\d+\.\d+\.\d+)/")


class PhoneMirrorManager:
    """Manages ADB discovery, Wireless Debugging pairing, scrcpy mirroring, and direct key events."""

    def __init__(self, app_root: Path, bus: EventBus) -> None:
        self._app_root = app_root
        self._bus = bus
        self._lock = threading.RLock()
        self._mirror_procs: Dict[str, subprocess.Popen] = {}
        self._install_status = "idle"  # idle | downloading | ready | error
        self._install_error = ""

    def _bin_dir(self) -> Path:
        if os.name == "nt":
            base = os.environ.get("APPDATA") or str(Path.home())
            d = Path(base) / "LEHA_AirLink" / "bin" / "scrcpy"
        else:
            d = Path.home() / ".config" / "leha_airlink" / "bin" / "scrcpy"
        d.mkdir(parents=True, exist_ok=True)
        return d

    def _find_tool(self, name: str) -> Optional[str]:
        exe = f"{name}.exe" if os.name == "nt" else name
        search_roots = [
            self._app_root / "assets" / "scrcpy",
            self._app_root / "assets",
            self._bin_dir(),
        ]
        for root in search_roots:
            if not root.exists():
                continue
            direct = root / exe
            if direct.is_file():
                return str(direct)
            for match in root.rglob(exe):
                if match.is_file():
                    return str(match)
        return shutil.which(name)

    def _run_adb(self, args: List[str], timeout: float = 12.0) -> Tuple[bool, str]:
        adb = self._find_tool("adb")
        if not adb:
            return False, "Chưa có công cụ ADB/scrcpy. Bấm 'Cài đặt công cụ điều khiển (1 chạm)' trước."
        kwargs = {}
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        try:
            proc = subprocess.run(
                [adb] + args,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="ignore",
                timeout=timeout,
                **kwargs,
            )
            out = (proc.stdout or "").strip()
            err = (proc.stderr or "").strip()
            combined = "\n".join(x for x in (out, err) if x)
            return proc.returncode == 0, combined
        except Exception as exc:
            return False, str(exc)

    def get_state(self) -> Dict:
        adb_path = self._find_tool("adb")
        scrcpy_path = self._find_tool("scrcpy")
        devices = self.list_devices() if adb_path else []
        with self._lock:
            active_serials = [s for s, p in list(self._mirror_procs.items()) if p.poll() is None]
            for s in list(self._mirror_procs.keys()):
                if s not in active_serials:
                    del self._mirror_procs[s]
            status = self._install_status
            if scrcpy_path and adb_path and status == "idle":
                status = "ready"
            return {
                "ready": bool(adb_path and scrcpy_path),
                "adb_ready": bool(adb_path),
                "scrcpy_ready": bool(scrcpy_path),
                "install_status": status,
                "install_error": self._install_error,
                "devices": devices,
                "active_mirrors": active_serials,
            }

    def list_devices(self) -> List[Dict]:
        ok, out = self._run_adb(["devices", "-l"], timeout=6.0)
        if not ok:
            return []
        devices: List[Dict] = []
        for line in out.splitlines()[1:]:
            line = line.strip()
            if not line or line.startswith("*"):
                continue
            parts = line.split()
            if len(parts) < 2:
                continue
            serial = parts[0]
            state = parts[1]
            model = serial
            for token in parts[2:]:
                if token.startswith("model:"):
                    model = token.split(":", 1)[1].replace("_", " ")
                    break
            conn_type = "WiFi" if ":" in serial else "USB"
            devices.append(
                {
                    "serial": serial,
                    "state": state,
                    "model": model,
                    "connection": conn_type,
                    "authorized": state == "device",
                }
            )
        return devices

    def start_install_tools(self) -> Tuple[bool, str]:
        if self._find_tool("scrcpy") and self._find_tool("adb"):
            return True, "Công cụ điều khiển đã sẵn sàng."
        if os.name != "nt":
            return False, "Trên macOS/Linux hãy cài nhanh bằng: brew install scrcpy hoặc sudo apt install scrcpy adb."
        with self._lock:
            if self._install_status == "downloading":
                return True, "Đang tải công cụ điều khiển..."
            self._install_status = "downloading"
            self._install_error = ""
        self._bus.publish("mirror_updated", self.get_state())
        threading.Thread(target=self._download_scrcpy_win, name="leha-scrcpy-dl", daemon=True).start()
        return True, "Đang tải tự động bộ scrcpy + ADB chính thức..."

    def _download_scrcpy_win(self) -> None:
        dl_url = SCRCPY_FALLBACK_WIN64
        try:
            req = urllib.request.Request(
                SCRCPY_RELEASES_API,
                headers={"User-Agent": "LEHA-AirLink/1.1.0"},
            )
            with urllib.request.urlopen(req, timeout=10) as resp:
                meta = json.loads(resp.read().decode("utf-8"))
                for asset in meta.get("assets", []):
                    name = (asset.get("name") or "").lower()
                    if "win64" in name and name.endswith(".zip"):
                        dl_url = asset.get("browser_download_url") or dl_url
                        break
        except Exception:
            pass

        try:
            req = urllib.request.Request(dl_url, headers={"User-Agent": "LEHA-AirLink/1.1.0"})
            with urllib.request.urlopen(req, timeout=90) as resp:
                raw_zip = resp.read()
            target_dir = self._bin_dir()
            with zipfile.ZipFile(io.BytesIO(raw_zip)) as zf:
                zf.extractall(target_dir)
            with self._lock:
                self._install_status = "ready"
                self._install_error = ""
        except Exception as exc:
            with self._lock:
                self._install_status = "error"
                self._install_error = f"Không thể tải tự động scrcpy: {exc}"
        self._bus.publish("mirror_updated", self.get_state())

    def pair_wireless(self, ip_port: str, pairing_code: str) -> Tuple[bool, str]:
        clean_ep = (ip_port or "").strip()
        clean_code = (pairing_code or "").strip()
        if not clean_ep or not clean_code:
            return False, "Vui lòng nhập đầy đủ IP:Port ghép đôi và Mã ghép đôi 6 số."
        ok, out = self._run_adb(["pair", clean_ep, clean_code], timeout=15.0)
        return ok, out or ("Ghép đôi thành công!" if ok else "Ghép đôi thất bại.")

    def connect_wireless(self, ip_port: str) -> Tuple[bool, str]:
        clean_ep = (ip_port or "").strip()
        if not clean_ep:
            return False, "Vui lòng nhập IP:Port kết nối (vd 192.168.0.105:5555)."
        if ":" not in clean_ep:
            clean_ep = f"{clean_ep}:5555"
        ok, out = self._run_adb(["connect", clean_ep], timeout=12.0)
        connected = ok and ("connected to" in out.lower() or "already connected" in out.lower())
        self._bus.publish("mirror_updated", self.get_state())
        return connected, out or ("Đã kết nối ADB WiFi!" if connected else "Không thể kết nối.")

    def switch_usb_to_wifi(self, serial: str) -> Tuple[bool, str]:
        if not serial:
            return False, "Chưa chọn thiết bị USB."
        ok_ip, ip_out = self._run_adb(["-s", serial, "shell", "ip", "-f", "inet", "addr", "show", "wlan0"], timeout=8.0)
        m = IP_RE.search(ip_out) if ok_ip else None
        if not m:
            ok_ip2, ip_out2 = self._run_adb(["-s", serial, "shell", "ip", "route"], timeout=8.0)
            m2 = re.search(r"src\s+(\d+\.\d+\.\d+\.\d+)", ip_out2) if ok_ip2 else None
            phone_ip = m2.group(1) if m2 else ""
        else:
            phone_ip = m.group(1)
        if not phone_ip:
            return False, "Không đọc được địa chỉ IP WiFi của điện thoại. Hãy bật WiFi trên điện thoại."

        ok_tcp, tcp_out = self._run_adb(["-s", serial, "tcpip", "5555"], timeout=10.0)
        if not ok_tcp:
            return False, f"Không bật được cổng TCP 5555: {tcp_out}"
        ok_conn, conn_out = self.connect_wireless(f"{phone_ip}:5555")
        if ok_conn:
            return True, f"Đã chuyển sang kết nối WiFi ({phone_ip}:5555). Bạn có thể rút cáp USB ngay bây giờ!"
        return False, conn_out

    def start_mirror(
        self,
        serial: str = "",
        turn_screen_off: bool = False,
        stay_awake: bool = True,
        max_size: int = 1280,
    ) -> Tuple[bool, str]:
        scrcpy = self._find_tool("scrcpy")
        if not scrcpy:
            return False, "Chưa có scrcpy. Hãy bấm nút 'Cài đặt công cụ điều khiển (1 chạm)' trước."

        devices = [d for d in self.list_devices() if d["authorized"]]
        if not serial:
            if not devices:
                return False, "Chưa phát hiện điện thoại Android nào đang bật USB Debugging/Wireless Debugging."
            serial = devices[0]["serial"]

        cmd = [
            scrcpy,
            "-s",
            serial,
            "--window-title",
            f"LEHA AirLink - Điều khiển ĐT ({serial})",
            "--max-size",
            str(max(720, min(2560, int(max_size or 1280)))),
        ]
        if turn_screen_off:
            cmd.append("--turn-screen-off")
        if stay_awake:
            cmd.append("--stay-awake")

        kwargs = {}
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        try:
            proc = subprocess.Popen(cmd, **kwargs)
            with self._lock:
                self._mirror_procs[serial] = proc
            self._bus.publish("mirror_updated", self.get_state())
            return True, f"Đang mở cửa sổ điều khiển trực tiếp cho {serial}!"
        except Exception as exc:
            return False, f"Không khởi chạy được cửa sổ điều khiển: {exc}"

    def stop_all_mirrors(self) -> None:
        with self._lock:
            procs = list(self._mirror_procs.values())
            self._mirror_procs.clear()
        for p in procs:
            if p.poll() is None:
                try:
                    p.terminate()
                except OSError:
                    pass

    def send_phone_control(self, serial: str, action: str, text: str = "") -> Tuple[bool, str]:
        devices = [d for d in self.list_devices() if d["authorized"]]
        if not serial:
            if not devices:
                return False, "Chưa có thiết bị Android nào được kết nối ADB."
            serial = devices[0]["serial"]

        KEY_MAP = {
            "home": "KEYCODE_HOME",
            "back": "KEYCODE_BACK",
            "recents": "KEYCODE_APP_SWITCH",
            "power": "KEYCODE_POWER",
            "vol_up": "KEYCODE_VOLUME_UP",
            "vol_down": "KEYCODE_VOLUME_DOWN",
            "mute": "KEYCODE_VOLUME_MUTE",
            "enter": "KEYCODE_ENTER",
        }
        act = (action or "").strip().lower()
        if act in KEY_MAP:
            ok, out = self._run_adb(["-s", serial, "shell", "input", "keyevent", KEY_MAP[act]], timeout=6.0)
            return ok, out or f"Đã gửi phím {act}"
        if act == "input_text" and text:
            safe_txt = text.replace(" ", "%s")
            ok, out = self._run_adb(["-s", serial, "shell", "input", "text", safe_txt], timeout=6.0)
            return ok, out or "Đã nhập văn bản lên điện thoại"
        return False, f"Lệnh không hợp lệ: {act}"
