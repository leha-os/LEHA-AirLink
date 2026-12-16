"""Streamed TCP file and folder transfer engine with PIN enforcement and telemetry."""

import os
import platform
import socket
import threading
import time
import uuid
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from . import PORT_TRANSFER_TCP, __version__
from .chat import ChatManager
from .config import ConfigManager
from .events import EventBus
from .protocol import (
    CHUNK_SIZE,
    PROTOCOL_SIGNATURE,
    compute_pin_digest,
    recv_json_frame,
    send_json_frame,
    tune_socket_for_speed,
    verify_pin_digest,
)
from .utils import resolve_destination_path


class TransferEngine:
    """Manages bidirectional peer-to-peer file streaming over TCP."""

    def __init__(self, config: ConfigManager, bus: EventBus, chat: ChatManager) -> None:
        self._config = config
        self._bus = bus
        self._chat = chat
        self._lock = threading.RLock()
        self._transfers: Dict[str, Dict] = {}
        self._pending: Dict[str, Tuple[threading.Event, Dict]] = {}
        self._running = False
        self._listening = False
        self._server_sock: Optional[socket.socket] = None

    @property
    def is_listening(self) -> bool:
        return self._listening

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        threading.Thread(target=self._serve_loop, name="leha-tcp-srv", daemon=True).start()

    def stop(self) -> None:
        self._running = False
        self._listening = False
        if self._server_sock:
            try:
                self._server_sock.close()
            except OSError:
                pass

    def get_transfer(self, transfer_id: str) -> Optional[Dict]:
        with self._lock:
            item = self._transfers.get(transfer_id)
            return dict(item) if item else None

    def list_transfers(self, scope: Optional[str] = None) -> List[Dict]:
        with self._lock:
            items = list(self._transfers.values())
        if scope:
            items = [t for t in items if t.get("scope") == scope]
        items.sort(key=lambda t: t.get("created_at", 0), reverse=True)
        return items

    def register_transfer(self, record: Dict) -> None:
        with self._lock:
            self._transfers[record["id"]] = record
        self._bus.publish("transfer_updated", {"transfer": dict(record)})

    def update_transfer(self, transfer_id: str, patch: Dict) -> None:
        with self._lock:
            rec = self._transfers.get(transfer_id)
            if not rec:
                return
            rec.update(patch)
            snapshot = dict(rec)
        self._bus.publish("transfer_updated", {"transfer": snapshot})

    def clear_finished(self, scope: Optional[str] = None) -> None:
        with self._lock:
            finished = [
                tid
                for tid, t in self._transfers.items()
                if t.get("status") in {"completed", "rejected", "error", "skipped"}
                and (scope is None or t.get("scope") == scope)
            ]
            for tid in finished:
                del self._transfers[tid]
        self._bus.publish("transfers_cleared", {"scope": scope})

    def decide_incoming(self, request_id: str, accept: bool) -> bool:
        with self._lock:
            entry = self._pending.get(request_id)
        if not entry:
            return False
        evt, box = entry
        box["accepted"] = accept
        evt.set()
        return True

    def _serve_loop(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._server_sock = srv
        try:
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", PORT_TRANSFER_TCP))
            srv.listen(32)
            srv.settimeout(1.0)
            self._listening = True
        except OSError:
            self._listening = False
            return

        while self._running:
            try:
                conn, addr = srv.accept()
                threading.Thread(target=self._handle_client, args=(conn, addr), daemon=True).start()
            except socket.timeout:
                continue
            except OSError:
                break

    def _handle_client(self, conn: socket.socket, addr: Tuple[str, int]) -> None:
        tune_socket_for_speed(conn)
        conn.settimeout(30.0)
        try:
            frame = recv_json_frame(conn)
            if not frame:
                return
            ftype = frame.get("type")

            if ftype == "ping":
                send_json_frame(
                    conn,
                    {
                        "proto": PROTOCOL_SIGNATURE,
                        "type": "pong",
                        "device_id": self._config.get("device_id"),
                        "name": self._config.get("device_name"),
                        "os": platform.system(),
                        "version": __version__,
                        "pin_required": bool(self._config.get("pair_pin")),
                        "chat_enabled": bool(self._config.get("chat_lan_enabled")),
                    },
                )
                return

            if ftype == "direct_msg":
                res = self._chat.handle_incoming_direct_chat(frame)
                send_json_frame(conn, res)
                return

            if ftype == "file_offer":
                self._handle_incoming_offer(conn, addr, frame, is_offline=False)
                return
            if ftype == "offline_delivery":
                self._handle_incoming_offer(conn, addr, frame, is_offline=True)
                return
        except Exception:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _handle_incoming_offer(self, conn: socket.socket, addr: Tuple[str, int], offer: Dict, is_offline: bool = False) -> None:
        local_pin = self._config.get("pair_pin", "")
        remote_digest = offer.get("pin_digest", "")
        if local_pin and not verify_pin_digest(local_pin, remote_digest):
            send_json_frame(conn, {"accepted": False, "reason": "Pairing PIN mismatch."})
            return

        files_meta = offer.get("files", [])
        total_size = sum(int(f.get("size", 0)) for f in files_meta)
        sender_name = offer.get("sender_name") or addr[0]
        request_id = uuid.uuid4().hex[:12]

        confirm = False if is_offline else bool(self._config.get("confirm_incoming", True))
        if local_pin and self._config.get("auto_accept_pin", False) and verify_pin_digest(local_pin, remote_digest):
            confirm = False

        if confirm:
            evt = threading.Event()
            box: Dict[str, Optional[bool]] = {"accepted": None}
            with self._lock:
                self._pending[request_id] = (evt, box)

            self._bus.publish(
                "incoming_offer_prompt",
                {
                    "request_id": request_id,
                    "sender_name": sender_name,
                    "sender_ip": addr[0],
                    "file_count": len(files_meta),
                    "total_size": total_size,
                    "preview_names": [f.get("rel_path", "") for f in files_meta[:6]],
                },
            )
            decided = evt.wait(timeout=90.0)
            with self._lock:
                self._pending.pop(request_id, None)

            if not decided or not box.get("accepted"):
                send_json_frame(conn, {"accepted": False, "reason": "Declined by recipient."})
                return

        send_json_frame(conn, {"accepted": True})

        transfer_id = uuid.uuid4().hex[:12]
        label = files_meta[0]["rel_path"] if len(files_meta) == 1 else f"{len(files_meta)} tệp"
        self.register_transfer(
            {
                "id": transfer_id,
                "scope": "lan",
                "direction": "receive",
                "peer_name": sender_name,
                "peer_ip": addr[0],
                "label": label,
                "file_count": len(files_meta),
                "total_bytes": total_size,
                "transferred_bytes": 0,
                "speed_bps": 0,
                "progress": 0,
                "status": "active",
                "error": "",
                "saved_path": "",
                "saved_dir": str(Path(self._config.get("receive_dir"))),
                "is_image": False,
                "created_at": time.time(),
            }
        )

        receive_base = Path(self._config.get("receive_dir"))
        policy = self._config.get("duplicate_policy", "rename")
        started = time.time()
        received_total = 0
        last_emit = 0.0

        conn.settimeout(60.0)
        try:
            for meta in files_meta:
                rel_path = meta.get("rel_path", "file.bin")
                fsize = int(meta.get("size", 0))
                dest_path, _ = resolve_destination_path(receive_base, rel_path, policy)

                remaining = fsize
                if dest_path is None:
                    while remaining > 0:
                        chunk = conn.recv(min(CHUNK_SIZE, remaining))
                        if not chunk:
                            raise ConnectionError("Stream closed while skipping duplicate.")
                        remaining -= len(chunk)
                        received_total += len(chunk)
                else:
                    tmp_path = dest_path.with_name(dest_path.name + ".airlink_part")
                    try:
                        with open(tmp_path, "wb") as fp:
                            while remaining > 0:
                                chunk = conn.recv(min(CHUNK_SIZE, remaining))
                                if not chunk:
                                    raise ConnectionError("Connection interrupted mid-stream.")
                                fp.write(chunk)
                                remaining -= len(chunk)
                                received_total += len(chunk)

                                now = time.time()
                                if now - last_emit >= 0.15:
                                    elapsed = max(0.05, now - started)
                                    pct = int((received_total / total_size) * 100) if total_size else 100
                                    self.update_transfer(
                                        transfer_id,
                                        {
                                            "transferred_bytes": received_total,
                                            "speed_bps": int(received_total / elapsed),
                                            "progress": min(100, pct),
                                        },
                                    )
                                    last_emit = now
                        os.replace(tmp_path, dest_path)
                    except Exception:
                        if tmp_path.exists():
                            try:
                                tmp_path.unlink()
                            except OSError:
                                pass
                        raise

            elapsed = max(0.05, time.time() - started)
            self.update_transfer(
                transfer_id,
                {
                    "transferred_bytes": total_size,
                    "speed_bps": int(total_size / elapsed),
                    "progress": 100,
                    "status": "completed",
                },
            )
            send_json_frame(conn, {"done": True})
            if is_offline:
                self._bus.publish(
                    "offline_received",
                    {"sender_name": sender_name, "label": label, "file_count": len(files_meta), "total_bytes": total_size},
                )
        except Exception as exc:
            self.update_transfer(transfer_id, {"status": "error", "error": str(exc)})

    def send_paths_to_peer(self, peer: Dict, paths: List[str]) -> Dict:
        """Build recursive manifest and stream files asynchronously to peer."""
        manifest = self._build_manifest(paths)
        if not manifest:
            return {"ok": False, "error": "No readable files selected."}

        transfer_id = uuid.uuid4().hex[:12]
        total_size = sum(item["size"] for item in manifest)
        label = manifest[0]["rel_path"] if len(manifest) == 1 else f"{len(manifest)} tệp"

        self.register_transfer(
            {
                "id": transfer_id,
                "scope": "lan",
                "direction": "send",
                "peer_name": peer.get("name", peer["ip"]),
                "peer_ip": peer["ip"],
                "label": label,
                "file_count": len(manifest),
                "total_bytes": total_size,
                "transferred_bytes": 0,
                "speed_bps": 0,
                "progress": 0,
                "status": "waiting",
                "error": "",
                "created_at": time.time(),
            }
        )

        threading.Thread(
            target=self._send_worker,
            args=(transfer_id, peer, manifest, total_size),
            daemon=True,
        ).start()
        return {"ok": True, "transfer_id": transfer_id}

    def _build_manifest(self, paths: List[str]) -> List[Dict]:
        manifest: List[Dict] = []
        for raw in paths:
            p = Path(raw)
            if not p.exists():
                continue
            if p.is_file():
                manifest.append({"abs_path": str(p), "rel_path": p.name, "size": p.stat().st_size})
            elif p.is_dir():
                root_name = p.name
                for dirpath, _, filenames in os.walk(p):
                    for fn in filenames:
                        fp = Path(dirpath) / fn
                        try:
                            rel = Path(root_name) / fp.relative_to(p)
                            manifest.append(
                                {
                                    "abs_path": str(fp),
                                    "rel_path": rel.as_posix(),
                                    "size": fp.stat().st_size,
                                }
                            )
                        except OSError:
                            continue
        return manifest

    def _send_worker(self, transfer_id: str, peer: Dict, manifest: List[Dict], total_size: int) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        tune_socket_for_speed(sock)
        sock.settimeout(95.0)
        try:
            sock.connect((peer["ip"], int(peer.get("port", PORT_TRANSFER_TCP))))
            send_json_frame(
                sock,
                {
                    "proto": PROTOCOL_SIGNATURE,
                    "type": "file_offer",
                    "device_id": self._config.get("device_id"),
                    "sender_name": self._config.get("device_name"),
                    "pin_digest": compute_pin_digest(self._config.get("pair_pin", "")),
                    "files": [{"rel_path": m["rel_path"], "size": m["size"]} for m in manifest],
                },
            )
            resp = recv_json_frame(sock)
            if not resp or not resp.get("accepted"):
                self.update_transfer(
                    transfer_id,
                    {"status": "rejected", "error": (resp or {}).get("reason", "Rejected.")},
                )
                return

            self.update_transfer(transfer_id, {"status": "active"})
            started = time.time()
            sent_total = 0
            last_emit = 0.0

            for item in manifest:
                with open(item["abs_path"], "rb") as fp:
                    while True:
                        chunk = fp.read(CHUNK_SIZE)
                        if not chunk:
                            break
                        sock.sendall(chunk)
                        sent_total += len(chunk)
                        now = time.time()
                        if now - last_emit >= 0.15:
                            elapsed = max(0.05, now - started)
                            pct = int((sent_total / total_size) * 100) if total_size else 100
                            self.update_transfer(
                                transfer_id,
                                {
                                    "transferred_bytes": sent_total,
                                    "speed_bps": int(sent_total / elapsed),
                                    "progress": min(100, pct),
                                },
                            )
                            last_emit = now

            try:
                recv_json_frame(sock)
            except Exception:
                pass

            elapsed = max(0.05, time.time() - started)
            self.update_transfer(
                transfer_id,
                {
                    "transferred_bytes": total_size,
                    "speed_bps": int(total_size / elapsed),
                    "progress": 100,
                    "status": "completed",
                },
            )
        except Exception as exc:
            self.update_transfer(transfer_id, {"status": "error", "error": str(exc)})
        finally:
            sock.close()
