"""Persistent multi-device Flow Chat timeline supporting synchronized text, links, images, and files."""

import json
import mimetypes
import os
import shutil
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from .config import ConfigManager, _default_config_dir
from .events import EventBus
from .protocol import CHUNK_SIZE
from .utils import resolve_destination_path, sanitize_filename

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp"}
VIDEO_EXTS = {".mp4", ".mov", ".m4v", ".webm", ".mkv", ".avi"}


def _classify_flow_kind(filename: str) -> str:
    ext = Path(filename).suffix.lower()
    if ext in IMAGE_EXTS:
        return "image"
    if ext in VIDEO_EXTS:
        return "video"
    return "file"


class FlowChatManager:
    """Manages the unified 3-device Flow timeline with disk persistence and attachment storage."""

    MAX_MESSAGES = 300

    def __init__(self, config: ConfigManager, bus: EventBus) -> None:
        self._config = config
        self._bus = bus
        self._lock = threading.RLock()
        self._dir = _default_config_dir() / "flow_chat"
        self._media_dir = self._dir / "media"
        self._media_dir.mkdir(parents=True, exist_ok=True)
        self._history_path = self._dir / "history.json"
        self._messages: List[Dict[str, Any]] = []
        self._load()

    def _load(self) -> None:
        with self._lock:
            if self._history_path.is_file():
                try:
                    raw = json.loads(self._history_path.read_text(encoding="utf-8"))
                    if isinstance(raw, list):
                        valid = []
                        for item in raw[-self.MAX_MESSAGES :]:
                            if not isinstance(item, dict) or not item.get("id"):
                                continue
                            if item.get("has_file"):
                                fpath = Path(item.get("abs_path", ""))
                                if not fpath.is_file():
                                    continue
                            valid.append(item)
                        self._messages = valid
                except (OSError, json.JSONDecodeError):
                    self._messages = []
            self._save_locked()

    def _save_locked(self) -> None:
        try:
            tmp = self._history_path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._messages, indent=2, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self._history_path)
        except OSError:
            pass

    @staticmethod
    def _public_record(rec: Dict[str, Any]) -> Dict[str, Any]:
        return {
            "id": rec["id"],
            "kind": rec["kind"],
            "sender_id": rec["sender_id"],
            "sender_name": rec["sender_name"],
            "sender_type": rec.get("sender_type", "pc"),
            "text": rec.get("text", ""),
            "is_url": bool(rec.get("is_url", False)),
            "has_file": bool(rec.get("has_file", False)),
            "file_name": rec.get("file_name", ""),
            "file_size": int(rec.get("file_size", 0)),
            "mime": rec.get("mime", ""),
            "saved_path": rec.get("saved_path", ""),
            "timestamp": float(rec.get("timestamp", 0)),
        }

    def list_messages(self, since: float = 0.0, limit: int = 120) -> List[Dict[str, Any]]:
        with self._lock:
            items = [
                self._public_record(m)
                for m in self._messages
                if float(m.get("timestamp", 0)) > since
            ]
        return items[-max(1, min(300, limit)) :]

    def _append_and_broadcast(self, rec: Dict[str, Any]) -> Dict[str, Any]:
        with self._lock:
            self._messages.append(rec)
            if len(self._messages) > self.MAX_MESSAGES:
                evicted = self._messages[: -self.MAX_MESSAGES]
                self._messages = self._messages[-self.MAX_MESSAGES :]
                for old in evicted:
                    if old.get("has_file") and old.get("abs_path"):
                        try:
                            Path(old["abs_path"]).unlink(missing_ok=True)
                        except OSError:
                            pass
            self._save_locked()
            public_msg = self._public_record(rec)
            snapshot = [self._public_record(m) for m in self._messages[-120:]]
        self._bus.publish("flow_updated", {"latest": public_msg, "messages": snapshot})
        return public_msg

    def post_text(
        self,
        text: str,
        sender_id: str = "",
        sender_name: str = "",
        sender_type: str = "pc",
    ) -> Optional[Dict[str, Any]]:
        clean = (text or "").strip()
        if not clean:
            return None
        if len(clean) > 16384:
            clean = clean[:16384]

        sid = sender_id or self._config.get("device_id", "")
        sname = sender_name or self._config.get("device_name", "LEHA PC")
        rec = {
            "id": uuid.uuid4().hex[:12],
            "kind": "text",
            "sender_id": sid,
            "sender_name": sname,
            "sender_type": sender_type or "pc",
            "text": clean,
            "is_url": clean.startswith(("http://", "https://")) and (" " not in clean),
            "has_file": False,
            "file_name": "",
            "file_size": 0,
            "mime": "",
            "abs_path": "",
            "timestamp": time.time(),
        }
        return self._append_and_broadcast(rec)

    def post_local_paths(
        self,
        paths: List[str],
        caption: str = "",
        sender_id: str = "",
        sender_name: str = "",
        sender_type: str = "pc",
    ) -> List[Dict[str, Any]]:
        """Attach one or more local PC files into the shared Flow timeline."""
        sid = sender_id or self._config.get("device_id", "")
        sname = sender_name or self._config.get("device_name", "LEHA PC")
        posted: List[Dict[str, Any]] = []

        for idx, raw in enumerate(paths):
            p = Path(raw)
            if not p.is_file():
                continue
            mid = uuid.uuid4().hex[:12]
            safe_name = sanitize_filename(p.name)
            dest = self._media_dir / f"{mid}_{safe_name}"
            shutil.copy2(p, dest)
            mime, _ = mimetypes.guess_type(str(dest))
            rec = {
                "id": mid,
                "kind": _classify_flow_kind(safe_name),
                "sender_id": sid,
                "sender_name": sname,
                "sender_type": sender_type or "pc",
                "text": caption.strip() if idx == 0 else "",
                "is_url": False,
                "has_file": True,
                "file_name": safe_name,
                "file_size": dest.stat().st_size,
                "mime": mime or "application/octet-stream",
                "abs_path": str(dest),
                "timestamp": time.time(),
            }
            posted.append(self._append_and_broadcast(rec))
        return posted

    def post_stream_file(
        self,
        filename: str,
        rfile,
        total_len: int,
        sender_id: str,
        sender_name: str,
        sender_type: str = "phone",
        caption: str = "",
    ) -> Tuple[int, Dict[str, Any]]:
        """Stream an incoming HTTP file/photo upload directly into the shared Flow timeline."""
        mid = uuid.uuid4().hex[:12]
        safe_name = sanitize_filename(filename or "attachment.bin")
        dest = self._media_dir / f"{mid}_{safe_name}"
        tmp = dest.with_suffix(".part")
        remaining = max(0, int(total_len))

        try:
            with open(tmp, "wb") as fp:
                while remaining > 0:
                    chunk = rfile.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        break
                    fp.write(chunk)
                    remaining -= len(chunk)
            os.replace(tmp, dest)
            saved_download_path = ""
            if bool(self._config.get("flow_auto_save_downloads", True)):
                try:
                    recv_base = Path(self._config.get("receive_dir")) / "Flow"
                    policy = self._config.get("duplicate_policy", "rename")
                    dl_target, _ = resolve_destination_path(recv_base, safe_name, policy)
                    if dl_target is not None:
                        shutil.copy2(dest, dl_target)
                        saved_download_path = str(dl_target)
                except OSError:
                    saved_download_path = ""
            mime, _ = mimetypes.guess_type(str(dest))
            rec = {
                "id": mid,
                "kind": _classify_flow_kind(safe_name),
                "sender_id": sender_id or "mobile",
                "sender_name": sender_name or "Mobile",
                "sender_type": sender_type or "phone",
                "text": (caption or "").strip(),
                "is_url": False,
                "has_file": True,
                "file_name": safe_name,
                "file_size": dest.stat().st_size,
                "mime": mime or "application/octet-stream",
                "abs_path": str(dest),
                "saved_path": saved_download_path,
                "timestamp": time.time(),
            }
            pub = self._append_and_broadcast(rec)
            return 200, {"ok": True, "message": pub}
        except Exception as exc:
            tmp.unlink(missing_ok=True)
            return 500, {"ok": False, "error": str(exc)}

    def get_attachment(self, msg_id: str) -> Optional[Tuple[Path, str, str]]:
        with self._lock:
            for m in self._messages:
                if m.get("id") == msg_id and m.get("has_file"):
                    p = Path(m.get("abs_path", ""))
                    if p.is_file():
                        return p, m.get("file_name", p.name), m.get("mime", "application/octet-stream")
        return None

    def delete_message(self, msg_id: str) -> bool:
        removed = None
        with self._lock:
            for idx, m in enumerate(self._messages):
                if m.get("id") == msg_id:
                    removed = self._messages.pop(idx)
                    break
            if removed:
                if removed.get("has_file") and removed.get("abs_path"):
                    try:
                        Path(removed["abs_path"]).unlink(missing_ok=True)
                    except OSError:
                        pass
                self._save_locked()
                snapshot = [self._public_record(m) for m in self._messages[-120:]]
        if removed:
            self._bus.publish("flow_updated", {"deleted_id": msg_id, "messages": snapshot})
            return True
        return False

    def clear_history(self) -> None:
        with self._lock:
            for m in self._messages:
                if m.get("has_file") and m.get("abs_path"):
                    try:
                        Path(m["abs_path"]).unlink(missing_ok=True)
                    except OSError:
                        pass
            self._messages.clear()
            self._save_locked()
        self._bus.publish("flow_updated", {"messages": []})
