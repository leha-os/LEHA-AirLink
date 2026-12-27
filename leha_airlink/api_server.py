"""Loopback HTTP API, static asset host, image preview streamer, and SSE hub for desktop UI."""

import json
import mimetypes
import os
import queue
import tempfile
import threading
import urllib.parse
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Callable, Dict, List, Optional

from . import (
    PORT_DISCOVERY_UDP,
    PORT_MOBILE_HTTP,
    PORT_RELAY_DEFAULT,
    PORT_TRANSFER_TCP,
    PORT_UI_HTTP,
    __app_name__,
    __author__,
    __copyright__,
    __license__,
    __version__,
)
from .chat import ChatManager
from .config import ConfigManager
from .discovery import PeerDiscovery
from .events import EventBus
from .extend_display import ExtendDisplayManager
from .flow_chat import FlowChatManager
from .fs_explorer import PCFileExplorer, PhoneExplorerHub
from .mesh import MeshDeviceRegistry, OfflineQueueManager
from .mobile_server import MobileBridgeServer
from .phone_mirror import PhoneMirrorManager
from .pro_tools import ClipboardSyncHub, capture_pc_screenshot, get_host_telemetry, normalize_mac, send_wol_magic_packet
from .remote_stream import is_windows_admin, relaunch_as_admin
from .tunnel import RemoteTunnelManager
from .protocol import CHUNK_SIZE
from .transfer import TransferEngine
from .utils import (
    check_windows_firewall_status,
    check_windows_share_menu_status,
    get_system_info,
    open_file_in_os,
    open_folder_in_os,
    open_windows_firewall_ports,
    pick_files_dialog,
    pick_files_dialog_ex,
    pick_folder_dialog,
    pick_folder_dialog_ex,
    sanitize_relative_path,
    read_clipboard_files,
    sanitize_filename,
    set_windows_share_menu,
    set_windows_startup,
)

TEXT_MIMES = {
    "text/html",
    "text/css",
    "application/javascript",
    "text/javascript",
    "image/svg+xml",
    "application/json",
    "application/manifest+json",
}


