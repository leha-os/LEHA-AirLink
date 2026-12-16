"""Two-way remote filesystem explorer for PC-to-Phone and Phone-to-PC browsing."""

import ctypes
import datetime
import json
import mimetypes
import os
import queue
import shutil
import string
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from . import PORT_PHONE_AGENT_HTTP
from .config import ConfigManager
from .events import EventBus
from .transfer import TransferEngine
from .utils import resolve_destination_path, sanitize_filename

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".svg"}
VIDEO_EXTS = {".mp4", ".mov", ".m4v", ".webm", ".mkv", ".avi"}
AUDIO_EXTS = {".mp3", ".wav", ".m4a", ".flac", ".ogg", ".aac"}
TEXT_EXTS = {".txt", ".md", ".json", ".csv", ".log", ".xml", ".yaml", ".yml", ".py", ".js", ".html", ".css", ".ini"}
ARCHIVE_EXTS = {".zip", ".rar", ".7z", ".tar", ".gz"}

SKIP_DIR_NAMES = {"$recycle.bin", "system volume information", "recovery", "msocache"}


def classify_extension(name: str) -> str:
    ext = Path(name).suffix.lower()
    if ext in IMAGE_EXTS:
        return "image"
    if ext in VIDEO_EXTS:
        return "video"
    if ext in AUDIO_EXTS:
        return "audio"
    if ext == ".pdf":
        return "pdf"
    if ext in TEXT_EXTS:
        return "text"
    if ext in ARCHIVE_EXTS:
        return "archive"
    return "file"


def _list_os_drives() -> List[Dict]:
    drives: List[Dict] = []
    if os.name == "nt":
        try:
            bitmask = ctypes.windll.kernel32.GetLogicalDrives()
            for idx, letter in enumerate(string.ascii_uppercase):
                if bitmask & (1 << idx):
                    root = f"{letter}:\\"
                    if os.path.exists(root):
                        drives.append({"name": f"Ổ đĩa ({letter}:)", "path": root, "kind": "drive"})
        except Exception:
            for letter in ("C", "D", "E", "F"):
                root = f"{letter}:\\"
                if os.path.exists(root):
                    drives.append({"name": f"Ổ đĩa ({letter}:)", "path": root, "kind": "drive"})
    else:
        drives.append({"name": "Root (/)", "path": "/", "kind": "drive"})
        home = str(Path.home())
        if home != "/":
            drives.append({"name": f"Home ({Path.home().name})", "path": home, "kind": "home"})
    return drives


