"""Mobile HTTP bridge supporting QR transfers, Phone->PC File Explorer, and PC->Phone Folder Bridge."""

import datetime
import json
import mimetypes
import os
import re
import secrets
import threading
import time
import urllib.parse
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Dict, List, Optional

from . import PORT_MOBILE_HTTP
from .config import ConfigManager
from .events import EventBus
from .quick_share import QuickShareManager
from .fs_explorer import PCFileExplorer, PhoneExplorerHub
from .chat import ChatManager
from .extend_display import ExtendDisplayManager
from .flow_chat import FlowChatManager
from .mesh import MeshDeviceRegistry, OfflineQueueManager
from .remote_stream import (
    QUALITY_PRESETS,
    capture_remote_frame_jpeg,
    is_windows_admin,
    list_monitors,
    resolve_preset_fps,
)
from .pro_tools import (
    ClipboardSyncHub,
    capture_pc_screen_jpeg,
    execute_remote_app,
    execute_remote_input,
    execute_remote_pc_action,
    execute_remote_power,
    get_host_telemetry,
    get_local_mac,
    send_wol_magic_packet,
)
from .protocol import CHUNK_SIZE, tune_socket_for_speed
from .qrcode_svg import generate_qr_svg
from .transfer import TransferEngine
from .utils import get_local_ip, resolve_destination_path, sanitize_filename

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp"}
MEDIA_EXTS = IMAGE_EXTS | {".heic", ".heif", ".mp4", ".mov", ".m4v", ".avi", ".mkv"}
RANGE_RE = re.compile(r"bytes=(\d*)-(\d*)")