class LocalAPIServer:
    """Serves the LEHA AirLink desktop shell and local control APIs on 127.0.0.1."""

    def __init__(
        self,
        config: ConfigManager,
        bus: EventBus,
        discovery: PeerDiscovery,
        transfer: TransferEngine,
        chat: ChatManager,
        mobile: MobileBridgeServer,
        pc_explorer: PCFileExplorer,
        phone_hub: PhoneExplorerHub,
        clipboard_hub: ClipboardSyncHub,
        tunnel: RemoteTunnelManager,
        mirror: PhoneMirrorManager,
        mesh: MeshDeviceRegistry,
        offline_queue: OfflineQueueManager,
        extend_display: ExtendDisplayManager,
        flow_chat: FlowChatManager,
        web_dir: Path,
        on_shutdown: Callable[[], None],
        on_focus_window: Optional[Callable[[], None]] = None,
    ) -> None:
        self._config = config
        self._bus = bus
        self._discovery = discovery
        self._transfer = transfer
        self._chat = chat
        self._mobile = mobile
        self._pc_explorer = pc_explorer
        self._phone_hub = phone_hub
        self._clipboard = clipboard_hub
        self._tunnel = tunnel
        self._mirror = mirror
        self._mesh = mesh
        self._offline = offline_queue
        self._extend = extend_display
        self._flow = flow_chat
        self._web_dir = web_dir
        self._app_root = web_dir.parent
        self._on_shutdown = on_shutdown
        self._on_focus_window = on_focus_window
        self._httpd: Optional[ThreadingHTTPServer] = None
        self._temp_drop_dir = Path(tempfile.gettempdir()) / "leha_airlink_staging"
        self._temp_drop_dir.mkdir(parents=True, exist_ok=True)
        self._port = PORT_UI_HTTP
        self._pending_shared_items: List[Dict] = []
        self._share_lock = threading.Lock()

    @property
    def port(self) -> int:
        return self._port

    def enqueue_shared_paths(self, paths: List[str]) -> List[Dict]:
        """Accept files/folders from OS Share/Context menu, stage for mobile, and notify UI."""
        items = self._describe_paths(paths)
        if not items:
            return []
        valid_paths = [it["path"] for it in items]
        self._mobile.stage_paths(valid_paths)
        with self._share_lock:
            self._pending_shared_items.extend(items)
        self._bus.publish("share_enqueued", {"items": items})
        if self._on_focus_window:
            threading.Thread(target=self._on_focus_window, daemon=True).start()
        return items

    def pop_pending_shared_items(self) -> List[Dict]:
        with self._share_lock:
            out = list(self._pending_shared_items)
            self._pending_shared_items.clear()
            return out

    def get_diagnostics(self) -> Dict:
        return {
            "udp_discovery": {"port": PORT_DISCOVERY_UDP, "active": self._discovery.is_listening},
            "tcp_transfer": {"port": PORT_TRANSFER_TCP, "active": self._transfer.is_listening},
            "mobile_http": {"port": PORT_MOBILE_HTTP, "active": self._mobile.is_listening},
            "local_ui": {"port": self._port, "active": True},
            "firewall_open": check_windows_firewall_status(),
            "windows_share_installed": check_windows_share_menu_status(),
            "is_admin": is_windows_admin(),
            "system": get_system_info(),
        }

    def start(self) -> int:
        api = self

        class UIHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, format: str, *args) -> None:
                return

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

            def _serve_static(self, rel_path: str) -> None:
                clean = rel_path.lstrip("/") or "index.html"
                target = (api._web_dir / clean).resolve()
                if not str(target).startswith(str(api._web_dir.resolve())) or not target.is_file():
                    self._send_json(404, {"ok": False, "error": "Asset not found"})
                    return
                mime, _ = mimetypes.guess_type(str(target))
                suffix = target.suffix.lower()
                if suffix == ".ico":
                    mime = "image/x-icon"
                elif suffix == ".svg":
                    mime = "image/svg+xml"
                elif suffix == ".json":
                    mime = "application/manifest+json"
                mime = mime or "application/octet-stream"
                content_type = f"{mime}; charset=utf-8" if mime in TEXT_MIMES else mime

                raw = target.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                path = parsed.path

                if path == "/api/events":
                    self._handle_sse()
                    return

                if path == "/api/bootstrap":
                    self._send_json(
                        200,
                        {
                            "app": {
                                "name": __app_name__,
                                "version": __version__,
                                "author": __author__,
                                "license": __license__,
                                "copyright": __copyright__,
                                "ports": {
                                    "udp": PORT_DISCOVERY_UDP,
                                    "tcp": PORT_TRANSFER_TCP,
                                    "mobile": PORT_MOBILE_HTTP,
                                    "relay": PORT_RELAY_DEFAULT,
                                },
                            },
                            "diagnostics": api.get_diagnostics(),
                            "config": api._config.get_all(),
                            "peers": api._discovery.get_peers(),
                            "transfers": api._transfer.list_transfers(),
                            "mobile": api._mobile.get_bridge_info(),
                            "chat_lan": api._chat.get_lan_channels(),
                            "chat_remote": api._chat.get_remote_state(),
                            "phone_fs_devices": api._phone_hub.list_devices(),
                            "clipboard": api._clipboard.list_items(),
                            "tunnel": api._tunnel.get_state(),
                            "mirror": api._mirror.get_state(),
                            "telemetry": get_host_telemetry(),
                            "wol_hosts": api._config.get("known_wol_hosts", []),
                            "mesh_devices": api._mesh.list_devices(include_self=True),
                            "offline_queue": api._offline.list_queue(),
                            "extend": api._extend.get_status(),
                            "flow_messages": api._flow.list_messages(),
                            "shared_items": api.pop_pending_shared_items(),
                        },
                    )
                    return

                if path == "/api/state":
                    self._send_json(
                        200,
                        {
                            "peers": api._discovery.get_peers(),
                            "transfers": api._transfer.list_transfers(),
                            "mobile": api._mobile.get_bridge_info(),
                            "phone_fs_devices": api._phone_hub.list_devices(),
                            "clipboard": api._clipboard.list_items(),
                            "tunnel": api._tunnel.get_state(),
                            "mesh_devices": api._mesh.list_devices(include_self=True),
                            "offline_queue": api._offline.list_queue(),
                            "flow_messages": api._flow.list_messages(),
                            "shared_items": api.pop_pending_shared_items(),
                        },
                    )
                    return

                if path == "/api/phone-fs/devices":
                    self._send_json(200, {"ok": True, "devices": api._phone_hub.list_devices()})
                    return

                if path == "/api/phone-fs/list":
                    qs = urllib.parse.parse_qs(parsed.query)
                    pid = (qs.get("phone_id") or [""])[0]
                    sub = (qs.get("path") or [""])[0]
                    q_str = (qs.get("q") or [""])[0]
                    res = api._phone_hub.list_phone_dir(pid, sub, q_str)
                    self._send_json(200 if res.get("ok") else 404, res)
                    return

                if path == "/api/phone-fs/preview":
                    qs = urllib.parse.parse_qs(parsed.query)
                    pid = (qs.get("phone_id") or [""])[0]
                    rel = (qs.get("path") or [""])[0]
                    res = api._phone_hub.pull_file_from_phone(pid, rel, mode="preview", timeout=35.0)
                    if not res.get("ok") or not res.get("path"):
                        self._send_json(502, res)
                        return
                    fpath = Path(res["path"])
                    mime, _ = mimetypes.guess_type(str(fpath))
                    raw = fpath.read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", mime or "application/octet-stream")
                    self.send_header("Content-Length", str(len(raw)))
                    self.send_header("Cache-Control", "private, max-age=120")
                    self.end_headers()
                    self.wfile.write(raw)
                    return

                if path.startswith("/api/preview/"):
                    tid = path.split("/")[-1]
                    rec = api._transfer.get_transfer(tid)
                    if not rec or not rec.get("saved_path") or not rec.get("is_image"):
                        self._send_json(404, {"ok": False, "error": "Preview unavailable"})
                        return
                    fpath = Path(rec["saved_path"])
                    if not fpath.is_file():
                        self._send_json(404, {"ok": False, "error": "File not found"})
                        return
                    mime, _ = mimetypes.guess_type(str(fpath))
                    raw = fpath.read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", mime or "image/jpeg")
                    self.send_header("Content-Length", str(len(raw)))
                    self.send_header("Cache-Control", "private, max-age=300")
                    self.end_headers()
                    self.wfile.write(raw)
                    return

                if path == "/api/flow/messages":
                    self._send_json(200, {"ok": True, "messages": api._flow.list_messages()})
                    return

                if path.startswith("/api/flow/file/"):
                    mid = path.split("/")[-1]
                    qs = urllib.parse.parse_qs(parsed.query)
                    inline = (qs.get("inline") or ["0"])[0] == "1"
                    att = api._flow.get_attachment(mid)
                    if not att:
                        self._send_json(404, {"ok": False, "error": "Attachment not found"})
                        return
                    fpath, fname, mime = att
                    raw = fpath.read_bytes()
                    disp = "inline" if inline else "attachment"
                    quoted = urllib.parse.quote(fname)
                    self.send_response(200)
                    self.send_header("Content-Type", mime)
                    self.send_header("Content-Disposition", f"{disp}; filename*=UTF-8''{quoted}")
                    self.send_header("Content-Length", str(len(raw)))
                    self.send_header("Cache-Control", "private, max-age=120")
                    self.end_headers()
                    self.wfile.write(raw)
                    return

                if path == "/api/mesh/devices":
                    self._send_json(200, {"ok": True, "devices": api._mesh.list_devices(include_self=True)})
                    return

                if path == "/api/offline/queue":
                    self._send_json(200, {"ok": True, "items": api._offline.list_queue()})
                    return

                if path == "/api/extend/status":
                    self._send_json(200, {"ok": True, "extend": api._extend.get_status()})
                    return

                if path == "/api/android-remote/mjpeg":
                    qs = urllib.parse.parse_qs(parsed.query)
                    did = (qs.get("device_id") or [""])[0]
                    dev = api._mesh.get_device(did)
                    if not dev or not dev.get("ip"):
                        self._send_json(404, {"ok": False, "error": "Device not found"})
                        return
                    port = int(dev.get("agent_port") or 53413)
                    target_url = f"http://{dev['ip']}:{port}/api/remote/mjpeg"
                    try:
                        import urllib.request as _ur
                        with _ur.urlopen(target_url, timeout=10) as upstream:
                            self.send_response(200)
                            self.send_header("Content-Type", upstream.headers.get("Content-Type", "multipart/x-mixed-replace; boundary=lehafrm"))
                            self.send_header("Cache-Control", "no-store")
                            self.end_headers()
                            while True:
                                chunk = upstream.read(32768)
                                if not chunk:
                                    break
                                self.wfile.write(chunk)
                                self.wfile.flush()
                    except Exception:
                        pass
                    return

                if path == "/api/remote/stats":
                    self._send_json(200, {"ok": True, "telemetry": get_host_telemetry()})
                    return

                if path == "/api/mirror/state":
                    self._send_json(200, api._mirror.get_state())
                    return

                if path == "/api/diagnostics":
                    self._send_json(200, api.get_diagnostics())
                    return

                if path == "/api/quick-share/list":
                    tun = getattr(api, "_tunnel", None)
                    tstate = tun.get_state() if tun else {}
                    binfo = api._mobile.get_bridge_info()
                    lan_base = f"http://{binfo.get('ip', '127.0.0.1')}:{binfo.get('port', 53412)}"
                    pub_base = tstate.get("base_url", "")
                    active_base = pub_base or lan_base
                    shares = []
                    for it in api._mobile.quick_share.list_shares():
                        link = f"{active_base}/s/{it['id']}"
                        it["url"] = link
                        it["lan_url"] = f"{lan_base}/s/{it['id']}"
                        it["public_url"] = f"{pub_base}/s/{it['id']}" if pub_base else ""
                        it["qr_svg"] = api._mobile.quick_share.build_qr_svg(link)
                        shares.append(it)
                    dropzones = []
                    for dz in api._mobile.quick_share.list_dropzones():
                        link = f"{active_base}/r/{dz['id']}"
                        dz["url"] = link
                        dz["lan_url"] = f"{lan_base}/r/{dz['id']}"
                        dz["public_url"] = f"{pub_base}/r/{dz['id']}" if pub_base else ""
                        dz["qr_svg"] = api._mobile.quick_share.build_qr_svg(link)
                        dropzones.append(dz)
                    self._send_json(200, {
                        "ok": True,
                        "items": shares,
                        "dropzones": dropzones,
                        "public_base": pub_base,
                        "tunnel_status": tstate.get("status", "stopped"),
                        "tunnel_error": tstate.get("error", ""),
                        "lan_base": lan_base,
                    })
                    return
                if path == "/api/mobile/info":
                    self._send_json(200, api._mobile.get_bridge_info())
                    return

                if path.startswith("/api/"):
                    self._send_json(404, {"ok": False, "error": "Unknown API route"})
                    return

                self._serve_static(path)

            def _handle_sse(self) -> None:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "keep-alive")
                self.send_header("X-Accel-Buffering", "no")
                self.end_headers()

                q = api._bus.subscribe()
                try:
                    self.wfile.write(b": connected\n\n")
                    self.wfile.flush()
                    while True:
                        try:
                            msg = q.get(timeout=15.0)
                            self.wfile.write(f"data: {msg}\n\n".encode("utf-8"))
                            self.wfile.flush()
                        except queue.Empty:
                            self.wfile.write(b": keepalive\n\n")
                            self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass
                finally:
                    api._bus.unsubscribe(q)

            def do_POST(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                path = parsed.path
                if path == "/api/quick-share/upload":
                    try:
                        raw_name = urllib.parse.unquote(self.headers.get("X-File-Name", "shared-file.bin"))
                        ttl = int(self.headers.get("X-TTL-Seconds", "0") or "0")
                        slug = urllib.parse.unquote(self.headers.get("X-Custom-Slug", ""))
                        want_tunnel = self.headers.get("X-Start-Tunnel", "1") == "1"
                        clen = int(self.headers.get("Content-Length", "0") or "0")
                        pin = urllib.parse.unquote(self.headers.get("X-Share-Pin", ""))
                        is_priv = self.headers.get("X-Private-Share", "0") == "1"
                        max_dl = int(self.headers.get("X-Max-Downloads", "0") or "0")
                        rec = api._mobile.quick_share.create_from_stream(raw_name, self.rfile, clen, ttl_seconds=ttl, custom_slug=slug, pin=pin, private=is_priv, max_downloads=max_dl)
                        tun = getattr(api, "_tunnel", None)
                        if want_tunnel and tun and not tun.get_state().get("active"):
                            if hasattr(tun, "start_tunnel"):
                                tun.start_tunnel()
                            elif hasattr(tun, "start"):
                                tun.start()
                        tstate = tun.get_state() if tun else {}
                        binfo = api._mobile.get_bridge_info()
                        lan_base = f"http://{binfo.get('ip', '127.0.0.1')}:{binfo.get('port', 53412)}"
                        pub_base = tstate.get("base_url", "")
                        self._send_json(200, {"ok": True, "item": rec, "lan_url": f"{lan_base}/s/{rec['id']}", "public_url": f"{pub_base}/s/{rec['id']}" if pub_base else "", "tunnel_status": tstate.get("status", "stopped")})
                    except Exception as exc:
                        self._send_json(400, {"ok": False, "error": str(exc)})
                    return
                if path == "/api/quick-share/from-paths":
                    try:
                        body = self._read_json()
                        paths = [str(p) for p in (body.get("paths") or []) if p]
                        ttl = int(body.get("ttl_seconds", 3600) or 0)
                        slug = str(body.get("custom_slug", "") or "")
                        pin = str(body.get("pin", "") or "")
                        is_priv = bool(body.get("private", False))
                        max_dl = int(body.get("max_downloads", 0) or 0)
                        want_tunnel = bool(body.get("start_tunnel", True))
                        rec = api._mobile.quick_share.create_from_paths(paths, ttl_seconds=ttl, custom_slug=slug, pin=pin, private=is_priv, max_downloads=max_dl)
                        tun = getattr(api, "_tunnel", None)
                        if want_tunnel and tun and not tun.get_state().get("active"):
                            tun.start_tunnel()
                        tstate = tun.get_state() if tun else {}
                        binfo = api._mobile.get_bridge_info()
                        lan_base = f"http://{binfo.get('ip', '127.0.0.1')}:{binfo.get('port', 53412)}"
                        pub_base = tstate.get("base_url", "")
                        active_url = f"{pub_base}/s/{rec['id']}" if pub_base else f"{lan_base}/s/{rec['id']}"
                        self._send_json(200, {
                            "ok": True,
                            "item": rec,
                            "lan_url": f"{lan_base}/s/{rec['id']}",
                            "public_url": f"{pub_base}/s/{rec['id']}" if pub_base else "",
                            "qr_svg": api._mobile.quick_share.build_qr_svg(active_url),
                            "tunnel_status": tstate.get("status", "stopped"),
                        })
                    except Exception as exc:
                        self._send_json(400, {"ok": False, "error": str(exc)})
                    return
                if path == "/api/quick-share/delete":
                    body = self._read_json()
                    api._mobile.quick_share.delete(str(body.get("id", "")))
                    self._send_json(200, {"ok": True, "items": api._mobile.quick_share.list_shares()})
                    return
                if path == "/api/dropzone/create":
                    try:
                        body = self._read_json()
                        title = str(body.get("title") or api._config.get("device_name") or "LEHA Dropzone")
                        ttl = int(body.get("ttl_seconds", 3600) or 0)
                        slug = str(body.get("custom_slug", "") or "")
                        pin = str(body.get("pin", "") or "")
                        max_files = int(body.get("max_files", 50) or 50)
                        want_tunnel = bool(body.get("start_tunnel", True))
                        is_priv = bool(body.get("private", False))
                        dz = api._mobile.quick_share.create_dropzone(
                            title=title, ttl_seconds=ttl, custom_slug=slug, pin=pin, private=is_priv, max_files=max_files
                        )
                        tun = getattr(api, "_tunnel", None)
                        if want_tunnel and tun and not tun.get_state().get("active"):
                            tun.start_tunnel()
                        tstate = tun.get_state() if tun else {}
                        binfo = api._mobile.get_bridge_info()
                        lan_base = f"http://{binfo.get('ip', '127.0.0.1')}:{binfo.get('port', 53412)}"
                        pub_base = tstate.get("base_url", "")
                        active_url = f"{pub_base}/r/{dz['id']}" if pub_base else f"{lan_base}/r/{dz['id']}"
                        self._send_json(200, {
                            "ok": True,
                            "dropzone": dz,
                            "lan_url": f"{lan_base}/r/{dz['id']}",
                            "public_url": f"{pub_base}/r/{dz['id']}" if pub_base else "",
                            "qr_svg": api._mobile.quick_share.build_qr_svg(active_url),
                            "tunnel_status": tstate.get("status", "stopped"),
                        })
                    except Exception as exc:
                        self._send_json(400, {"ok": False, "error": str(exc)})
                    return
                if path == "/api/dropzone/delete":
                    body = self._read_json()
                    api._mobile.quick_share.delete_dropzone(str(body.get("id", "")))
                    self._send_json(200, {"ok": True, "dropzones": api._mobile.quick_share.list_dropzones()})
                    return
                if path == "/api/quick-share/extend":
                    body = self._read_json()
                    item = api._mobile.quick_share.extend_share(str(body.get("id", "")), int(body.get("extra_seconds", 86400) or 86400))
                    self._send_json(200 if item else 404, {"ok": bool(item), "item": item})
                    return
                if path == "/api/dropzone/extend":
                    body = self._read_json()
                    dz = api._mobile.quick_share.extend_dropzone(str(body.get("id", "")), int(body.get("extra_seconds", 86400) or 86400))
                    self._send_json(200 if dz else 404, {"ok": bool(dz), "dropzone": dz})
                    return
                if path == "/api/dropzone/open-folder":
                    body = self._read_json()
                    dest = str(body.get("dest_dir") or api._config.get("receive_dir"))
                    ok = open_folder_in_os(dest)
                    self._send_json(200 if ok else 400, {"ok": ok})
                    return
                if path == "/api/window/focus":
                    body = self._read_json()
                    open_modal = str(body.get("open_modal", "") or "")
                    if api._on_focus_window:
                        threading.Thread(target=api._on_focus_window, daemon=True).start()
                    if open_modal:
                        api._bus.publish("open_quick_share_modal", {"tab": open_modal})
                    self._send_json(200, {"ok": True})
                    return
                query = urllib.parse.parse_qs(parsed.query)

                try:
                    if path == "/api/drop-upload":
                        self._handle_drop_upload(query)
                        return

                    body = self._read_json()

                    if path == "/api/share/enqueue":
                        items = api.enqueue_shared_paths(body.get("paths", []))
                        self._send_json(200, {"ok": True, "count": len(items), "items": items})
                        return

                    if path == "/api/config":
                        updated = api._config.update(body)
                        if "start_with_windows" in body or "start_minimized" in body:
                            set_windows_startup(
                                bool(updated.get("start_with_windows")),
                                bool(updated.get("start_minimized")),
                            )
                        api._bus.publish("config_updated", {"config": updated})
                        if any(
                            k in body
                            for k in ("mobile_bridge_enabled", "receive_dir", "media_sync_dir", "separate_mobile_media", "pc_browse_enabled", "pc_browse_scope", "pc_shared_roots")
                        ):
                            api._bus.publish("mobile_info_updated", api._mobile.get_bridge_info())
                        self._send_json(200, {"ok": True, "config": updated})
                        return

                    if path == "/api/peers/add":
                        res = api._discovery.probe_ip(body.get("ip", ""), persist=True)
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/dialog/select-files":
                        dialog_ok, paths = pick_files_dialog_ex()
                        self._send_json(200, {"ok": True, "dialog_ok": dialog_ok, "items": api._describe_paths(paths)})
                        return

                    if path == "/api/dialog/select-folder":
                        dialog_ok, folder = pick_folder_dialog_ex()
                        self._send_json(200, {"ok": True, "dialog_ok": dialog_ok, "items": api._describe_paths([folder]) if folder else []})
                        return

                    if path == "/api/dialog/browse-dir":
                        dialog_ok, folder = pick_folder_dialog_ex(body.get("initial_dir", ""))
                        self._send_json(200, {"ok": True, "dialog_ok": dialog_ok, "path": folder})
                        return

                    if path == "/api/clipboard/files":
                        paths = read_clipboard_files()
                        self._send_json(200, {"ok": True, "items": api._describe_paths(paths)})
                        return

                    if path == "/api/transfer/send":
                        peer = api._discovery.get_peer_by_id(body.get("peer_id", ""))
                        if not peer:
                            self._send_json(404, {"ok": False, "error": "Selected device is unreachable."})
                            return
                        res = api._transfer.send_paths_to_peer(peer, body.get("paths", []))
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/transfer/decide":
                        ok = api._transfer.decide_incoming(
                            body.get("request_id", ""),
                            bool(body.get("accept", False)),
                        )
                        self._send_json(200, {"ok": ok})
                        return

                    if path == "/api/transfer/clear":
                        api._transfer.clear_finished(body.get("scope"))
                        self._send_json(200, {"ok": True})
                        return

                    if path == "/api/mobile/rotate-qr":
                        info = api._mobile.rotate_token()
                        self._send_json(200, {"ok": True, "mobile": info, "tunnel": api._tunnel.get_state()})
                        return

                    if path == "/api/tunnel/start":
                        ok, msg = api._tunnel.start_tunnel()
                        self._send_json(200, {"ok": ok, "message": msg, "tunnel": api._tunnel.get_state()})
                        return

                    if path == "/api/tunnel/stop":
                        st = api._tunnel.stop_tunnel()
                        self._send_json(200, {"ok": True, "tunnel": st})
                        return

                    if path == "/api/clipboard/push":
                        entry = api._clipboard.push_text(
                            body.get("text", ""),
                            source=api._config.get("device_name", "PC"),
                            write_to_pc_os=True,
                        )
                        self._send_json(200 if entry else 400, {"ok": bool(entry), "item": entry, "items": api._clipboard.list_items()})
                        return

                    if path == "/api/clipboard/capture-pc":
                        ok, msg, entry = api._clipboard.capture_pc_clipboard()
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "item": entry, "items": api._clipboard.list_items()})
                        return

                    if path == "/api/clipboard/clear":
                        api._clipboard.clear()
                        self._send_json(200, {"ok": True, "items": []})
                        return

                    if path == "/api/system/screenshot":
                        shots_dir = Path(api._config.get("receive_dir")) / "Screenshots"
                        ok, msg, shot_path = capture_pc_screenshot(shots_dir)
                        if not ok or not shot_path:
                            self._send_json(500, {"ok": False, "error": msg})
                            return
                        staged = api._mobile.stage_paths([str(shot_path)])
                        self._send_json(
                            200,
                            {
                                "ok": True,
                                "path": str(shot_path),
                                "name": shot_path.name,
                                "staged_files": staged,
                            },
                        )
                        return



                    if path == "/api/mobile/stage":
                        files = api._mobile.stage_paths(body.get("paths", []))
                        self._send_json(200, {"ok": True, "staged_files": files})
                        return

                    if path == "/api/mobile/unstage":
                        files = api._mobile.remove_staged_file(body.get("file_id", ""))
                        self._send_json(200, {"ok": True, "staged_files": files})
                        return

                    if path == "/api/chat/lan/send":
                        res = api._chat.send_lan_message(
                            body.get("channel_id", "__lan_room__"),
                            body.get("text", ""),
                        )
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/chat/remote/send":
                        res = api._chat.send_remote_message(
                            body.get("channel_id", "__remote_room__"),
                            body.get("ciphertext", ""),
                            body.get("iv", ""),
                            body.get("preview", ""),
                        )
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/phone-fs/download":
                        pid = body.get("phone_id", "")
                        rel_paths = body.get("paths") or []
                        if body.get("path"):
                            rel_paths = [body.get("path")]
                        if not pid or not rel_paths:
                            self._send_json(400, {"ok": False, "error": "Missing phone_id or paths."})
                            return

                        def _pull_batch():
                            for rp in rel_paths:
                                api._phone_hub.pull_file_from_phone(pid, rp, mode="download", timeout=90.0)

                        threading.Thread(target=_pull_batch, daemon=True).start()
                        self._send_json(200, {"ok": True, "queued": len(rel_paths)})
                        return

                    if path == "/api/phone-fs/upload":
                        pid = body.get("phone_id", "")
                        tdir = body.get("target_dir", "")
                        lpaths = body.get("paths") or []
                        res = api._phone_hub.push_paths_to_phone(pid, tdir, lpaths)
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/flow/text":
                        msg = api._flow.post_text(body.get("text", ""))
                        self._send_json(200 if msg else 400, {"ok": bool(msg), "message": msg, "messages": api._flow.list_messages()})
                        return

                    if path == "/api/flow/files":
                        posted = api._flow.post_local_paths(body.get("paths") or [], caption=body.get("caption", ""))
                        self._send_json(200 if posted else 400, {"ok": bool(posted), "count": len(posted), "messages": api._flow.list_messages()})
                        return

                    if path == "/api/flow/delete":
                        ok = api._flow.delete_message(body.get("id", ""))
                        self._send_json(200, {"ok": ok, "messages": api._flow.list_messages()})
                        return

                    if path == "/api/flow/clear":
                        api._flow.clear_history()
                        self._send_json(200, {"ok": True, "messages": []})
                        return

                    if path == "/api/phone-fs/rename":
                        res = api._phone_hub.rename_on_phone(body.get("phone_id", ""), body.get("path", ""), body.get("new_name", ""))
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/phone-fs/move":
                        res = api._phone_hub.move_on_phone(body.get("phone_id", ""), body.get("src", ""), body.get("dest_dir", ""))
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/phone-fs/copy":
                        res = api._phone_hub.copy_on_phone(body.get("phone_id", ""), body.get("src", ""), body.get("dest_dir", ""))
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/phone-fs/delete":
                        res = api._phone_hub.delete_on_phone(body.get("phone_id", ""), body.get("path", ""))
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/phone-fs/mkdir":
                        res = api._phone_hub.create_folder_on_phone(
                            body.get("phone_id", ""),
                            body.get("parent_dir", ""),
                            body.get("name", ""),
                        )
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/network/scan":
                        peers = api._discovery.scan_subnet()
                        agents = api._phone_hub.scan_subnet_for_agents()
                        self._send_json(200, {"ok": True, "peers": peers, "phone_fs_devices": agents})
                        return

                    if path == "/api/mesh/remove":
                        devs = api._mesh.remove_device(body.get("device_id", ""))
                        self._send_json(200, {"ok": True, "devices": devs})
                        return

                    if path == "/api/offline/enqueue":
                        res = api._offline.enqueue_local_paths(
                            target_device_id=body.get("target_device_id", ""),
                            target_name=body.get("target_name", ""),
                            paths=body.get("paths") or [],
                        )
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/offline/cancel":
                        ok = api._offline.cancel_item(body.get("id", ""))
                        self._send_json(200, {"ok": ok, "items": api._offline.list_queue()})
                        return

                    if path == "/api/extend/mode":
                        ok, msg = api._extend.set_windows_projection(body.get("mode", "extend"))
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "extend": api._extend.get_status()})
                        return

                    if path == "/api/extend/install-driver":
                        ok, msg = api._extend.launch_virtual_display_installer()
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                        return

                    if path == "/api/android-remote/input":
                        did = body.get("device_id", "")
                        dev = api._mesh.get_device(did)
                        if not dev or not dev.get("ip"):
                            self._send_json(404, {"ok": False, "error": "Thiết bị không trực tuyến."})
                            return
                        port = int(dev.get("agent_port") or 53413)
                        try:
                            import urllib.request as _ur
                            req = _ur.Request(
                                f"http://{dev['ip']}:{port}/api/remote/input",
                                data=json.dumps(body).encode("utf-8"),
                                headers={"Content-Type": "application/json"},
                                method="POST",
                            )
                            with _ur.urlopen(req, timeout=3) as resp:
                                self._send_json(200, json.loads(resp.read().decode("utf-8")))
                        except Exception as exc:
                            self._send_json(502, {"ok": False, "error": str(exc)})
                        return

                    if path == "/api/wol/wake":
                        ok, msg = send_wol_magic_packet(body.get("mac", ""), body.get("broadcast", ""))
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                        return

                    if path == "/api/wol/add":
                        norm = normalize_mac(body.get("mac", ""))
                        if not norm:
                            self._send_json(400, {"ok": False, "error": "Địa chỉ MAC không hợp lệ."})
                            return
                        name = (body.get("name") or norm).strip()
                        ip = (body.get("ip") or "").strip()
                        hosts = [h for h in (api._config.get("known_wol_hosts", []) or []) if h.get("mac") != norm]
                        hosts.insert(0, {"name": name, "ip": ip, "mac": norm})
                        updated = api._config.update({"known_wol_hosts": hosts[:24]})
                        api._bus.publish("config_updated", {"config": updated})
                        self._send_json(200, {"ok": True, "wol_hosts": updated.get("known_wol_hosts", [])})
                        return

                    if path == "/api/wol/remove":
                        norm = normalize_mac(body.get("mac", "")) or body.get("mac", "")
                        hosts = [h for h in (api._config.get("known_wol_hosts", []) or []) if h.get("mac") != norm]
                        updated = api._config.update({"known_wol_hosts": hosts})
                        api._bus.publish("config_updated", {"config": updated})
                        self._send_json(200, {"ok": True, "wol_hosts": updated.get("known_wol_hosts", [])})
                        return

                    if path == "/api/mirror/install":
                        ok, msg = api._mirror.start_install_tools()
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "mirror": api._mirror.get_state()})
                        return

                    if path == "/api/mirror/start":
                        ok, msg = api._mirror.start_mirror(
                            serial=body.get("serial", ""),
                            turn_screen_off=bool(body.get("turn_screen_off", False)),
                            stay_awake=bool(body.get("stay_awake", True)),
                            max_size=int(body.get("max_size", 1280)),
                        )
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "mirror": api._mirror.get_state()})
                        return

                    if path == "/api/mirror/stop":
                        api._mirror.stop_all_mirrors()
                        self._send_json(200, {"ok": True, "mirror": api._mirror.get_state()})
                        return

                    if path == "/api/mirror/pair":
                        ok, msg = api._mirror.pair_wireless(body.get("ip_port", ""), body.get("code", ""))
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "mirror": api._mirror.get_state()})
                        return

                    if path == "/api/mirror/connect":
                        ok, msg = api._mirror.connect_wireless(body.get("ip_port", ""))
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "mirror": api._mirror.get_state()})
                        return

                    if path == "/api/mirror/wifi-switch":
                        ok, msg = api._mirror.switch_usb_to_wifi(body.get("serial", ""))
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg, "mirror": api._mirror.get_state()})
                        return

                    if path == "/api/mirror/control":
                        ok, msg = api._mirror.send_phone_control(
                            body.get("serial", ""),
                            body.get("action", ""),
                            body.get("text", ""),
                        )
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                        return

                    if path == "/api/phone-fs/probe-agent":
                        res = api._phone_hub.probe_native_agent(body.get("ip", ""))
                        self._send_json(200 if res.get("ok") else 400, res)
                        return

                    if path == "/api/pc-fs/add-shared-root":
                        folder = pick_folder_dialog()
                        if not folder:
                            self._send_json(200, {"ok": True, "config": api._config.get_all()})
                            return
                        roots = list(api._config.get("pc_shared_roots", []) or [])
                        if folder not in roots:
                            roots.append(folder)
                        updated = api._config.update({"pc_shared_roots": roots})
                        api._bus.publish("config_updated", {"config": updated})
                        self._send_json(200, {"ok": True, "config": updated})
                        return

                    if path == "/api/pc-fs/remove-shared-root":
                        target = body.get("path", "")
                        roots = [r for r in (api._config.get("pc_shared_roots", []) or []) if r != target]
                        updated = api._config.update({"pc_shared_roots": roots})
                        api._bus.publish("config_updated", {"config": updated})
                        self._send_json(200, {"ok": True, "config": updated})
                        return

                    if path == "/api/system/open-folder":
                        target = body.get("path") or api._config.get("receive_dir")
                        self._send_json(200, {"ok": open_folder_in_os(target)})
                        return

                    if path == "/api/system/open-file":
                        target = body.get("path", "")
                        self._send_json(200, {"ok": open_file_in_os(target)})
                        return

                    if path == "/api/system/windows-share":
                        enabled = bool(body.get("enabled", True))
                        ok, msg = set_windows_share_menu(enabled, api._app_root)
                        self._send_json(
                            200,
                            {
                                "ok": ok,
                                "message": msg,
                                "installed": check_windows_share_menu_status(),
                            },
                        )
                        return

                    if path == "/api/system/elevate-admin":
                        ok, msg = relaunch_as_admin(api._app_root)
                        self._send_json(200 if ok else 400, {"ok": ok, "message": msg})
                        if ok and not is_windows_admin():
                            threading.Timer(0.4, api._on_shutdown).start()
                        return

                    if path == "/api/system/open-firewall":
                        ok, msg = open_windows_firewall_ports()
                        self._send_json(
                            200,
                            {"ok": ok, "message": msg, "firewall_open": check_windows_firewall_status()},
                        )
                        return

                    if path == "/api/system/shutdown":
                        self._send_json(200, {"ok": True})
                        threading.Timer(0.25, api._on_shutdown).start()
                        return

                    self._send_json(404, {"ok": False, "error": "Unknown API route"})
                except Exception as exc:
                    self._send_json(500, {"ok": False, "error": str(exc)})

            def _handle_drop_upload(self, query: Dict) -> None:
                raw_name = (query.get("name") or ["dropped.bin"])[0]
                raw_rel = (query.get("rel_path") or [""])[0]
                batch_id = sanitize_filename((query.get("batch") or [uuid.uuid4().hex[:8]])[0])
                safe_name = sanitize_filename(urllib.parse.unquote(raw_name))
                total_len = int(self.headers.get("Content-Length", "0"))
                batch_dir = api._temp_drop_dir / batch_id
                if raw_rel:
                    dest = batch_dir / sanitize_relative_path(urllib.parse.unquote(raw_rel))
                else:
                    dest = batch_dir / safe_name
                dest.parent.mkdir(parents=True, exist_ok=True)

                remaining = total_len
                with open(dest, "wb") as fp:
                    while remaining > 0:
                        chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                        if not chunk:
                            break
                        fp.write(chunk)
                        remaining -= len(chunk)

                self._send_json(
                    200,
                    {
                        "ok": True,
                        "item": {
                            "path": str(dest),
                            "name": dest.name,
                            "size": dest.stat().st_size,
                            "is_dir": False,
                        },
                    },
                )

        for candidate in range(PORT_UI_HTTP, PORT_UI_HTTP + 20):
            try:
                self._httpd = ThreadingHTTPServer(("127.0.0.1", candidate), UIHandler)
                self._httpd.daemon_threads = True
                self._port = candidate
                break
            except OSError:
                continue

        if not self._httpd:
            raise RuntimeError("Failed to bind loopback UI HTTP port.")

        threading.Thread(target=self._httpd.serve_forever, name="leha-ui-http", daemon=True).start()
        return self._port

    def stop(self) -> None:
        if self._httpd:
            try:
                self._httpd.shutdown()
                self._httpd.server_close()
            except Exception:
                pass

    @staticmethod
    def _describe_paths(paths) -> list:
        items = []
        for raw in paths:
            if not raw:
                continue
            p = Path(raw)
            if not p.exists():
                continue
            if p.is_file():
                items.append({"path": str(p), "name": p.name, "size": p.stat().st_size, "is_dir": False})
            elif p.is_dir():
                total = 0
                count = 0
                for dp, _, fns in os.walk(p):
                    for fn in fns:
                        try:
                            total += (Path(dp) / fn).stat().st_size
                            count += 1
                        except OSError:
                            pass
                items.append(
                    {"path": str(p), "name": f"{p.name} ({count} tệp)", "size": total, "is_dir": True}
                )
        return items
