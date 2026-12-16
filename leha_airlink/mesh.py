"""Multi-device mesh registry and persistent store-and-forward offline transfer queue."""

import datetime
import json
import os
import platform
import shutil
import socket
import threading
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from . import PORT_MOBILE_HTTP, PORT_PHONE_AGENT_HTTP, PORT_TRANSFER_TCP
from .config import ConfigManager, _default_config_dir
from .events import EventBus
from .pro_tools import get_local_mac, normalize_mac
from .protocol import CHUNK_SIZE, compute_pin_digest, recv_json_frame, send_json_frame, tune_socket_for_speed
from .utils import get_local_ip, sanitize_filename


class MeshDeviceRegistry:
    """Maintains the unified list of synced PC, Phone, and Tablet nodes across Online and Offline states."""

    STALE_SECONDS = 35.0

    def __init__(self, config: ConfigManager, bus: EventBus) -> None:
        self._config = config
        self._bus = bus
        self._lock = threading.RLock()
        self._store_path = _default_config_dir() / "mesh_devices.json"
        self._devices: Dict[str, Dict[str, Any]] = {}
        self._running = False
        self._load()

    def _load(self) -> None:
        with self._lock:
            if self._store_path.exists():
                try:
                    data = json.loads(self._store_path.read_text(encoding="utf-8"))
                    if isinstance(data, dict):
                        for did, rec in data.items():
                            if isinstance(rec, dict):
                                rec["online"] = False
                                rec["remote_screen_active"] = False
                                self._devices[did] = rec
                except (OSError, json.JSONDecodeError):
                    pass

    def _save_locked(self) -> None:
        try:
            tmp = self._store_path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._devices, indent=2, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self._store_path)
        except OSError:
            pass

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        threading.Thread(target=self._stale_loop, name="leha-mesh-gc", daemon=True).start()

    def stop(self) -> None:
        self._running = False

    def _stale_loop(self) -> None:
        while self._running:
            time.sleep(5.0)
            now = time.time()
            changed = False
            with self._lock:
                for rec in self._devices.values():
                    if rec.get("online") and (now - float(rec.get("last_seen", 0))) > self.STALE_SECONDS:
                        rec["online"] = False
                        rec["remote_screen_active"] = False
                        changed = True
            if changed:
                self._bus.publish("mesh_updated", {"devices": self.list_devices()})

    def get_self_record(self) -> Dict[str, Any]:
        return {
            "device_id": self._config.get("device_id"),
            "name": self._config.get("device_name"),
            "device_type": "pc",
            "os": platform.system(),
            "ip": get_local_ip(),
            "transfer_port": PORT_TRANSFER_TCP,
            "mobile_port": PORT_MOBILE_HTTP,
            "agent_port": 0,
            "mac": get_local_mac(),
            "online": True,
            "is_self": True,
            "remote_screen_active": bool(self._config.get("remote_full_control", True)),
            "last_seen": time.time(),
        }

    def upsert_device(
        self,
        device_id: str,
        name: str,
        device_type: str,
        ip: str,
        os_name: str = "",
        transfer_port: int = PORT_TRANSFER_TCP,
        agent_port: int = PORT_PHONE_AGENT_HTTP,
        mac: str = "",
        online: bool = True,
        remote_screen_active: bool = False,
    ) -> Dict[str, Any]:
        clean_id = (device_id or "").strip()
        if not clean_id or clean_id == self._config.get("device_id"):
            return self.get_self_record()

        norm_mac = normalize_mac(mac) or ""
        now = time.time()
        changed = False

        with self._lock:
            existing = self._devices.get(clean_id, {})
            dtype = device_type if device_type in {"pc", "phone", "tablet"} else existing.get("device_type", "phone")
            rec = {
                "device_id": clean_id,
                "name": (name or existing.get("name") or ip or clean_id).strip(),
                "device_type": dtype,
                "os": os_name or existing.get("os") or ("Android" if dtype != "pc" else "Windows"),
                "ip": ip or existing.get("ip", ""),
                "transfer_port": int(transfer_port or existing.get("transfer_port", PORT_TRANSFER_TCP)),
                "agent_port": int(agent_port or existing.get("agent_port", PORT_PHONE_AGENT_HTTP)),
                "mac": norm_mac or existing.get("mac", ""),
                "online": bool(online),
                "is_self": False,
                "remote_screen_active": bool(remote_screen_active),
                "last_seen": now if online else float(existing.get("last_seen", now)),
            }

            if (
                not existing
                or existing.get("name") != rec["name"]
                or existing.get("ip") != rec["ip"]
                or existing.get("online") != rec["online"]
                or existing.get("device_type") != rec["device_type"]
                or existing.get("remote_screen_active") != rec["remote_screen_active"]
                or existing.get("mac") != rec["mac"]
            ):
                changed = True

            self._devices[clean_id] = rec
            if changed:
                self._save_locked()

        if norm_mac and dtype == "pc":
            hosts = list(self._config.get("known_wol_hosts", []) or [])
            if not any(h.get("mac") == norm_mac for h in hosts):
                hosts.insert(0, {"name": rec["name"], "ip": rec["ip"], "mac": norm_mac})
                self._config.update({"known_wol_hosts": hosts[:24]})

        if changed:
            self._bus.publish("mesh_updated", {"devices": self.list_devices()})
        return dict(rec)

    def remove_device(self, device_id: str) -> List[Dict[str, Any]]:
        with self._lock:
            self._devices.pop(device_id, None)
            self._save_locked()
        devices = self.list_devices()
        self._bus.publish("mesh_updated", {"devices": devices})
        return devices

    def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        if device_id == self._config.get("device_id"):
            return self.get_self_record()
        with self._lock:
            rec = self._devices.get(device_id)
            return dict(rec) if rec else None

    def list_devices(self, include_self: bool = True) -> List[Dict[str, Any]]:
        with self._lock:
            others = [dict(v) for v in self._devices.values()]
        others.sort(key=lambda d: (not d.get("online", False), d.get("name", "").lower()))
        if include_self:
            return [self.get_self_record()] + others
        return others


