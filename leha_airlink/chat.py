"""Unified LAN messaging and optional AES-256-GCM remote relay client."""

import json
import socket
import threading
import time
import urllib.request
import uuid
from typing import Dict, List

from . import PORT_TRANSFER_TCP
from .config import ConfigManager
from .events import EventBus
from .protocol import PROTOCOL_SIGNATURE, compute_pin_digest, recv_json_frame, send_json_frame


class ChatManager:
    """Coordinates LAN broadcasts, direct TCP messages, and remote E2EE relay rooms."""

    MAX_HISTORY = 300

    def __init__(self, config: ConfigManager, bus: EventBus) -> None:
        self._config = config
        self._bus = bus
        self._lock = threading.RLock()
        self._lan_channels: Dict[str, List[Dict]] = {"__lan_room__": []}
        self._remote_channels: Dict[str, List[Dict]] = {"__remote_room__": []}
        self._remote_peers: List[Dict] = []
        self._running = False
        self._last_relay_ts = 0.0
        self._discovery = None

    def bind_discovery(self, discovery) -> None:
        self._discovery = discovery

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        threading.Thread(target=self._remote_poll_loop, name="leha-relay-sync", daemon=True).start()

    def stop(self) -> None:
        self._running = False

    def get_lan_channels(self) -> Dict[str, List[Dict]]:
        with self._lock:
            return {k: list(v) for k, v in self._lan_channels.items()}

    def get_remote_state(self) -> Dict:
        with self._lock:
            return {
                "enabled": bool(self._config.get("chat_remote_enabled")),
                "relay_url": self._config.get("remote_relay_url", ""),
                "room_code": self._config.get("remote_room_code", "leha-vault"),
                "peers": list(self._remote_peers),
                "channels": {k: list(v) for k, v in self._remote_channels.items()},
            }

    def _record_lan(self, channel_id: str, msg: Dict) -> None:
        with self._lock:
            bucket = self._lan_channels.setdefault(channel_id, [])
            if any(m.get("id") == msg.get("id") for m in bucket):
                return
            bucket.append(msg)
            if len(bucket) > self.MAX_HISTORY:
                del bucket[:-self.MAX_HISTORY]
        self._bus.publish("chat_lan_message", {"channel_id": channel_id, "message": msg})

    def _record_remote(self, channel_id: str, msg: Dict) -> None:
        with self._lock:
            bucket = self._remote_channels.setdefault(channel_id, [])
            if any(m.get("id") == msg.get("id") for m in bucket):
                return
            bucket.append(msg)
            if len(bucket) > self.MAX_HISTORY:
                del bucket[:-self.MAX_HISTORY]
        self._bus.publish("chat_remote_message", {"channel_id": channel_id, "message": msg})

    def handle_incoming_group_chat(self, packet: Dict) -> None:
        if not self._config.get("chat_lan_enabled"):
            return
        local_pin = self._config.get("pair_pin", "")
        if local_pin and packet.get("pin_digest") != compute_pin_digest(local_pin):
            return
        msg = {
            "id": packet.get("msg_id") or uuid.uuid4().hex,
            "sender_id": packet.get("device_id", ""),
            "sender_name": packet.get("sender_name", "Node"),
            "text": packet.get("text", ""),
            "timestamp": packet.get("timestamp", time.time()),
            "incoming": True,
        }
        self._record_lan("__lan_room__", msg)

    def handle_incoming_direct_chat(self, frame: Dict) -> Dict:
        if not self._config.get("chat_lan_enabled"):
            return {"ok": False, "error": "Recipient has disabled LAN messaging."}
        local_pin = self._config.get("pair_pin", "")
        if local_pin and frame.get("pin_digest") != compute_pin_digest(local_pin):
            return {"ok": False, "error": "Pairing PIN mismatch."}

        sender_id = frame.get("device_id", "unknown")
        msg = {
            "id": frame.get("msg_id") or uuid.uuid4().hex,
            "sender_id": sender_id,
            "sender_name": frame.get("sender_name", "Node"),
            "text": frame.get("text", ""),
            "timestamp": frame.get("timestamp", time.time()),
            "incoming": True,
        }
        self._record_lan(sender_id, msg)
        return {"ok": True}

    def send_lan_message(self, channel_id: str, text: str) -> Dict:
        clean = (text or "").strip()
        if not clean:
            return {"ok": False, "error": "Message cannot be empty."}
        if not self._config.get("chat_lan_enabled"):
            return {"ok": False, "error": "LAN messaging is disabled."}

        msg_id = uuid.uuid4().hex
        now = time.time()
        local_id = self._config.get("device_id")
        local_name = self._config.get("device_name")
        pin_digest = compute_pin_digest(self._config.get("pair_pin", ""))

        if channel_id == "__lan_room__":
            if self._discovery:
                self._discovery.broadcast_group_chat(
                    {
                        "proto": PROTOCOL_SIGNATURE,
                        "kind": "lan_group_msg",
                        "msg_id": msg_id,
                        "device_id": local_id,
                        "sender_name": local_name,
                        "text": clean,
                        "timestamp": now,
                        "pin_digest": pin_digest,
                    }
                )
            msg = {
                "id": msg_id,
                "sender_id": local_id,
                "sender_name": local_name,
                "text": clean,
                "timestamp": now,
                "incoming": False,
            }
            self._record_lan("__lan_room__", msg)
            return {"ok": True, "message": msg}

        if not self._discovery:
            return {"ok": False, "error": "Discovery service offline."}
        peer = self._discovery.get_peer_by_id(channel_id)
        if not peer:
            return {"ok": False, "error": "Target peer is offline."}

        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(5.0)
        try:
            sock.connect((peer["ip"], int(peer.get("port", PORT_TRANSFER_TCP))))
            send_json_frame(
                sock,
                {
                    "proto": PROTOCOL_SIGNATURE,
                    "type": "direct_msg",
                    "msg_id": msg_id,
                    "device_id": local_id,
                    "sender_name": local_name,
                    "text": clean,
                    "timestamp": now,
                    "pin_digest": pin_digest,
                },
            )
            resp = recv_json_frame(sock)
            if not resp or not resp.get("ok"):
                return {"ok": False, "error": (resp or {}).get("error", "Message rejected.")}
        except OSError as exc:
            return {"ok": False, "error": f"Connection failed: {exc}"}
        finally:
            sock.close()

        msg = {
            "id": msg_id,
            "sender_id": local_id,
            "sender_name": local_name,
            "text": clean,
            "timestamp": now,
            "incoming": False,
        }
        self._record_lan(channel_id, msg)
        return {"ok": True, "message": msg}

    def send_remote_message(self, channel_id: str, ciphertext: str, iv: str, preview: str = "") -> Dict:
        """Dispatch an already client-encrypted payload to the configured relay."""
        if not self._config.get("chat_remote_enabled"):
            return {"ok": False, "error": "Remote E2EE messaging is disabled."}

        msg_id = uuid.uuid4().hex
        now = time.time()
        local_id = self._config.get("device_id")
        local_name = self._config.get("device_name")
        relay_url = (self._config.get("remote_relay_url") or "").strip().rstrip("/")
        room = (self._config.get("remote_room_code") or "leha-vault").strip()

        payload = {
            "id": msg_id,
            "room": room,
            "channel_id": channel_id,
            "sender_id": local_id,
            "sender_name": local_name,
            "ciphertext": ciphertext,
            "iv": iv,
            "timestamp": now,
        }

        if relay_url:
            try:
                req = urllib.request.Request(
                    f"{relay_url}/api/messages",
                    data=json.dumps(payload).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=5) as resp:
                    if resp.status >= 400:
                        return {"ok": False, "error": f"Relay error HTTP {resp.status}"}
            except Exception as exc:
                return {"ok": False, "error": f"Relay unreachable: {exc}"}

        local_rec = dict(payload)
        local_rec["incoming"] = False
        if preview:
            local_rec["text"] = preview
        self._record_remote(channel_id, local_rec)
        return {"ok": True, "message": local_rec}

    def _remote_poll_loop(self) -> None:
        while self._running:
            time.sleep(2.5)
            if not self._config.get("chat_remote_enabled"):
                continue
            relay_url = (self._config.get("remote_relay_url") or "").strip().rstrip("/")
            if not relay_url:
                continue
            room = (self._config.get("remote_room_code") or "leha-vault").strip()
            local_id = self._config.get("device_id")
            local_name = self._config.get("device_name")
            try:
                hb_req = urllib.request.Request(
                    f"{relay_url}/api/heartbeat",
                    data=json.dumps(
                        {"room": room, "device_id": local_id, "name": local_name}
                    ).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(hb_req, timeout=4) as resp:
                    hb_data = json.loads(resp.read().decode("utf-8"))
                    peers = [p for p in hb_data.get("peers", []) if p.get("device_id") != local_id]
                    with self._lock:
                        self._remote_peers = peers
                    self._bus.publish("remote_peers_updated", {"peers": peers})

                poll_url = f"{relay_url}/api/messages?room={room}&since={self._last_relay_ts}"
                with urllib.request.urlopen(poll_url, timeout=4) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                    for item in data.get("messages", []):
                        ts = float(item.get("timestamp", 0))
                        if ts > self._last_relay_ts:
                            self._last_relay_ts = ts
                        if item.get("sender_id") == local_id:
                            continue
                        ch = item.get("channel_id") or "__remote_room__"
                        if ch == local_id:
                            ch = item.get("sender_id")
                        item["incoming"] = True
                        self._record_remote(ch, item)
            except Exception:
                continue