class MobileBridgeServer:
    """Hosts the responsive mobile web portal, PC explorer APIs, and phone folder bridge on TCP 53412."""

    def __init__(
        self,
        config: ConfigManager,
        bus: EventBus,
        transfer: TransferEngine,
        web_dir: Path,
        pc_explorer: PCFileExplorer,
        phone_hub: PhoneExplorerHub,
        clipboard_hub: ClipboardSyncHub,
        chat: ChatManager,
        mesh: MeshDeviceRegistry,
        offline_queue: OfflineQueueManager,
        extend_display: ExtendDisplayManager,
        flow_chat: FlowChatManager,
    ) -> None:
        self._config = config
        self._bus = bus
        self._transfer = transfer
        self._web_dir = web_dir
        self.quick_share = QuickShareManager(
            receive_dir_provider=lambda: Path(self._config.get("receive_dir")),
            on_dropzone_received=self._handle_dropzone_received,
        )
        self._assets_dir = web_dir.parent / "assets"
        self._pc_explorer = pc_explorer
        self._phone_hub = phone_hub
        self._clipboard = clipboard_hub
        self._chat = chat
        self._mesh = mesh
        self._offline = offline_queue
        self._extend = extend_display
        self._flow = flow_chat
        self._lock = threading.RLock()
        saved_tok = str(self._config.get("mobile_bridge_token") or "").strip()
        if not saved_tok:
            saved_tok = self._new_token()
            self._config.update({"mobile_bridge_token": saved_tok})
        self._token = saved_tok
        self._staged: Dict[str, Dict] = {}
        self._phones: Dict[str, Dict] = {}
        self._httpd: Optional[ThreadingHTTPServer] = None
        self._running = False
        self._listening = False

    def _handle_dropzone_received(self, dropzone: Dict, file_rec: Dict) -> None:
        self._bus.publish("dropzone_file_received", {"dropzone": dropzone, "file": file_rec})

    @property
    def is_listening(self) -> bool:
        return self._listening

    @property
    def token(self) -> str:
        with self._lock:
            return self._token

    @staticmethod
    def _new_token() -> str:
        return secrets.token_urlsafe(6).replace("-", "").replace("_", "")[:8].lower()

    def _apk_file(self) -> Optional[Path]:
        for name in ("LEHA_AirLink.apk", "LEHA_AirLink_v1.4.2.apk"):
            candidate = self._assets_dir / name
            if candidate.is_file():
                return candidate
        return None

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        bridge = self

        class BridgeHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def setup(self) -> None:
                tune_socket_for_speed(self.request)
                super().setup()

            def log_message(self, format: str, *args) -> None:
                return

            def _authorize(self, query: Dict[str, List[str]]) -> bool:
                if not bridge._config.get("mobile_bridge_enabled", True):
                    self._send_json(403, {"ok": False, "error": "Mobile bridge is paused on desktop."})
                    return False
                token = (query.get("t") or [""])[0]
                if token != bridge._token:
                    self._send_json(401, {"ok": False, "error": "Session token expired. Please rescan QR."})
                    return False
                bridge._touch_device(self.client_address[0], self.headers.get("User-Agent", ""))
                return True

            def _send_json(self, status: int, data: Dict) -> None:
                raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(raw)

            def _read_json(self) -> Dict:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0:
                    return {}
                return json.loads(self.rfile.read(length).decode("utf-8"))

            def _send_asset(self, filename: str, content_type: str) -> None:
                target = bridge._web_dir / filename
                if not target.is_file():
                    self._send_json(404, {"ok": False, "error": "Asset not found"})
                    return
                raw = target.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(raw.__len__()))
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                if parsed.path == "/logo.png":
                    wdir = getattr(bridge, "_web_dir", None)
                    cands = ([wdir / "logo.png", wdir.parent / "assets" / "leha_airlink.png"] if wdir else [])
                    for cand in cands:
                        if cand.is_file():
                            raw = cand.read_bytes()
                            self.send_response(200)
                            self.send_header("Content-Type", "image/png")
                            self.send_header("Content-Length", str(len(raw)))
                            self.end_headers()
                            self.wfile.write(raw)
                            return
                if parsed.path.startswith("/s/"):
                    parts = [p for p in parsed.path.split("/") if p]
                    if len(parts) >= 2:
                        sid = urllib.parse.unquote(parts[1])
                        qs = urllib.parse.parse_qs(parsed.query)
                        if len(parts) >= 3 and parts[2] == "download":
                            pin = (qs.get("pin") or [self.headers.get("X-Share-Pin") or ""])[0]
                            bridge.quick_share.stream_download(self, sid, supplied_pin=pin)
                            return
                        host_hdr = self.headers.get("Host") or ""
                        proto_hdr = self.headers.get("X-Forwarded-Proto") or ("https" if "trycloudflare" in host_hdr else "http")
                        base_u = f"{proto_hdr}://{host_hdr}" if host_hdr else ""
                        pin = (qs.get("pin") or [self.headers.get("X-Share-Pin") or ""])[0]
                        code, body = bridge.quick_share.render_page(sid, base_u, supplied_pin=pin)
                        self.send_response(code)
                        self.send_header("Content-Type", "text/html; charset=utf-8")
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return
                if parsed.path.startswith("/r/"):
                    parts = [p for p in parsed.path.split("/") if p]
                    if len(parts) >= 2:
                        dz_id = urllib.parse.unquote(parts[1])
                        host_hdr = self.headers.get("Host") or ""
                        proto_hdr = self.headers.get("X-Forwarded-Proto") or ("https" if "trycloudflare" in host_hdr else "http")
                        base_u = f"{proto_hdr}://{host_hdr}" if host_hdr else ""
                        code, body = bridge.quick_share.render_dropzone_page(dz_id, base_u)
                        self.send_response(code)
                        self.send_header("Content-Type", "text/html; charset=utf-8")
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return
                query = urllib.parse.parse_qs(parsed.query)

                if parsed.path == "/favicon.ico":
                    self._send_asset("favicon.ico", "image/x-icon")
                    return
                if parsed.path == "/logo.png":
                    self._send_asset("logo.png", "image/png")
                    return
                if parsed.path in {"/logo.svg", "/favicon.svg"}:
                    self._send_asset("logo.svg", "image/svg+xml")
                    return

                if parsed.path == "/manifest.json":
                    tok = (query.get("t") or [bridge._token])[0]
                    manifest = {
                        "name": "LEHA AirLink Mobile",
                        "short_name": "LEHA AirLink",
                        "start_url": f"/?t={tok}",
                        "display": "standalone",
                        "background_color": "#0f172a",
                        "theme_color": "#0d9488",
                        "icons": [
                            {"src": "/logo.png", "sizes": "512x512", "type": "image/png", "purpose": "any maskable"}
                        ],
                    }
                    raw = json.dumps(manifest).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/manifest+json; charset=utf-8")
                    self.send_header("Content-Length", str(len(raw)))
                    self.end_headers()
                    self.wfile.write(raw)
                    return

                if parsed.path == "/api/info":
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "pc_name": bridge._config.get("device_name", "LEHA Node"),
                            "mobile_enabled": bool(bridge._config.get("mobile_bridge_enabled", True)),
                            "pc_browse_enabled": bridge._pc_explorer.is_enabled(),
                            "remote_full_control": bool(bridge._config.get("remote_full_control", True)),
                            "mac": get_local_mac(),
                            "requires_token": True,
                        },
                    )
                    return

                if parsed.path == "/download/android-apk":
                    apk = bridge._apk_file()
                    if not apk:
                        self._send_json(404, {"ok": False, "error": "APK binary not present in assets folder."})
                        return
                    self._stream_file_with_range(apk, inline=False)
                    return

                if parsed.path in {"/", "/index.html"}:
                    if not self._authorize(query):
                        return
                    html = (bridge._web_dir / "mobile.html").read_text(encoding="utf-8")
                    html = html.replace("__PC_NAME__", bridge._config.get("device_name", "LEHA Node"))
                    html = html.replace("__TOKEN__", bridge._token)
                    raw = html.encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html; charset=utf-8")
                    self.send_header("Content-Length", str(len(raw)))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(raw)
                    return

                if parsed.path == "/api/files":
                    if not self._authorize(query):
                        return
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "pc_name": bridge._config.get("device_name"),
                            "pc_browse_enabled": bridge._pc_explorer.is_enabled(),
                            "remote_full_control": bool(bridge._config.get("remote_full_control", True)),
                            "mac": get_local_mac(),
                            "files": bridge.get_staged_files(),
                        },
                    )
                    return

                if parsed.path.startswith("/api/download/"):
                    if not self._authorize(query):
                        return
                    fid = parsed.path.split("/")[-1]
                    item = bridge.get_staged_file(fid)
                    if not item or not os.path.isfile(item["abs_path"]):
                        self._send_json(404, {"ok": False, "error": "File unavailable."})
                        return
                    self._stream_staged_download(item)
                    return

                # --- Phone -> PC File Explorer Endpoints ---
                if parsed.path == "/api/remote/monitors":
                    if not self._authorize(query):
                        return
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "monitors": list_monitors(),
                            "presets": QUALITY_PRESETS,
                            "is_admin": is_windows_admin(),
                        },
                    )
                    return

                if parsed.path == "/api/remote/screen":
                    if not self._authorize(query):
                        return
                    if not bridge._config.get("remote_full_control", True):
                        self._send_json(403, {"ok": False, "error": "Remote PC đang tắt."})
                        return
                    preset = (query.get("preset") or ["balanced"])[0]
                    mon_id = int((query.get("monitor") or ["0"])[0])
                    w = int(query["w"][0]) if "w" in query else None
                    q = int(query["q"][0]) if "q" in query else None
                    cursor = (query.get("cursor") or ["1"])[0] != "0"
                    jpg = capture_remote_frame_jpeg(
                        preset=preset,
                        monitor_id=mon_id,
                        max_width=w,
                        quality=q,
                        draw_cursor=cursor,
                    )
                    if not jpg:
                        self._send_json(503, {"ok": False, "error": "Không chụp được màn hình PC."})
                        return
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Content-Length", str(len(jpg)))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(jpg)
                    return

                if parsed.path == "/api/remote/mjpeg":
                    if not self._authorize(query):
                        return
                    if not bridge._config.get("remote_full_control", True):
                        self._send_json(403, {"ok": False, "error": "Remote PC đang tắt."})
                        return
                    preset = (query.get("preset") or ["balanced"])[0]
                    mon_id = int((query.get("monitor") or ["0"])[0])
                    cursor = (query.get("cursor") or ["1"])[0] != "0"
                    fps = max(4, min(30, int((query.get("fps") or [str(resolve_preset_fps(preset))])[0])))
                    frame_interval = 1.0 / float(fps)

                    self.send_response(200)
                    self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=lehafrm")
                    self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
                    self.send_header("Pragma", "no-cache")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    try:
                        while bridge._running and bridge._config.get("remote_full_control", True):
                            t0 = time.monotonic()
                            jpg = capture_remote_frame_jpeg(
                                preset=preset,
                                monitor_id=mon_id,
                                draw_cursor=cursor,
                            )
                            if jpg:
                                header = (
                                    b"--lehafrm\r\n"
                                    b"Content-Type: image/jpeg\r\n"
                                    + f"Content-Length: {len(jpg)}\r\n\r\n".encode("ascii")
                                )
                                self.wfile.write(header + jpg + b"\r\n")
                                self.wfile.flush()
                            elapsed = time.monotonic() - t0
                            if elapsed < frame_interval:
                                time.sleep(frame_interval - elapsed)
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        pass
                    return

                if parsed.path == "/api/mesh/devices":
                    if not self._authorize(query):
                        return
                    self._send_json(200, {"ok": True, "devices": bridge._mesh.list_devices(include_self=True)})
                    return

                if parsed.path == "/api/extend/status":
                    if not self._authorize(query):
                        return
                    self._send_json(200, {"ok": True, "extend": bridge._extend.get_status()})
                    return

                if parsed.path == "/api/offline/inbox":
                    if not self._authorize(query):
                        return
                    did = (query.get("device_id") or [""])[0]
                    items = bridge._offline.list_inbox_for_device(did) if did else []
                    self._send_json(200, {"ok": True, "items": items})
                    return

                if parsed.path.startswith("/api/offline/download/"):
                    if not self._authorize(query):
                        return
                    iid = parsed.path.split("/")[-1]
                    rec = bridge._offline.get_item_blob(iid)
                    if not rec:
                        self._send_json(404, {"ok": False, "error": "Offline file not found or already delivered."})
                        return
                    self._stream_file_with_range(Path(rec["blob_path"]), inline=False)
                    return

                if parsed.path == "/api/flow/messages":
                    if not self._authorize(query):
                        return
                    since = float((query.get("since") or ["0"])[0])
                    self._send_json(200, {"ok": True, "messages": bridge._flow.list_messages(since=since)})
                    return

                if parsed.path.startswith("/api/flow/file/"):
                    if not self._authorize(query):
                        return
                    mid = parsed.path.split("/")[-1]
                    att = bridge._flow.get_attachment(mid)
                    if not att:
                        self._send_json(404, {"ok": False, "error": "Flow attachment not found."})
                        return
                    inline = (query.get("inline") or ["0"])[0] == "1"
                    self._stream_file_with_range(att[0], inline=inline)
                    return

                if parsed.path == "/api/chat":
                    if not self._authorize(query):
                        return
                    msgs = bridge._chat.get_lan_channels().get("__lan_room__", [])
                    self._send_json(200, {"ok": True, "messages": msgs[-80:]})
                    return

                if parsed.path == "/api/remote/stats":
                    if not self._authorize(query):
                        return
                    self._send_json(200, {"ok": True, "stats": get_host_telemetry()})
                    return

                if parsed.path == "/api/clipboard":
                    if not self._authorize(query):
                        return
                    self._send_json(200, {"ok": True, "items": bridge._clipboard.list_items()})
                    return

                if parsed.path == "/api/pc/roots":
                    if not self._authorize(query):
                        return
                    if not bridge._pc_explorer.is_enabled():
                        self._send_json(403, {"ok": False, "error": "Tính năng duyệt máy tính đang tắt trên PC."})
                        return
                    self._send_json(200, {"ok": True, "roots": bridge._pc_explorer.get_roots()})
                    return

                if parsed.path == "/api/pc/list":
                    if not self._authorize(query):
                        return
                    req_path = (query.get("path") or [""])[0]
                    search_q = (query.get("q") or [""])[0]
                    res = bridge._pc_explorer.list_directory(req_path, search_q)
                    self._send_json(200 if res.get("ok") else 403, res)
                    return

                if parsed.path == "/api/pc/file":
                    if not self._authorize(query):
                        return
                    if not bridge._pc_explorer.is_enabled():
                        self._send_json(403, {"ok": False, "error": "PC browsing is disabled."})
                        return
                    req_path = (query.get("path") or [""])[0]
                    inline = (query.get("inline") or ["0"])[0] == "1"
                    target = bridge._pc_explorer.validate_path(req_path)
                    if not target or not target.is_file():
                        self._send_json(404, {"ok": False, "error": "File not found or outside allowed folders."})
                        return
                    self._stream_file_with_range(target, inline=inline)
                    return

                # --- PC -> Phone Browser Folder Bridge Command Long-Poll ---
                if parsed.path == "/api/phone/pull-push":
                    if not self._authorize(query):
                        return
                    cmd_id = (query.get("cmd_id") or [""])[0]
                    item = bridge._phone_hub.get_pending_push(cmd_id)
                    if not item or not os.path.isfile(item["abs_path"]):
                        self._send_json(404, {"ok": False, "error": "Push file expired or missing."})
                        return
                    self._stream_file_with_range(Path(item["abs_path"]), inline=False)
                    return

                if parsed.path == "/api/phone/commands":
                    if not self._authorize(query):
                        return
                    phone_id = (query.get("phone_id") or [""])[0]
                    if not phone_id:
                        self._send_json(400, {"ok": False, "error": "Missing phone_id"})
                        return
                    cmd = bridge._phone_hub.poll_browser_command(phone_id, timeout=18.0)
                    self._send_json(200, {"ok": True, "command": cmd})
                    return

                self._send_json(404, {"ok": False, "error": "Not found"})

            def _stream_file_with_range(self, fpath: Path, inline: bool = False) -> None:
                """Stream a PC file with full HTTP 206 Range support for video/audio seeking and fast download."""
                fsize = fpath.stat().st_size
                mime, _ = mimetypes.guess_type(str(fpath))
                mime = mime or "application/octet-stream"
                quoted_name = urllib.parse.quote(fpath.name)
                disposition = "inline" if inline else "attachment"

                start = 0
                end = fsize - 1
                status = 200
                range_hdr = self.headers.get("Range")
                if range_hdr and fsize > 0:
                    m = RANGE_RE.match(range_hdr.strip())
                    if m:
                        if m.group(1):
                            start = int(m.group(1))
                        if m.group(2):
                            end = min(fsize - 1, int(m.group(2)))
                        if start >= fsize or start > end:
                            self.send_response(416)
                            self.send_header("Content-Range", f"bytes */{fsize}")
                            self.send_header("Content-Length", "0")
                            self.end_headers()
                            return
                        status = 206

                length = max(0, (end - start) + 1) if fsize > 0 else 0
                self.send_response(status)
                self.send_header("Content-Type", mime)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Disposition", f"{disposition}; filename*=UTF-8''{quoted_name}")
                if status == 206:
                    self.send_header("Content-Range", f"bytes {start}-{end}/{fsize}")
                self.send_header("Content-Length", str(length))
                self.send_header("Cache-Control", "private, max-age=60" if inline else "no-store")
                self.end_headers()

                if length == 0:
                    return

                try:
                    with open(fpath, "rb") as fp:
                        fp.seek(start)
                        remaining = length
                        while remaining > 0:
                            chunk = fp.read(min(CHUNK_SIZE, remaining))
                            if not chunk:
                                break
                            self.wfile.write(chunk)
                            remaining -= len(chunk)
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass

            def _stream_staged_download(self, item: Dict) -> None:
                fpath = Path(item["abs_path"])
                fsize = fpath.stat().st_size
                mime, _ = mimetypes.guess_type(str(fpath))
                quoted_name = urllib.parse.quote(item["name"])

                tid = uuid.uuid4().hex[:12]
                started = time.time()
                bridge._transfer.register_transfer(
                    {
                        "id": tid,
                        "scope": "mobile",
                        "direction": "send",
                        "peer_name": f"Mobile ({self.client_address[0]})",
                        "peer_ip": self.client_address[0],
                        "label": item["name"],
                        "file_count": 1,
                        "total_bytes": fsize,
                        "transferred_bytes": 0,
                        "speed_bps": 0,
                        "progress": 0,
                        "status": "active",
                        "saved_path": str(fpath),
                        "saved_dir": str(fpath.parent),
                        "is_image": fpath.suffix.lower() in IMAGE_EXTS,
                        "error": "",
                        "created_at": started,
                    }
                )

                self.send_response(200)
                self.send_header("Content-Type", mime or "application/octet-stream")
                self.send_header("Content-Disposition", f"attachment; filename*=UTF-8''{quoted_name}")
                self.send_header("Content-Length", str(fsize))
                self.end_headers()

                sent = 0
                last_emit = 0.0
                try:
                    with open(fpath, "rb") as fp:
                        while True:
                            chunk = fp.read(CHUNK_SIZE)
                            if not chunk:
                                break
                            self.wfile.write(chunk)
                            sent += len(chunk)
                            now = time.time()
                            if now - last_emit >= 0.2:
                                elapsed = max(0.05, now - started)
                                pct = int((sent / fsize) * 100) if fsize else 100
                                bridge._transfer.update_transfer(
                                    tid,
                                    {
                                        "transferred_bytes": sent,
                                        "speed_bps": int(sent / elapsed),
                                        "progress": min(100, pct),
                                    },
                                )
                                last_emit = now
                    elapsed = max(0.05, time.time() - started)
                    bridge._transfer.update_transfer(
                        tid,
                        {
                            "transferred_bytes": fsize,
                            "speed_bps": int(fsize / elapsed),
                            "progress": 100,
                            "status": "completed",
                        },
                    )
                except Exception as exc:
                    bridge._transfer.update_transfer(tid, {"status": "error", "error": str(exc)})

            def do_PUT(self) -> None:
                self._dispatch_write()

            def do_POST(self) -> None:
                self._dispatch_write()

            def _dispatch_write(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                query = urllib.parse.parse_qs(parsed.query)

                if parsed.path.startswith("/r/"):
                    parts = [p for p in parsed.path.split("/") if p]
                    if len(parts) >= 3 and parts[2] == "upload":
                        dz_id = urllib.parse.unquote(parts[1])
                        status_code, payload = bridge.quick_share.handle_dropzone_upload(self, dz_id)
                        self._send_json(status_code, payload)
                        return

                if parsed.path == "/api/upload":
                    self._handle_upload(query, target_pc_dir=None)
                    return

                if parsed.path == "/api/pc/upload":
                    if not self._authorize(query):
                        return
                    if not bridge._pc_explorer.is_enabled():
                        self._send_json(403, {"ok": False, "error": "PC folder access is disabled."})
                        return
                    raw_dir = (query.get("dir") or [""])[0]
                    validated = bridge._pc_explorer.validate_path(raw_dir)
                    if not validated or not validated.is_dir():
                        self._send_json(400, {"ok": False, "error": "Target PC folder is invalid."})
                        return
                    self._handle_upload(query, target_pc_dir=validated, skip_auth=True)
                    return

                if parsed.path == "/api/flow/text":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    ua_label = bridge._detect_device_label(self.headers.get("User-Agent", ""))
                    sid = body.get("sender_id") or f"mob-{self.client_address[0]}"
                    sname = body.get("sender_name") or f"{ua_label} ({self.client_address[0]})"
                    stype = body.get("sender_type") or ("tablet" if "tab" in sname.lower() else "phone")
                    msg = bridge._flow.post_text(body.get("text", ""), sender_id=sid, sender_name=sname, sender_type=stype)
                    self._send_json(200 if msg else 400, {"ok": bool(msg), "message": msg, "messages": bridge._flow.list_messages()})
                    return

                if parsed.path == "/api/flow/upload":
                    if not self._authorize(query):
                        return
                    ua_label = bridge._detect_device_label(self.headers.get("User-Agent", ""))
                    sid = (query.get("sender_id") or [f"mob-{self.client_address[0]}"])[0]
                    sname = urllib.parse.unquote((query.get("sender_name") or [f"{ua_label} ({self.client_address[0]})"])[0])
                    stype = (query.get("sender_type") or ["tablet" if "tab" in sname.lower() else "phone"])[0]
                    fname = urllib.parse.unquote((query.get("name") or ["file.bin"])[0])
                    caption = urllib.parse.unquote((query.get("caption") or [""])[0])
                    total_len = int(self.headers.get("Content-Length", "0"))
                    st_code, payload = bridge._flow.post_stream_file(
                        filename=fname,
                        rfile=self.rfile,
                        total_len=total_len,
                        sender_id=sid,
                        sender_name=sname,
                        sender_type=stype,
                        caption=caption,
                    )
                    self._send_json(st_code, payload)
                    return

                if parsed.path == "/api/flow/delete":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    ok = bridge._flow.delete_message(body.get("id", ""))
                    self._send_json(200, {"ok": ok, "messages": bridge._flow.list_messages()})
                    return

                if parsed.path == "/api/pc/mkdir":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    res = bridge._pc_explorer.create_folder(body.get("dir", ""), body.get("name", ""))
                    self._send_json(200 if res.get("ok") else 400, res)
                    return

                if parsed.path == "/api/pc/rename":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    res = bridge._pc_explorer.rename_entry(body.get("path", ""), body.get("new_name", ""))
                    self._send_json(200 if res.get("ok") else 400, res)
                    return

                if parsed.path == "/api/pc/move":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    res = bridge._pc_explorer.move_entry(body.get("src", ""), body.get("dest_dir", ""))
                    self._send_json(200 if res.get("ok") else 400, res)
                    return

                if parsed.path == "/api/pc/copy":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    res = bridge._pc_explorer.copy_entry(body.get("src", ""), body.get("dest_dir", ""))
                    self._send_json(200 if res.get("ok") else 400, res)
                    return

                if parsed.path == "/api/pc/delete":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    res = bridge._pc_explorer.delete_entry(body.get("path", ""), use_trash=bool(body.get("use_trash", True)))
                    self._send_json(200 if res.get("ok") else 400, res)
                    return

                if parsed.path == "/api/chat":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    txt = (body.get("text") or "").strip()
                    if not txt:
                        self._send_json(400, {"ok": False, "error": "Tin nhắn trống."})
                        return
                    ua_label = bridge._detect_device_label(self.headers.get("User-Agent", ""))
                    bridge._chat.handle_incoming_group_chat(
                        {
                            "msg_id": uuid.uuid4().hex,
                            "device_id": f"mob-{self.client_address[0]}",
                            "sender_name": f"{ua_label} ({self.client_address[0]})",
                            "text": txt,
                            "timestamp": time.time(),
                            "pin_digest": "",
                        }
                    )
                    msgs = bridge._chat.get_lan_channels().get("__lan_room__", [])
                    self._send_json(200, {"ok": True, "messages": msgs[-80:]})
                    return

                if parsed.path == "/api/clipboard":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    ua_label = bridge._detect_device_label(self.headers.get("User-Agent", ""))
                    entry = bridge._clipboard.push_text(
                        body.get("text", ""),
                        source=f"{ua_label} ({self.client_address[0]})",
                        write_to_pc_os=True,
                    )
                    self._send_json(200 if entry else 400, {"ok": bool(entry), "item": entry, "items": bridge._clipboard.list_items()})
                    return

                if parsed.path == "/api/remote/input":
                    if not self._authorize(query):
                        return
                    if not bridge._config.get("remote_full_control", True):
                        self._send_json(403, {"ok": False, "error": "Remote PC đang tắt trên máy tính."})
                        return
                    body = self._read_json()
                    ok, msg = execute_remote_input(body)
                    self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                    return

                if parsed.path == "/api/remote/power":
                    if not self._authorize(query):
                        return
                    if not bridge._config.get("remote_full_control", True):
                        self._send_json(403, {"ok": False, "error": "Remote PC đang tắt trên máy tính."})
                        return
                    body = self._read_json()
                    ok, msg = execute_remote_power(body.get("action", ""))
                    self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                    return

                if parsed.path == "/api/remote/app":
                    if not self._authorize(query):
                        return
                    if not bridge._config.get("remote_full_control", True):
                        self._send_json(403, {"ok": False, "error": "Remote PC đang tắt trên máy tính."})
                        return
                    body = self._read_json()
                    ok, msg = execute_remote_app(body.get("action", ""), body.get("target", ""))
                    self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                    return

                if parsed.path == "/api/wol":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    ok, msg = send_wol_magic_packet(body.get("mac", ""), body.get("broadcast", ""))
                    self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                    return

                if parsed.path == "/api/mobile/ack-download":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    fid = body.get("file_id", "")
                    if fid:
                        bridge.remove_staged_file(fid)
                    self._send_json(200, {"ok": True})
                    return

                if parsed.path == "/api/remote-control":
                    if not self._authorize(query):
                        return
                    if not bridge._config.get("remote_control_enabled", True):
                        self._send_json(403, {"ok": False, "error": "Điều khiển từ xa đang bị tắt trên PC."})
                        return
                    body = self._read_json()
                    ok, msg = execute_remote_pc_action(body.get("action", ""))
                    self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                    return

                if parsed.path == "/api/phone/index":
                    if not self._authorize(query):
                        return
                    try:
                        body = self._read_json()
                        phone_id = body.get("phone_id") or f"mob-{self.client_address[0].replace('.', '-')}"
                        ua_label = bridge._detect_device_label(self.headers.get("User-Agent", ""))
                        dev_name = body.get("device_name") or f"{ua_label} ({self.client_address[0]})"
                        root_label = body.get("root_label") or "Thư mục điện thoại"
                        entries = body.get("entries") or []
                        res = bridge._phone_hub.register_browser_index(
                            phone_id=phone_id,
                            device_name=dev_name,
                            ip=self.client_address[0],
                            root_label=root_label,
                            entries=entries,
                            writable=bool(body.get("writable", False)),
                        )
                        self._send_json(200, res)
                    except Exception as exc:
                        self._send_json(400, {"ok": False, "error": str(exc)})
                    return

                if parsed.path == "/api/phone/push-ack":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    bridge._phone_hub.ack_browser_push(
                        body.get("cmd_id", ""),
                        bool(body.get("ok", True)),
                        body.get("detail", ""),
                    )
                    self._send_json(200, {"ok": True})
                    return

                if parsed.path == "/api/mesh/register":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    pid = body.get("device_id") or f"android-{self.client_address[0]}"
                    name = body.get("name") or f"Android ({self.client_address[0]})"
                    dtype = body.get("device_type") or ("tablet" if "tab" in name.lower() else "phone")
                    port = int(body.get("port", 53413))
                    screen_on = bool(body.get("remote_screen_active", False))
                    rec = bridge._mesh.upsert_device(
                        device_id=pid,
                        name=name,
                        device_type=dtype,
                        ip=self.client_address[0],
                        os_name=body.get("os", "Android"),
                        agent_port=port,
                        mac=body.get("mac", ""),
                        online=True,
                        remote_screen_active=screen_on,
                    )
                    if body.get("agent_active", False):
                        bridge._phone_hub.register_native_agent(pid, name, self.client_address[0], port)
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "device": rec,
                            "devices": bridge._mesh.list_devices(include_self=True),
                            "inbox": bridge._offline.list_inbox_for_device(pid),
                        },
                    )
                    return

                if parsed.path == "/api/offline/enqueue":
                    if not self._authorize(query):
                        return
                    target_id = (query.get("target_id") or [""])[0]
                    target_name = urllib.parse.unquote((query.get("target_name") or [target_id])[0])
                    sender_id = (query.get("sender_id") or [f"mob-{self.client_address[0]}"])[0]
                    sender_name = urllib.parse.unquote((query.get("sender_name") or [self.client_address[0]])[0])
                    fname = urllib.parse.unquote((query.get("name") or ["file.bin"])[0])
                    total_len = int(self.headers.get("Content-Length", "0"))
                    st_code, payload = bridge._offline.enqueue_stream(
                        target_id, target_name, sender_id, sender_name, fname, self.rfile, total_len
                    )
                    self._send_json(st_code, payload)
                    return

                if parsed.path == "/api/offline/ack":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    ok = bridge._offline.mark_delivered(body.get("id", ""))
                    self._send_json(200, {"ok": ok})
                    return

                if parsed.path == "/api/phone/register-agent":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    pid = body.get("device_id") or f"android-{self.client_address[0]}"
                    name = body.get("name") or f"Android ({self.client_address[0]})"
                    port = int(body.get("port", 53413))
                    bridge._phone_hub.register_native_agent(pid, name, self.client_address[0], port)
                    dtype = body.get("device_type") or ("tablet" if "tab" in name.lower() else "phone")
                    bridge._mesh.upsert_device(
                        device_id=pid,
                        name=name,
                        device_type=dtype,
                        ip=self.client_address[0],
                        os_name="Android",
                        agent_port=port,
                        online=True,
                        remote_screen_active=bool(body.get("remote_screen_active", False)),
                    )
                    self._send_json(200, {"ok": True, "device_id": pid})
                    return

                if parsed.path == "/api/phone/unshare":
                    if not self._authorize(query):
                        return
                    body = self._read_json()
                    phone_id = body.get("phone_id", "")
                    if phone_id:
                        bridge._phone_hub.unregister_browser_device(phone_id)
                    self._send_json(200, {"ok": True})
                    return

                if parsed.path == "/api/phone/fulfill":
                    if not self._authorize(query):
                        return
                    cmd_id = (query.get("cmd_id") or [""])[0]
                    total_len = int(self.headers.get("Content-Length", "0"))
                    status, resp = bridge._phone_hub.fulfill_browser_command(cmd_id, self.rfile, total_len)
                    self._send_json(status, resp)
                    return

                self._send_json(404, {"ok": False, "error": "Not found"})

            def _handle_upload(
                self,
                query: Dict[str, List[str]],
                target_pc_dir: Optional[Path] = None,
                skip_auth: bool = False,
            ) -> None:
                if not skip_auth and not self._authorize(query):
                    return

                raw_name = (query.get("name") or ["upload.bin"])[0]
                mode = (query.get("mode") or ["file"])[0]
                safe_name = sanitize_filename(urllib.parse.unquote(raw_name))
                total_len = int(self.headers.get("Content-Length", "0"))
                if total_len < 0:
                    self._send_json(400, {"ok": False, "error": "Invalid Content-Length."})
                    return

                ext = Path(safe_name).suffix.lower()
                now_dt = datetime.datetime.now()
                if target_pc_dir is not None:
                    base = target_pc_dir
                else:
                    separate_media = bool(bridge._config.get("separate_mobile_media", False))
                    if separate_media and (mode == "media" or ext in MEDIA_EXTS):
                        base = Path(bridge._config.get("media_sync_dir")) / self.client_address[0].replace(".", "_") / now_dt.strftime("%Y-%m")
                    else:
                        base = Path(bridge._config.get("receive_dir")) / "Mobile" / now_dt.strftime("%Y-%m-%d")

                policy = bridge._config.get("duplicate_policy", "rename")
                dest_path, action = resolve_destination_path(base, safe_name, policy)
                is_img = ext in IMAGE_EXTS

                tid = uuid.uuid4().hex[:12]
                started = time.time()
                bridge._transfer.register_transfer(
                    {
                        "id": tid,
                        "scope": "mobile",
                        "direction": "receive",
                        "peer_name": f"Mobile ({self.client_address[0]})",
                        "peer_ip": self.client_address[0],
                        "label": dest_path.name if dest_path else safe_name,
                        "file_count": 1,
                        "total_bytes": total_len,
                        "transferred_bytes": 0,
                        "speed_bps": 0,
                        "progress": 0,
                        "status": "active",
                        "saved_path": str(dest_path) if dest_path else "",
                        "saved_dir": str(dest_path.parent) if dest_path else str(base),
                        "is_image": is_img,
                        "error": "",
                        "created_at": started,
                    }
                )

                remaining = total_len
                received = 0
                last_emit = 0.0
                try:
                    if dest_path is None:
                        while remaining > 0:
                            chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                            if not chunk:
                                break
                            remaining -= len(chunk)
                            received += len(chunk)
                        bridge._transfer.update_transfer(
                            tid, {"transferred_bytes": total_len, "progress": 100, "status": "skipped"}
                        )
                        self._send_json(200, {"ok": True, "action": "skipped", "saved_as": safe_name})
                        return

                    tmp_path = dest_path.with_name(dest_path.name + ".airlink_part")
                    with open(tmp_path, "wb") as fp:
                        while remaining > 0:
                            chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                            if not chunk:
                                raise ConnectionError("Mobile upload stream interrupted.")
                            fp.write(chunk)
                            remaining -= len(chunk)
                            received += len(chunk)
                            now = time.time()
                            if now - last_emit >= 0.15:
                                elapsed = max(0.05, now - started)
                                pct = int((received / total_len) * 100) if total_len else 100
                                bridge._transfer.update_transfer(
                                    tid,
                                    {
                                        "transferred_bytes": received,
                                        "speed_bps": int(received / elapsed),
                                        "progress": min(100, pct),
                                    },
                                )
                                last_emit = now
                    os.replace(tmp_path, dest_path)
                    elapsed = max(0.05, time.time() - started)
                    bridge._transfer.update_transfer(
                        tid,
                        {
                            "transferred_bytes": total_len,
                            "speed_bps": int(total_len / elapsed),
                            "progress": 100,
                            "status": "completed",
                            "saved_path": str(dest_path),
                            "saved_dir": str(dest_path.parent),
                        },
                    )
                    self._send_json(
                        200,
                        {"ok": True, "action": action, "saved_as": dest_path.name, "saved_dir": str(dest_path.parent)},
                    )
                except Exception as exc:
                    bridge._transfer.update_transfer(tid, {"status": "error", "error": str(exc)})
                    self._send_json(500, {"ok": False, "error": str(exc)})

        try:
            self._httpd = ThreadingHTTPServer(("0.0.0.0", PORT_MOBILE_HTTP), BridgeHandler)
            self._httpd.daemon_threads = True
            self._listening = True
            threading.Thread(target=self._httpd.serve_forever, name="leha-mobile-http", daemon=True).start()
        except OSError:
            self._running = False
            self._listening = False

    def stop(self) -> None:
        self._running = False
        self._listening = False
        if self._httpd:
            try:
                self._httpd.shutdown()
                self._httpd.server_close()
            except Exception:
                pass

    @staticmethod
    def _detect_device_label(ua: str) -> str:
        ua_l = ua.lower()
        if "lehaairlinkandroid" in ua_l:
            return "Android App"
        if "iphone" in ua_l:
            return "iPhone"
        if "ipad" in ua_l:
            return "iPad"
        if "android" in ua_l:
            return "Android"
        return "Mobile"

    def _touch_device(self, ip: str, ua: str) -> None:
        dtype = self._detect_device_label(ua)
        with self._lock:
            self._phones[ip] = {"ip": ip, "device_type": dtype, "last_seen": time.time()}
            phones = list(self._phones.values())
        self._bus.publish("phones_updated", {"phones": phones})

    def get_connected_phones(self) -> List[Dict]:
        now = time.time()
        with self._lock:
            return [p for p in self._phones.values() if now - p["last_seen"] < 900]

    def rotate_token(self) -> Dict:
        with self._lock:
            self._token = self._new_token()
            self._config.update({"mobile_bridge_token": self._token})
        info = self.get_bridge_info()
        self._bus.publish("mobile_info_updated", info)
        return info

    def get_bridge_info(self) -> Dict:
        ip = get_local_ip()
        url = f"http://{ip}:{PORT_MOBILE_HTTP}/?t={self._token}"
        svg = generate_qr_svg(url, fg="#0f172a", bg="#ffffff", border=2)
        apk = self._apk_file()
        return {
            "enabled": bool(self._config.get("mobile_bridge_enabled", True)),
            "pc_browse_enabled": self._pc_explorer.is_enabled(),
            "url": url,
            "token": self._token,
            "qr_svg": svg,
            "receive_folder": str(Path(self._config.get("receive_dir")) / "Mobile"),
            "media_folder": str(Path(self._config.get("media_sync_dir"))),
            "separate_mobile_media": bool(self._config.get("separate_mobile_media", False)),
            "apk_available": apk is not None,
            "apk_url": f"http://{ip}:{PORT_MOBILE_HTTP}/download/android-apk" if apk else "",
            "staged_files": self.get_staged_files(),
            "phones": self.get_connected_phones(),
        }

    def stage_paths(self, paths: List[str]) -> List[Dict]:
        with self._lock:
            for raw in paths:
                p = Path(raw)
                if p.is_file():
                    fid = uuid.uuid4().hex[:10]
                    self._staged[fid] = {
                        "id": fid,
                        "name": p.name,
                        "abs_path": str(p),
                        "size": p.stat().st_size,
                        "added_at": time.time(),
                    }
                elif p.is_dir():
                    for dp, _, fns in os.walk(p):
                        for fn in fns:
                            fp = Path(dp) / fn
                            fid = uuid.uuid4().hex[:10]
                            self._staged[fid] = {
                                "id": fid,
                                "name": fp.name,
                                "abs_path": str(fp),
                                "size": fp.stat().st_size,
                                "added_at": time.time(),
                            }
            files = self.get_staged_files()
        self._bus.publish("staged_files_updated", {"staged_files": files})
        return files

    def remove_staged_file(self, file_id: str) -> List[Dict]:
        with self._lock:
            self._staged.pop(file_id, None)
            files = self.get_staged_files()
        self._bus.publish("staged_files_updated", {"staged_files": files})
        return files

    def get_staged_files(self) -> List[Dict]:
        with self._lock:
            valid = []
            stale = []
            for fid, item in self._staged.items():
                if os.path.isfile(item["abs_path"]):
                    valid.append(
                        {"id": item["id"], "name": item["name"], "size": item["size"], "added_at": item["added_at"]}
                    )
                else:
                    stale.append(fid)
            for fid in stale:
                del self._staged[fid]
            return valid

    def get_staged_file(self, file_id: str) -> Optional[Dict]:
        with self._lock:
            item = self._staged.get(file_id)
            return dict(item) if item else None