class OfflineQueueManager:
    """Persistent store-and-forward queue that automatically delivers files once the target device wakes up."""

    TTL_SECONDS = 14 * 24 * 3600

    def __init__(self, config: ConfigManager, bus: EventBus, mesh: MeshDeviceRegistry) -> None:
        self._config = config
        self._bus = bus
        self._mesh = mesh
        self._lock = threading.RLock()
        self._dir = _default_config_dir() / "offline_queue"
        self._dir.mkdir(parents=True, exist_ok=True)
        self._index_path = self._dir / "queue.json"
        self._items: Dict[str, Dict[str, Any]] = {}
        self._delivering_ids = set()
        self._running = False
        self._load()

    def _load(self) -> None:
        with self._lock:
            if self._index_path.exists():
                try:
                    raw = json.loads(self._index_path.read_text(encoding="utf-8"))
                    if isinstance(raw, dict):
                        for iid, rec in raw.items():
                            blob = Path(rec.get("blob_path", ""))
                            if blob.is_file():
                                self._items[iid] = rec
                except (OSError, json.JSONDecodeError):
                    pass
            self._save_locked()

    def _save_locked(self) -> None:
        try:
            tmp = self._index_path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._items, indent=2, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self._index_path)
        except OSError:
            pass

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        threading.Thread(target=self._delivery_loop, name="leha-offline-deliver", daemon=True).start()

    def stop(self) -> None:
        self._running = False

    def list_queue(self) -> List[Dict[str, Any]]:
        with self._lock:
            items = [self._public_item(v) for v in self._items.values()]
        items.sort(key=lambda x: x.get("created_at", 0), reverse=True)
        return items

    def list_inbox_for_device(self, target_device_id: str) -> List[Dict[str, Any]]:
        with self._lock:
            items = [
                self._public_item(v)
                for v in self._items.values()
                if v.get("target_device_id") == target_device_id and v.get("status") == "queued"
            ]
        items.sort(key=lambda x: x.get("created_at", 0))
        return items

    def get_item_blob(self, item_id: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            rec = self._items.get(item_id)
            if not rec or not os.path.isfile(rec.get("blob_path", "")):
                return None
            return dict(rec)

    @staticmethod
    def _public_item(rec: Dict[str, Any]) -> Dict[str, Any]:
        return {
            "id": rec["id"],
            "target_device_id": rec["target_device_id"],
            "target_name": rec["target_name"],
            "sender_device_id": rec["sender_device_id"],
            "sender_name": rec["sender_name"],
            "filename": rec["filename"],
            "size": rec["size"],
            "status": rec["status"],
            "created_at": rec["created_at"],
            "delivered_at": rec.get("delivered_at", 0),
        }

    def enqueue_local_paths(
        self,
        target_device_id: str,
        target_name: str,
        paths: List[str],
        sender_id: str = "",
        sender_name: str = "",
    ) -> Dict[str, Any]:
        """Copy local files/folders into the persistent offline outbox for the specified target device."""
        if not target_device_id:
            return {"ok": False, "error": "Chưa chọn thiết bị đích."}

        sender_id = sender_id or self._config.get("device_id", "")
        sender_name = sender_name or self._config.get("device_name", "LEHA PC")
        queued_items: List[Dict[str, Any]] = []

        expanded: List[Tuple[Path, str]] = []
        for raw in paths:
            p = Path(raw)
            if not p.exists():
                continue
            if p.is_file():
                expanded.append((p, p.name))
            elif p.is_dir():
                for dp, _, fns in os.walk(p):
                    for fn in fns:
                        fp = Path(dp) / fn
                        expanded.append((fp, fp.name))

        if not expanded:
            return {"ok": False, "error": "Không có tệp hợp lệ để đưa vào hàng đợi offline."}

        for src_path, display_name in expanded:
            iid = uuid.uuid4().hex[:12]
            safe_name = sanitize_filename(display_name)
            blob_path = self._dir / f"{iid}_{safe_name}"
            shutil.copy2(src_path, blob_path)
            rec = {
                "id": iid,
                "target_device_id": target_device_id,
                "target_name": target_name or target_device_id,
                "sender_device_id": sender_id,
                "sender_name": sender_name,
                "filename": safe_name,
                "size": blob_path.stat().st_size,
                "blob_path": str(blob_path),
                "status": "queued",
                "created_at": time.time(),
                "delivered_at": 0,
            }
            with self._lock:
                self._items[iid] = rec
                self._save_locked()
            queued_items.append(self._public_item(rec))

        self._bus.publish("offline_queue_updated", {"items": self.list_queue()})
        return {"ok": True, "queued": len(queued_items), "items": queued_items}

    def enqueue_stream(
        self,
        target_device_id: str,
        target_name: str,
        sender_id: str,
        sender_name: str,
        filename: str,
        rfile,
        total_len: int,
    ) -> Tuple[int, Dict[str, Any]]:
        """Stream an incoming HTTP upload directly into the offline queue (e.g. Fold 7 -> Offline Tab S9)."""
        if not target_device_id:
            return 400, {"ok": False, "error": "Missing target_id"}

        iid = uuid.uuid4().hex[:12]
        safe_name = sanitize_filename(filename)
        blob_path = self._dir / f"{iid}_{safe_name}"
        tmp_path = blob_path.with_suffix(".part")
        remaining = max(0, int(total_len))
        try:
            with open(tmp_path, "wb") as fp:
                while remaining > 0:
                    chunk = rfile.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        break
                    fp.write(chunk)
                    remaining -= len(chunk)
            os.replace(tmp_path, blob_path)
            rec = {
                "id": iid,
                "target_device_id": target_device_id,
                "target_name": target_name or target_device_id,
                "sender_device_id": sender_id or "remote",
                "sender_name": sender_name or "Thiết bị di động",
                "filename": safe_name,
                "size": blob_path.stat().st_size,
                "blob_path": str(blob_path),
                "status": "queued",
                "created_at": time.time(),
                "delivered_at": 0,
            }
            with self._lock:
                self._items[iid] = rec
                self._save_locked()
            self._bus.publish("offline_queue_updated", {"items": self.list_queue()})
            return 200, {"ok": True, "item": self._public_item(rec)}
        except Exception as exc:
            tmp_path.unlink(missing_ok=True)
            return 500, {"ok": False, "error": str(exc)}

    def mark_delivered(self, item_id: str) -> bool:
        removed_rec = None
        with self._lock:
            rec = self._items.pop(item_id, None)
            if rec:
                removed_rec = dict(rec)
                try:
                    Path(rec["blob_path"]).unlink(missing_ok=True)
                except OSError:
                    pass
                self._save_locked()
        if removed_rec:
            self._bus.publish("offline_queue_updated", {"items": self.list_queue()})
            self._bus.publish(
                "offline_delivered",
                {
                    "id": removed_rec["id"],
                    "filename": removed_rec["filename"],
                    "target_name": removed_rec["target_name"],
                    "size": removed_rec["size"],
                },
            )
            return True
        return False

    def cancel_item(self, item_id: str) -> bool:
        with self._lock:
            rec = self._items.pop(item_id, None)
            if not rec:
                return False
            try:
                Path(rec["blob_path"]).unlink(missing_ok=True)
            except OSError:
                pass
            self._save_locked()
        self._bus.publish("offline_queue_updated", {"items": self.list_queue()})
        return True

    def _delivery_loop(self) -> None:
        """Background watcher that auto-delivers queued offline files the moment a target PC comes online."""
        while self._running:
            time.sleep(4.0)
            now = time.time()
            candidates: List[Dict[str, Any]] = []
            expired_ids: List[str] = []

            with self._lock:
                for iid, rec in self._items.items():
                    if now - float(rec.get("created_at", now)) > self.TTL_SECONDS:
                        expired_ids.append(iid)
                        continue
                    if rec.get("status") == "queued" and iid not in self._delivering_ids:
                        candidates.append(dict(rec))

            for iid in expired_ids:
                self.cancel_item(iid)

            for rec in candidates:
                target = self._mesh.get_device(rec["target_device_id"])
                if not target or not target.get("online") or target.get("is_self"):
                    continue
                if target.get("device_type") == "pc" and target.get("ip"):
                    self._delivering_ids.add(rec["id"])
                    threading.Thread(
                        target=self._deliver_to_pc_worker,
                        args=(rec, target),
                        daemon=True,
                    ).start()

    def _deliver_to_pc_worker(self, rec: Dict[str, Any], target: Dict[str, Any]) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        tune_socket_for_speed(sock)
        sock.settimeout(30.0)
        try:
            blob = Path(rec["blob_path"])
            if not blob.is_file():
                return
            fsize = blob.stat().st_size
            sock.connect((target["ip"], int(target.get("transfer_port", PORT_TRANSFER_TCP))))
            send_json_frame(
                sock,
                {
                    "proto": "LEHA-LINK/1.0",
                    "type": "offline_delivery",
                    "device_id": rec["sender_device_id"],
                    "sender_name": rec["sender_name"],
                    "pin_digest": compute_pin_digest(self._config.get("pair_pin", "")),
                    "files": [{"rel_path": rec["filename"], "size": fsize}],
                },
            )
            resp = recv_json_frame(sock)
            if not resp or not resp.get("accepted"):
                return
            with open(blob, "rb") as fp:
                while True:
                    chunk = fp.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    sock.sendall(chunk)
            done = recv_json_frame(sock)
            if done and done.get("done"):
                self.mark_delivered(rec["id"])
        except Exception:
            pass
        finally:
            self._delivering_ids.discard(rec["id"])
            try:
                sock.close()
            except OSError:
                pass