class PCFileExplorer:
    """Provides safe, scope-aware browsing of local PC directories for authorized mobile clients."""

    def __init__(self, config: ConfigManager) -> None:
        self._config = config

    def is_enabled(self) -> bool:
        return bool(self._config.get("pc_browse_enabled", True))

    def _allowed_shared_roots(self) -> List[Path]:
        roots: List[Path] = []
        raw_list = list(self._config.get("pc_shared_roots", []) or [])
        recv = self._config.get("receive_dir", "")
        if recv and recv not in raw_list:
            raw_list.insert(0, recv)
        for item in raw_list:
            try:
                p = Path(item).resolve()
                if p.exists() and p.is_dir() and p not in roots:
                    roots.append(p)
            except OSError:
                continue
        return roots

    def get_roots(self) -> Dict:
        scope = self._config.get("pc_browse_scope", "full")
        if scope == "shared_only":
            shared = [
                {"name": p.name or str(p), "path": str(p), "kind": "shared"}
                for p in self._allowed_shared_roots()
            ]
            return {"scope": scope, "quick": shared, "drives": []}

        home = Path.home()
        quick_candidates = [
            ("Desktop", home / "Desktop"),
            ("Downloads", home / "Downloads"),
            ("Documents", home / "Documents"),
            ("Pictures", home / "Pictures"),
            ("Videos", home / "Videos"),
            ("LEHA AirLink", Path(self._config.get("receive_dir"))),
        ]
        quick: List[Dict] = []
        seen = set()
        for label, p in quick_candidates:
            try:
                rp = p.resolve()
                if rp.exists() and rp.is_dir() and str(rp) not in seen:
                    seen.add(str(rp))
                    quick.append({"name": label, "path": str(rp), "kind": "quick"})
            except OSError:
                continue

        for raw in self._config.get("pc_shared_roots", []) or []:
            try:
                rp = Path(raw).resolve()
                if rp.exists() and rp.is_dir() and str(rp) not in seen:
                    seen.add(str(rp))
                    quick.append({"name": rp.name or str(rp), "path": str(rp), "kind": "shared"})
            except OSError:
                continue

        return {"scope": scope, "quick": quick, "drives": _list_os_drives()}

    def validate_path(self, raw_path: str) -> Optional[Path]:
        if not raw_path:
            return None
        try:
            target = Path(raw_path).resolve()
        except OSError:
            return None

        scope = self._config.get("pc_browse_scope", "full")
        if scope == "shared_only":
            allowed = self._allowed_shared_roots()
            for root in allowed:
                try:
                    if target == root or target.is_relative_to(root):
                        return target
                except ValueError:
                    continue
            return None
        return target

    def list_directory(self, raw_path: str = "", query: str = "") -> Dict:
        if not self.is_enabled():
            return {"ok": False, "error": "Tính năng duyệt tệp máy tính đang bị tắt trên PC."}

        if not raw_path:
            roots = self.get_roots()
            return {"ok": True, "at_roots": True, "roots": roots, "path": "", "parent": "", "breadcrumbs": [], "entries": []}

        target = self.validate_path(raw_path)
        if not target or not target.exists() or not target.is_dir():
            return {"ok": False, "error": "Thư mục không tồn tại hoặc không được phép truy cập."}

        q_lower = (query or "").strip().lower()
        folders: List[Dict] = []
        files: List[Dict] = []

        try:
            with os.scandir(target) as it:
                for entry in it:
                    name = entry.name
                    if name.lower() in SKIP_DIR_NAMES:
                        continue
                    if q_lower and q_lower not in name.lower():
                        continue
                    try:
                        st = entry.stat(follow_symlinks=False)
                        is_dir = entry.is_dir(follow_symlinks=False)
                    except OSError:
                        continue

                    item = {
                        "name": name,
                        "path": str(Path(entry.path)),
                        "is_dir": is_dir,
                        "size": 0 if is_dir else st.st_size,
                        "mtime": st.st_mtime,
                        "category": "folder" if is_dir else classify_extension(name),
                    }
                    if is_dir:
                        folders.append(item)
                    else:
                        files.append(item)
        except PermissionError:
            return {"ok": False, "error": "Hệ điều hành từ chối quyền đọc thư mục này."}
        except OSError as exc:
            return {"ok": False, "error": str(exc)}

        folders.sort(key=lambda x: x["name"].lower())
        files.sort(key=lambda x: x["name"].lower())

        # Build parent and breadcrumbs respecting scope
        parent_str = ""
        parent = target.parent
        if parent != target and self.validate_path(str(parent)) is not None:
            parent_str = str(parent)

        breadcrumbs: List[Dict] = []
        cur = target
        chain: List[Path] = []
        while True:
            if self.validate_path(str(cur)) is None:
                break
            chain.append(cur)
            if cur.parent == cur:
                break
            cur = cur.parent
        for p in reversed(chain):
            breadcrumbs.append({"name": p.name or str(p), "path": str(p)})

        return {
            "ok": True,
            "at_roots": False,
            "path": str(target),
            "parent": parent_str,
            "breadcrumbs": breadcrumbs,
            "entries": folders + files,
            "total_folders": len(folders),
            "total_files": len(files),
        }



    @staticmethod
    def _is_protected_path(target: Path) -> bool:
        """Prevent destructive operations on drive roots, home root, or critical OS directories."""
        try:
            resolved = target.resolve()
        except OSError:
            return True
        if resolved.parent == resolved:
            return True
        try:
            if resolved == Path.home().resolve():
                return True
        except OSError:
            pass
        if os.name == "nt":
            low = str(resolved).lower().rstrip("\\")
            protected = {
                "c:\\windows",
                "c:\\windows\\system32",
                "c:\\program files",
                "c:\\program files (x86)",
                "c:\\users",
                "c:\\programdata",
            }
            if low in protected:
                return True
        return False

    @staticmethod
    def _send_to_windows_recycle_bin(target: Path) -> bool:
        """Move a file or directory to the Windows Recycle Bin using SHFileOperationW."""
        if os.name != "nt":
            return False
        try:
            from ctypes import wintypes

            class SHFILEOPSTRUCTW(ctypes.Structure):
                _fields_ = [
                    ("hwnd", wintypes.HWND),
                    ("wFunc", wintypes.UINT),
                    ("pFrom", wintypes.LPCWSTR),
                    ("pTo", wintypes.LPCWSTR),
                    ("fFlags", ctypes.c_ushort),
                    ("fAnyOperationsAborted", wintypes.BOOL),
                    ("hNameMappings", ctypes.c_void_p),
                    ("lpszProgressTitle", wintypes.LPCWSTR),
                ]

            FO_DELETE = 0x0003
            FOF_SILENT = 0x0004
            FOF_NOCONFIRMATION = 0x0010
            FOF_ALLOWUNDO = 0x0040
            FOF_NOERRORUI = 0x0400

            op = SHFILEOPSTRUCTW()
            op.hwnd = 0
            op.wFunc = FO_DELETE
            op.pFrom = str(target) + "\x00\x00"
            op.pTo = None
            op.fFlags = FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_SILENT | FOF_NOERRORUI
            ret = ctypes.windll.shell32.SHFileOperationW(ctypes.byref(op))
            return ret == 0 and not op.fAnyOperationsAborted and not target.exists()
        except Exception:
            return False

    def create_folder(self, parent_raw: str, folder_name: str) -> Dict:
        if not self.is_enabled():
            return {"ok": False, "error": "PC file management is disabled."}
        parent = self.validate_path(parent_raw)
        if not parent or not parent.is_dir():
            return {"ok": False, "error": "Invalid parent directory."}
        safe_name = sanitize_filename(folder_name)
        dest = parent / safe_name
        if dest.exists():
            return {"ok": False, "error": f"'{safe_name}' already exists."}
        try:
            dest.mkdir(parents=False, exist_ok=False)
            return {"ok": True, "name": safe_name, "path": str(dest)}
        except OSError as exc:
            return {"ok": False, "error": str(exc)}

    def rename_entry(self, raw_path: str, new_name: str) -> Dict:
        if not self.is_enabled():
            return {"ok": False, "error": "PC file management is disabled."}
        target = self.validate_path(raw_path)
        if not target or not target.exists():
            return {"ok": False, "error": "Target item not found."}
        if self._is_protected_path(target):
            return {"ok": False, "error": "Protected system path cannot be renamed."}
        safe_new = sanitize_filename(new_name)
        dest = target.with_name(safe_new)
        if self.validate_path(str(dest)) is None:
            return {"ok": False, "error": "Destination is outside permitted scope."}
        if dest.exists() and dest != target:
            return {"ok": False, "error": f"'{safe_new}' already exists."}
        try:
            target.rename(dest)
            return {"ok": True, "name": safe_new, "path": str(dest)}
        except OSError as exc:
            return {"ok": False, "error": str(exc)}

    def move_entry(self, src_raw: str, dest_dir_raw: str) -> Dict:
        if not self.is_enabled():
            return {"ok": False, "error": "PC file management is disabled."}
        src = self.validate_path(src_raw)
        dest_dir = self.validate_path(dest_dir_raw)
        if not src or not src.exists():
            return {"ok": False, "error": "Source item not found."}
        if not dest_dir or not dest_dir.is_dir():
            return {"ok": False, "error": "Destination folder is invalid."}
        if self._is_protected_path(src):
            return {"ok": False, "error": "Protected system path cannot be moved."}
        if src.is_dir():
            try:
                if dest_dir == src or dest_dir.is_relative_to(src):
                    return {"ok": False, "error": "Cannot move a folder into itself."}
            except ValueError:
                pass
        dest = dest_dir / src.name
        if dest == src:
            return {"ok": True, "path": str(dest), "name": dest.name}
        if dest.exists():
            stem, suffix = dest.stem, dest.suffix
            idx = 2
            while dest.exists():
                dest = dest_dir / f"{stem} ({idx}){suffix}"
                idx += 1
        try:
            shutil.move(str(src), str(dest))
            return {"ok": True, "path": str(dest), "name": dest.name}
        except OSError as exc:
            return {"ok": False, "error": str(exc)}

    def copy_entry(self, src_raw: str, dest_dir_raw: str) -> Dict:
        if not self.is_enabled():
            return {"ok": False, "error": "PC file management is disabled."}
        src = self.validate_path(src_raw)
        dest_dir = self.validate_path(dest_dir_raw)
        if not src or not src.exists():
            return {"ok": False, "error": "Source item not found."}
        if not dest_dir or not dest_dir.is_dir():
            return {"ok": False, "error": "Destination folder is invalid."}
        if src.is_dir():
            try:
                if dest_dir == src or dest_dir.is_relative_to(src):
                    return {"ok": False, "error": "Cannot copy a folder into itself."}
            except ValueError:
                pass
        dest = dest_dir / src.name
        if dest.exists():
            stem, suffix = dest.stem, dest.suffix
            idx = 2
            while dest.exists():
                dest = dest_dir / f"{stem} ({idx}){suffix}"
                idx += 1
        try:
            if src.is_dir():
                shutil.copytree(src, dest)
            else:
                shutil.copy2(src, dest)
            return {"ok": True, "path": str(dest), "name": dest.name}
        except OSError as exc:
            return {"ok": False, "error": str(exc)}

    def delete_entry(self, raw_path: str, use_trash: bool = True) -> Dict:
        if not self.is_enabled():
            return {"ok": False, "error": "PC file management is disabled."}
        target = self.validate_path(raw_path)
        if not target or not target.exists():
            return {"ok": False, "error": "Target item not found."}
        if self._is_protected_path(target):
            return {"ok": False, "error": "Protected system path cannot be deleted."}
        try:
            if use_trash and os.name == "nt" and self._send_to_windows_recycle_bin(target):
                return {"ok": True, "trashed": True}
            if target.is_dir():
                shutil.rmtree(target)
            else:
                target.unlink()
            return {"ok": True, "trashed": False}
        except OSError as exc:
            return {"ok": False, "error": str(exc)}


