"""Integrated 1-click remote HTTPS tunnel manager for cross-network access without port forwarding."""

import os
import platform
import re
import shutil
import stat
import subprocess
import threading
import time
import urllib.request
from pathlib import Path
from typing import Dict, Optional, Tuple

from . import PORT_MOBILE_HTTP
from .events import EventBus
from .qrcode_svg import generate_qr_svg

TRYCLOUDFLARE_RE = re.compile(r"https://[a-zA-Z0-9-]+\.trycloudflare\.com")

DOWNLOAD_URLS = {
    ("Windows", "AMD64"): "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe",
    ("Windows", "x86"): "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-386.exe",
    ("Darwin", "arm64"): "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-darwin-arm64.tgz",
    ("Darwin", "x86_64"): "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-darwin-amd64.tgz",
    ("Linux", "x86_64"): "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64",
    ("Linux", "aarch64"): "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64",
}


class RemoteTunnelManager:
    """Manages an on-demand encrypted HTTPS tunnel exposing the mobile portal over the Internet."""

    def __init__(self, app_root: Path, bus: EventBus, token_provider) -> None:
        self._app_root = app_root
        self._bus = bus
        self._token_provider = token_provider
        self._lock = threading.RLock()
        self._proc: Optional[subprocess.Popen] = None
        self._status = "stopped"  # stopped | downloading | starting | running | error
        self._public_base_url = ""
        self._error = ""

    def _bin_dir(self) -> Path:
        if os.name == "nt":
            base = os.environ.get("APPDATA") or str(Path.home())
            d = Path(base) / "LEHA_AirLink" / "bin"
        else:
            d = Path.home() / ".config" / "leha_airlink" / "bin"
        d.mkdir(parents=True, exist_ok=True)
        return d

    def _find_binary(self) -> Optional[str]:
        exe_name = "cloudflared.exe" if os.name == "nt" else "cloudflared"
        local_candidates = [
            self._app_root / "assets" / exe_name,
            self._app_root / exe_name,
            self._bin_dir() / exe_name,
        ]
        for c in local_candidates:
            if c.is_file():
                return str(c)
        found = shutil.which("cloudflared")
        return found

    def get_state(self) -> Dict:
        with self._lock:
            token = self._token_provider()
            full_url = f"{self._public_base_url}/?t={token}" if self._public_base_url else ""
            qr_svg = generate_qr_svg(full_url, fg="#0f172a", bg="#ffffff", border=2) if full_url else ""
            return {
                "status": self._status,
                "active": self._status == "running" and bool(full_url),
                "base_url": self._public_base_url,
                "url": full_url,
                "qr_svg": qr_svg,
                "error": self._error,
            }

    def _emit(self) -> None:
        self._bus.publish("tunnel_updated", self.get_state())

    def start_tunnel(self) -> Tuple[bool, str]:
        with self._lock:
            if self._status in {"downloading", "starting", "running"}:
                return True, "Tunnel is already active or starting."
            self._status = "starting"
            self._error = ""
            self._public_base_url = ""
        self._emit()
        threading.Thread(target=self._run_worker, name="leha-remote-tunnel", daemon=True).start()
        return True, "Starting remote HTTPS tunnel..."

    def stop_tunnel(self) -> Dict:
        with self._lock:
            proc = self._proc
            self._proc = None
            self._status = "stopped"
            self._public_base_url = ""
            self._error = ""
        if proc and proc.poll() is None:
            try:
                proc.terminate()
            except OSError:
                pass
        self._emit()
        return self.get_state()

    def _ensure_binary(self) -> Optional[str]:
        existing = self._find_binary()
        if existing:
            return existing

        sys_name = platform.system()
        arch = platform.machine()
        url = DOWNLOAD_URLS.get((sys_name, arch))
        if not url and sys_name == "Windows":
            url = DOWNLOAD_URLS[("Windows", "AMD64")]
        if not url:
            return None

        with self._lock:
            self._status = "downloading"
        self._emit()

        exe_name = "cloudflared.exe" if os.name == "nt" else "cloudflared"
        target = self._bin_dir() / exe_name
        tmp = target.with_suffix(".tmp")
        try:
            urllib.request.urlretrieve(url, tmp)
            if url.endswith(".tgz"):
                import tarfile

                with tarfile.open(tmp, "r:gz") as tf:
                    tf.extractall(self._bin_dir())
                tmp.unlink(missing_ok=True)
            else:
                os.replace(tmp, target)
            if os.name != "nt" and target.exists():
                target.chmod(target.stat().st_mode | stat.S_IEXEC)
            return str(target) if target.exists() else None
        except Exception as exc:
            with self._lock:
                self._error = f"Không tải được cloudflared: {exc}"
            return None

    def _run_worker(self) -> None:
        binary = self._ensure_binary()
        if not binary:
            with self._lock:
                self._status = "error"
                if not self._error:
                    self._error = "Không tìm thấy công cụ tunnel. Hãy kiểm tra kết nối Internet hoặc đặt cloudflared.exe vào thư mục assets/."
            self._emit()
            return

        with self._lock:
            self._status = "starting"
        self._emit()

        kwargs = {}
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)

        try:
            proc = subprocess.Popen(
                [binary, "tunnel", "--no-autoupdate", "--url", f"http://127.0.0.1:{PORT_MOBILE_HTTP}"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="ignore",
                **kwargs,
            )
            with self._lock:
                self._proc = proc

            deadline = time.time() + 30.0
            assert proc.stdout is not None
            for line in proc.stdout:
                m = TRYCLOUDFLARE_RE.search(line)
                if m:
                    with self._lock:
                        self._public_base_url = m.group(0)
                        self._status = "running"
                        self._error = ""
                    self._emit()
                elif time.time() > deadline and self._status != "running":
                    break

            proc.wait()
            with self._lock:
                if self._status != "stopped":
                    self._status = "error"
                    if not self._public_base_url:
                        self._error = "Không lấy được đường dẫn HTTPS từ xa. Hãy kiểm tra mạng Internet."
                    self._public_base_url = ""
                    self._proc = None
            self._emit()
        except Exception as exc:
            with self._lock:
                self._status = "error"
                self._error = str(exc)
                self._proc = None
            self._emit()