class PhoneExplorerHub:
    """Bridges PC Desktop Explorer to Phone storage via Browser Folder Bridge or Native Android Agent."""

    BROWSER_STALE_SECONDS = 120.0
    AGENT_STALE_SECONDS = 30.0

    def __init__(self, config: ConfigManager, bus: EventBus, transfer: TransferEngine) -> None:
        self._config = config
        self._bus = bus
        self._transfer = transfer
        self._lock = threading.RLock()
        self._browser_devices: Dict[str, Dict] = {}
        self._native_agents: Dict[str, Dict] = {}
        self._cmd_queues: Dict[str, queue.Queue] = {}
        self._pending_cmds: Dict[str, Dict] = {}
        self._pending_pushes: Dict[str, Dict] = {}
        self._preview_dir = Path(tempfile.gettempdir()) / "leha_airlink_phone_previews"
        self._preview_dir.mkdir(parents=True, exist_ok=True)

    # --- Mode A: Zero-install Browser Folder Bridge ---
    def register_browser_index(
        self,
        phone_id: str,
        device_name: str,
        ip: str,
        root_label: str,
        entries: List[Dict],
        writable: bool = False,
    ) -> Dict:
        normalized: Dict[str, Dict] = {}
        for raw in entries:
            rel = str(raw.get("rel_path") or raw.get("name") or "").replace("\\", "/").strip("/")
            if not rel:
                continue
            name = rel.split("/")[-1]
            normalized[rel] = {
                "rel_path": rel,
                "name": name,
                "size": int(raw.get("size", 0)),
                "mtime": float(raw.get("mtime", 0)),
                "category": classify_extension(name),
            }

        with self._lock:
            self._browser_devices[phone_id] = {
                "id": phone_id,
                "kind": "browser",
                "name": device_name or f"Mobile ({ip})",
                "ip": ip,
                "root_label": root_label or "Thư mục điện thoại",
                "writable": bool(writable),
                "files": normalized,
                "file_count": len(normalized),
                "last_seen": time.time(),
            }
            self._cmd_queues.setdefault(phone_id, queue.Queue(maxsize=64))
        self._bus.publish("phone_fs_updated", {"devices": self.list_devices()})
        return {"ok": True, "phone_id": phone_id, "file_count": len(normalized)}

    def unregister_browser_device(self, phone_id: str) -> None:
        with self._lock:
            self._browser_devices.pop(phone_id, None)
            self._cmd_queues.pop(phone_id, None)
        self._bus.publish("phone_fs_updated", {"devices": self.list_devices()})

    def touch_browser_device(self, phone_id: str) -> None:
        with self._lock:
            dev = self._browser_devices.get(phone_id)
            if dev:
                dev["last_seen"] = time.time()

    def poll_browser_command(self, phone_id: str, timeout: float = 18.0) -> Optional[Dict]:
        self.touch_browser_device(phone_id)
        with self._lock:
            q = self._cmd_queues.get(phone_id)
        if not q:
            return None
        try:
            cmd = q.get(timeout=timeout)
            self.touch_browser_device(phone_id)
            return cmd
        except queue.Empty:
            self.touch_browser_device(phone_id)
            return None

    def fulfill_browser_command(self, cmd_id: str, rfile, total_len: int) -> Tuple[int, Dict]:
        with self._lock:
            pending = self._pending_cmds.get(cmd_id)
        if not pending:
            return 404, {"ok": False, "error": "Command expired or unknown."}

        mode = pending["mode"]
        rel_path = pending["rel_path"]
        file_name = sanitize_filename(rel_path.split("/")[-1])
        peer_name = pending["peer_name"]
        peer_ip = pending["peer_ip"]

        try:
            if mode == "preview":
                ext = Path(file_name).suffix.lower() or ".bin"
                dest = self._preview_dir / f"{cmd_id}{ext}"
                remaining = total_len
                with open(dest, "wb") as fp:
                    while remaining > 0:
                        chunk = rfile.read(min(262144, remaining))
                        if not chunk:
                            break
                        fp.write(chunk)
                        remaining -= len(chunk)
                pending["result"] = {"ok": True, "path": str(dest), "name": file_name}
                pending["event"].set()
                return 200, {"ok": True}

            # Download directly into PC receive folder with live TransferEngine progress
            now_dt = datetime.datetime.now()
            base = Path(self._config.get("receive_dir")) / "Mobile" / now_dt.strftime("%Y-%m-%d")
            policy = self._config.get("duplicate_policy", "rename")
            dest_path, action = resolve_destination_path(base, file_name, policy)
            cat = classify_extension(file_name)

            tid = uuid.uuid4().hex[:12]
            started = time.time()
            self._transfer.register_transfer(
                {
                    "id": tid,
                    "scope": "mobile",
                    "direction": "receive",
                    "peer_name": peer_name,
                    "peer_ip": peer_ip,
                    "label": dest_path.name if dest_path else file_name,
                    "file_count": 1,
                    "total_bytes": total_len,
                    "transferred_bytes": 0,
                    "speed_bps": 0,
                    "progress": 0,
                    "status": "active",
                    "saved_path": str(dest_path) if dest_path else "",
                    "saved_dir": str(dest_path.parent) if dest_path else str(base),
                    "is_image": cat == "image",
                    "error": "",
                    "created_at": started,
                }
            )

            remaining = total_len
            received = 0
            last_emit = 0.0
            if dest_path is None:
                while remaining > 0:
                    chunk = rfile.read(min(262144, remaining))
                    if not chunk:
                        break
                    remaining -= len(chunk)
                self._transfer.update_transfer(
                    tid, {"transferred_bytes": total_len, "progress": 100, "status": "skipped"}
                )
                pending["result"] = {"ok": True, "action": "skipped", "saved_path": "", "saved_dir": str(base)}
                pending["event"].set()
                return 200, {"ok": True}

            tmp_path = dest_path.with_name(dest_path.name + ".airlink_part")
            with open(tmp_path, "wb") as fp:
                while remaining > 0:
                    chunk = rfile.read(min(262144, remaining))
                    if not chunk:
                        raise ConnectionError("Phone stream ended prematurely.")
                    fp.write(chunk)
                    remaining -= len(chunk)
                    received += len(chunk)
                    now = time.time()
                    if now - last_emit >= 0.15:
                        elapsed = max(0.05, now - started)
                        pct = int((received / total_len) * 100) if total_len else 100
                        self._transfer.update_transfer(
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
            self._transfer.update_transfer(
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
            pending["result"] = {
                "ok": True,
                "action": action,
                "saved_path": str(dest_path),
                "saved_dir": str(dest_path.parent),
                "transfer_id": tid,
            }
            pending["event"].set()
            return 200, {"ok": True}
        except Exception as exc:
            pending["result"] = {"ok": False, "error": str(exc)}
            pending["event"].set()
            return 500, {"ok": False, "error": str(exc)}

    # --- Mode B: Native Android Storage Server (port 53413) ---
    def register_native_agent(self, phone_id: str, name: str, ip: str, port: int = PORT_PHONE_AGENT_HTTP) -> None:
        changed = False
        with self._lock:
            existing = self._native_agents.get(phone_id)
            rec = {
                "id": phone_id,
                "kind": "agent",
                "name": name or f"Android ({ip})",
                "ip": ip,
                "port": int(port or PORT_PHONE_AGENT_HTTP),
                "root_label": "Bộ nhớ điện thoại",
                "last_seen": time.time(),
            }
            if not existing or existing["ip"] != ip or existing["name"] != name:
                changed = True
            self._native_agents[phone_id] = rec
        if changed:
            self._bus.publish("phone_fs_updated", {"devices": self.list_devices()})

    def probe_native_agent(self, ip: str, port: int = PORT_PHONE_AGENT_HTTP) -> Dict:
        clean_ip = ip.strip()
        if not clean_ip:
            return {"ok": False, "error": "Địa chỉ IP trống."}
        try:
            with urllib.request.urlopen(f"http://{clean_ip}:{port}/api/fs/info", timeout=3.5) as r:
                info = json.loads(r.read().decode("utf-8"))
                pid = info.get("device_id") or f"android-{clean_ip}"
                self.register_native_agent(pid, info.get("name") or f"Android ({clean_ip})", clean_ip, port)
                return {"ok": True, "device_id": pid, "name": info.get("name", clean_ip)}
        except Exception as exc:
            return {"ok": False, "error": f"Không kết nối được tới {clean_ip}:{port} ({exc})"}

    # --- Unified PC Desktop Explorer APIs ---
    def list_devices(self) -> List[Dict]:
        now = time.time()
        out: List[Dict] = []
        with self._lock:
            for pid, dev in list(self._browser_devices.items()):
                if now - dev["last_seen"] > self.BROWSER_STALE_SECONDS:
                    del self._browser_devices[pid]
                    self._cmd_queues.pop(pid, None)
                    continue
                out.append(
                    {
                        "id": dev["id"],
                        "kind": "browser",
                        "name": dev["name"],
                        "ip": dev["ip"],
                        "root_label": dev["root_label"],
                        "writable": bool(dev.get("writable", False)),
                        "file_count": dev["file_count"],
                    }
                )
            for pid, ag in list(self._native_agents.items()):
                if now - ag["last_seen"] > self.AGENT_STALE_SECONDS:
                    del self._native_agents[pid]
                    continue
                out.append(
                    {
                        "id": ag["id"],
                        "kind": "agent",
                        "name": ag["name"],
                        "ip": ag["ip"],
                        "port": ag["port"],
                        "root_label": ag["root_label"],
                        "writable": True,
                        "file_count": -1,
                    }
                )
        return out

    def list_phone_dir(self, phone_id: str, sub_path: str = "", query: str = "") -> Dict:
        with self._lock:
            bdev = self._browser_devices.get(phone_id)
            agent = self._native_agents.get(phone_id)

        if bdev:
            return self._list_browser_dir(bdev, sub_path, query)

        if agent:
            try:
                qs = urllib.parse.urlencode({"path": sub_path, "q": query})
                url = f"http://{agent['ip']}:{agent['port']}/api/fs/list?{qs}"
                with urllib.request.urlopen(url, timeout=6) as r:
                    data = json.loads(r.read().decode("utf-8"))
                    data["kind"] = "agent"
                    return data
            except Exception as exc:
                return {"ok": False, "error": f"Mất kết nối tới điện thoại: {exc}"}

        return {"ok": False, "error": "Điện thoại không còn chia sẻ thư mục. Hãy mở lại trên điện thoại."}

    def _list_browser_dir(self, dev: Dict, sub_path: str, query: str) -> Dict:
        clean_sub = (sub_path or "").replace("\\", "/").strip("/")
        q_lower = (query or "").strip().lower()
        prefix = f"{clean_sub}/" if clean_sub else ""

        folder_counts: Dict[str, int] = {}
        files: List[Dict] = []

        for rel, meta in dev["files"].items():
            if prefix and not rel.startswith(prefix):
                continue
            rest = rel[len(prefix):] if prefix else rel
            if q_lower:
                # Search recursively inside current subtree
                if q_lower in meta["name"].lower():
                    files.append(
                        {
                            "name": meta["name"],
                            "path": rel,
                            "is_dir": False,
                            "size": meta["size"],
                            "mtime": meta["mtime"],
                            "category": meta["category"],
                        }
                    )
                continue

            if "/" in rest:
                child_dir = rest.split("/", 1)[0]
                folder_counts[child_dir] = folder_counts.get(child_dir, 0) + 1
            else:
                files.append(
                    {
                        "name": meta["name"],
                        "path": rel,
                        "is_dir": False,
                        "size": meta["size"],
                        "mtime": meta["mtime"],
                        "category": meta["category"],
                    }
                )

        folders = [
            {
                "name": fname,
                "path": f"{clean_sub}/{fname}" if clean_sub else fname,
                "is_dir": True,
                "size": 0,
                "item_count": count,
                "mtime": 0,
                "category": "folder",
            }
            for fname, count in sorted(folder_counts.items(), key=lambda kv: kv[0].lower())
        ]
        files.sort(key=lambda x: x["name"].lower())

        breadcrumbs = [{"name": dev["root_label"], "path": ""}]
        if clean_sub:
            acc = []
            for seg in clean_sub.split("/"):
                acc.append(seg)
                breadcrumbs.append({"name": seg, "path": "/".join(acc)})

        parent = "/".join(clean_sub.split("/")[:-1]) if "/" in clean_sub else ""
        return {
            "ok": True,
            "kind": "browser",
            "phone_id": dev["id"],
            "device_name": dev["name"],
            "path": clean_sub,
            "parent": parent,
            "breadcrumbs": breadcrumbs,
            "entries": folders + files,
            "total_folders": len(folders),
            "total_files": len(files),
        }

    def pull_file_from_phone(self, phone_id: str, rel_path: str, mode: str = "download", timeout: float = 45.0) -> Dict:
        with self._lock:
            bdev = self._browser_devices.get(phone_id)
            agent = self._native_agents.get(phone_id)

        if bdev:
            cmd_id = uuid.uuid4().hex[:12]
            evt = threading.Event()
            entry = {
                "cmd_id": cmd_id,
                "mode": mode,
                "rel_path": rel_path,
                "peer_name": bdev["name"],
                "peer_ip": bdev["ip"],
                "event": evt,
                "result": None,
            }
            with self._lock:
                q = self._cmd_queues.get(phone_id)
                if not q:
                    return {"ok": False, "error": "Kênh điều khiển điện thoại đã đóng."}
                self._pending_cmds[cmd_id] = entry
            try:
                q.put_nowait({"cmd_id": cmd_id, "rel_path": rel_path, "mode": mode})
            except queue.Full:
                with self._lock:
                    self._pending_cmds.pop(cmd_id, None)
                return {"ok": False, "error": "Hàng đợi điện thoại đang bận, thử lại sau giây lát."}

            done = evt.wait(timeout=timeout)
            with self._lock:
                self._pending_cmds.pop(cmd_id, None)
            if not done or not entry["result"]:
                return {"ok": False, "error": "Điện thoại không phản hồi kịp (hãy giữ màn hình trình duyệt đang mở)."}
            return entry["result"]

        if agent:
            return self._pull_from_native_agent(agent, rel_path, mode)

        return {"ok": False, "error": "Không tìm thấy thiết bị điện thoại."}

    def _pull_from_native_agent(self, agent: Dict, rel_path: str, mode: str) -> Dict:
        qs = urllib.parse.urlencode({"path": rel_path})
        url = f"http://{agent['ip']}:{agent['port']}/api/fs/file?{qs}"
        file_name = sanitize_filename(rel_path.replace("\\", "/").split("/")[-1])
        try:
            with urllib.request.urlopen(url, timeout=30) as resp:
                total_len = int(resp.headers.get("Content-Length", "0"))
                if mode == "preview":
                    ext = Path(file_name).suffix.lower() or ".bin"
                    dest = self._preview_dir / f"{uuid.uuid4().hex[:10]}{ext}"
                    with open(dest, "wb") as fp:
                        while True:
                            chunk = resp.read(262144)
                            if not chunk:
                                break
                            fp.write(chunk)
                    return {"ok": True, "path": str(dest), "name": file_name}

                now_dt = datetime.datetime.now()
                base = Path(self._config.get("receive_dir")) / "Mobile" / now_dt.strftime("%Y-%m-%d")
                dest_path, action = resolve_destination_path(base, file_name, self._config.get("duplicate_policy", "rename"))
                if dest_path is None:
                    return {"ok": True, "action": "skipped", "saved_path": "", "saved_dir": str(base)}

                tid = uuid.uuid4().hex[:12]
                started = time.time()
                self._transfer.register_transfer(
                    {
                        "id": tid,
                        "scope": "mobile",
                        "direction": "receive",
                        "peer_name": agent["name"],
                        "peer_ip": agent["ip"],
                        "label": dest_path.name,
                        "file_count": 1,
                        "total_bytes": total_len,
                        "transferred_bytes": 0,
                        "speed_bps": 0,
                        "progress": 0,
                        "status": "active",
                        "saved_path": str(dest_path),
                        "saved_dir": str(dest_path.parent),
                        "is_image": classify_extension(file_name) == "image",
                        "error": "",
                        "created_at": started,
                    }
                )
                tmp = dest_path.with_name(dest_path.name + ".airlink_part")
                received = 0
                with open(tmp, "wb") as fp:
                    while True:
                        chunk = resp.read(262144)
                        if not chunk:
                            break
                        fp.write(chunk)
                        received += len(chunk)
                os.replace(tmp, dest_path)
                elapsed = max(0.05, time.time() - started)
                self._transfer.update_transfer(
                    tid,
                    {
                        "transferred_bytes": received,
                        "total_bytes": received,
                        "speed_bps": int(received / elapsed),
                        "progress": 100,
                        "status": "completed",
                    },
                )
                return {"ok": True, "action": action, "saved_path": str(dest_path), "saved_dir": str(dest_path.parent), "transfer_id": tid}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    def get_pending_push(self, cmd_id: str) -> Optional[Dict]:
        with self._lock:
            item = self._pending_pushes.get(cmd_id)
            return dict(item) if item else None

    def ack_browser_push(self, cmd_id: str, ok: bool, detail: str = "") -> None:
        with self._lock:
            item = self._pending_pushes.pop(cmd_id, None)
        if not item:
            return
        tid = item.get("transfer_id")
        if tid:
            self._transfer.update_transfer(
                tid,
                {
                    "transferred_bytes": item["size"] if ok else 0,
                    "progress": 100 if ok else 0,
                    "status": "completed" if ok else "error",
                    "error": "" if ok else (detail or "Phone rejected file write"),
                },
            )
        if ok:
            with self._lock:
                dev = self._browser_devices.get(item["phone_id"])
                if dev:
                    target_dir = item.get("target_dir", "").strip("/")
                    rel = f"{target_dir}/{item['name']}" if target_dir else item["name"]
                    dev["files"][rel] = {
                        "rel_path": rel,
                        "name": item["name"],
                        "size": item["size"],
                        "mtime": time.time(),
                        "category": classify_extension(item["name"]),
                    }
                    dev["file_count"] = len(dev["files"])
            self._bus.publish("phone_fs_updated", {"devices": self.list_devices()})

    def push_paths_to_phone(self, phone_id: str, target_dir: str, local_paths: List[str]) -> Dict:
        """Push local PC files/folders directly into the currently browsed folder on the phone."""
        with self._lock:
            bdev = self._browser_devices.get(phone_id)
            agent = self._native_agents.get(phone_id)

        if not bdev and not agent:
            return {"ok": False, "error": "Không tìm thấy thiết bị điện thoại đang chia sẻ bộ nhớ."}

        # Expand selected paths into (abs_path, rel_subpath)
        manifest: List[Tuple[Path, str]] = []
        clean_base = (target_dir or "").replace("\\", "/").strip("/")
        for raw in local_paths:
            p = Path(raw)
            if not p.exists():
                continue
            if p.is_file():
                manifest.append((p, clean_base))
            elif p.is_dir():
                for dp, _, fns in os.walk(p):
                    for fn in fns:
                        fp = Path(dp) / fn
                        try:
                            rel_parent = (Path(p.name) / fp.parent.relative_to(p)).as_posix().strip(".")
                            sub = f"{clean_base}/{rel_parent}".strip("/") if clean_base else rel_parent.strip("/")
                            manifest.append((fp, sub))
                        except OSError:
                            continue

        if not manifest:
            return {"ok": False, "error": "Không có tệp hợp lệ để gửi sang điện thoại."}

        if agent:
            threading.Thread(
                target=self._push_batch_to_agent,
                args=(dict(agent), manifest),
                daemon=True,
            ).start()
            return {"ok": True, "queued": len(manifest), "mode": "agent"}

        # Browser Folder Bridge push
        queued = 0
        with self._lock:
            q = self._cmd_queues.get(phone_id)
        if not q:
            return {"ok": False, "error": "Kênh điều khiển trình duyệt điện thoại đã đóng."}

        for fp, sub_dir in manifest:
            cmd_id = uuid.uuid4().hex[:12]
            fsize = fp.stat().st_size
            tid = uuid.uuid4().hex[:12]
            self._transfer.register_transfer(
                {
                    "id": tid,
                    "scope": "mobile",
                    "direction": "send",
                    "peer_name": bdev["name"],
                    "peer_ip": bdev["ip"],
                    "label": fp.name,
                    "file_count": 1,
                    "total_bytes": fsize,
                    "transferred_bytes": 0,
                    "speed_bps": 0,
                    "progress": 0,
                    "status": "active",
                    "saved_path": str(fp),
                    "saved_dir": str(fp.parent),
                    "is_image": classify_extension(fp.name) == "image",
                    "error": "",
                    "created_at": time.time(),
                }
            )
            with self._lock:
                self._pending_pushes[cmd_id] = {
                    "cmd_id": cmd_id,
                    "phone_id": phone_id,
                    "abs_path": str(fp),
                    "name": fp.name,
                    "size": fsize,
                    "target_dir": sub_dir,
                    "transfer_id": tid,
                }
            try:
                q.put_nowait(
                    {
                        "cmd_id": cmd_id,
                        "mode": "upload",
                        "target_dir": sub_dir,
                        "name": fp.name,
                        "size": fsize,
                    }
                )
                queued += 1
            except queue.Full:
                with self._lock:
                    self._pending_pushes.pop(cmd_id, None)
                self._transfer.update_transfer(tid, {"status": "error", "error": "Hàng đợi điện thoại đầy"})
        return {"ok": queued > 0, "queued": queued, "mode": "browser", "writable": bool(bdev.get("writable", False))}

    def _push_batch_to_agent(self, agent: Dict, manifest: List[Tuple[Path, str]]) -> None:
        import http.client

        for fp, sub_dir in manifest:
            fsize = fp.stat().st_size
            tid = uuid.uuid4().hex[:12]
            started = time.time()
            self._transfer.register_transfer(
                {
                    "id": tid,
                    "scope": "mobile",
                    "direction": "send",
                    "peer_name": agent["name"],
                    "peer_ip": agent["ip"],
                    "label": fp.name,
                    "file_count": 1,
                    "total_bytes": fsize,
                    "transferred_bytes": 0,
                    "speed_bps": 0,
                    "progress": 0,
                    "status": "active",
                    "saved_path": str(fp),
                    "saved_dir": str(fp.parent),
                    "is_image": classify_extension(fp.name) == "image",
                    "error": "",
                    "created_at": started,
                }
            )
            conn = None
            try:
                qs = urllib.parse.urlencode({"dir": sub_dir, "name": fp.name})
                conn = http.client.HTTPConnection(agent["ip"], int(agent["port"]), timeout=60)
                conn.putrequest("PUT", f"/api/fs/upload?{qs}")
                conn.putheader("Content-Type", "application/octet-stream")
                conn.putheader("Content-Length", str(fsize))
                conn.endheaders()

                sent = 0
                last_emit = 0.0
                with open(fp, "rb") as src:
                    while True:
                        chunk = src.read(262144)
                        if not chunk:
                            break
                        conn.send(chunk)
                        sent += len(chunk)
                        now = time.time()
                        if now - last_emit >= 0.15:
                            elapsed = max(0.05, now - started)
                            pct = int((sent / fsize) * 100) if fsize else 100
                            self._transfer.update_transfer(
                                tid,
                                {
                                    "transferred_bytes": sent,
                                    "speed_bps": int(sent / elapsed),
                                    "progress": min(100, pct),
                                },
                            )
                            last_emit = now

                resp = conn.getresponse()
                resp.read()
                if 200 <= resp.status < 300:
                    elapsed = max(0.05, time.time() - started)
                    self._transfer.update_transfer(
                        tid,
                        {
                            "transferred_bytes": fsize,
                            "speed_bps": int(fsize / elapsed),
                            "progress": 100,
                            "status": "completed",
                        },
                    )
                else:
                    self._transfer.update_transfer(tid, {"status": "error", "error": f"HTTP {resp.status}"})
            except Exception as exc:
                self._transfer.update_transfer(tid, {"status": "error", "error": str(exc)})
            finally:
                if conn:
                    try:
                        conn.close()
                    except Exception:
                        pass

    def create_folder_on_phone(self, phone_id: str, parent_dir: str, folder_name: str) -> Dict:
        clean_name = sanitize_filename(folder_name)
        with self._lock:
            agent = self._native_agents.get(phone_id)
        if not agent:
            return {"ok": False, "error": "Tạo thư mục mới chỉ hỗ trợ khi kết nối qua ứng dụng Android (cổng 53413)."}
        try:
            qs = urllib.parse.urlencode({"dir": parent_dir, "name": clean_name})
            req = urllib.request.Request(f"http://{agent['ip']}:{agent['port']}/api/fs/mkdir?{qs}", data=b"", method="POST")
            with urllib.request.urlopen(req, timeout=6) as r:
                return json.loads(r.read().decode("utf-8"))
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    def scan_subnet_for_agents(self) -> List[Dict]:
        """Actively scan the local /24 subnet on port 53413 to detect Android PhoneFileServer instances."""
        from concurrent.futures import ThreadPoolExecutor
        import socket as _sock
        from .utils import get_local_ip

        local_ip = get_local_ip()
        parts = local_ip.split(".")
        if len(parts) != 4 or local_ip.startswith("127."):
            return self.list_devices()
        prefix = f"{parts[0]}.{parts[1]}.{parts[2]}"
        candidates = [f"{prefix}.{i}" for i in range(1, 255) if f"{prefix}.{i}" != local_ip]

        def _check(ip: str) -> None:
            s = _sock.socket(_sock.AF_INET, _sock.SOCK_STREAM)
            s.settimeout(0.35)
            try:
                if s.connect_ex((ip, PORT_PHONE_AGENT_HTTP)) == 0:
                    s.close()
                    self.probe_native_agent(ip, PORT_PHONE_AGENT_HTTP)
                    return
            except OSError:
                pass
            finally:
                try:
                    s.close()
                except OSError:
                    pass

        with ThreadPoolExecutor(max_workers=48) as ex:
            list(ex.map(_check, candidates))
        return self.list_devices()

    def _post_to_phone_agent(self, phone_id: str, route: str, params: Dict[str, str]) -> Dict:
        with self._lock:
            agent = self._native_agents.get(phone_id)
        if not agent:
            return {
                "ok": False,
                "error": "Thao tác đổi tên/di chuyển/sao chép/xóa yêu cầu mở chia sẻ bộ nhớ trong ứng dụng LEHA AirLink Android (cổng 53413).",
            }
        try:
            qs = urllib.parse.urlencode(params)
            req = urllib.request.Request(
                f"http://{agent['ip']}:{agent['port']}{route}?{qs}",
                data=b"",
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=25) as r:
                return json.loads(r.read().decode("utf-8"))
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    def rename_on_phone(self, phone_id: str, rel_path: str, new_name: str) -> Dict:
        return self._post_to_phone_agent(
            phone_id,
            "/api/fs/rename",
            {"path": rel_path, "new_name": sanitize_filename(new_name)},
        )

    def move_on_phone(self, phone_id: str, src_path: str, dest_dir: str) -> Dict:
        return self._post_to_phone_agent(
            phone_id,
            "/api/fs/move",
            {"src": src_path, "dest_dir": dest_dir},
        )

    def copy_on_phone(self, phone_id: str, src_path: str, dest_dir: str) -> Dict:
        return self._post_to_phone_agent(
            phone_id,
            "/api/fs/copy",
            {"src": src_path, "dest_dir": dest_dir},
        )

    def delete_on_phone(self, phone_id: str, rel_path: str) -> Dict:
        return self._post_to_phone_agent(
            phone_id,
            "/api/fs/delete",
            {"path": rel_path},
        )
