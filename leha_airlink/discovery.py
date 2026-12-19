"""UDP LAN peer discovery and direct IP probe service."""

import json
import platform
import socket
import threading
import time
from typing import Callable, Dict, List, Optional

from . import PORT_DISCOVERY_UDP, PORT_TRANSFER_TCP, __version__
from .config import ConfigManager
from .events import EventBus
from .protocol import PROTOCOL_SIGNATURE, recv_json_frame, send_json_frame
from .pro_tools import get_local_mac, normalize_mac
from .utils import get_local_ip


class PeerDiscovery:
    """Broadcasts presence frames on UDP and tracks online LAN nodes."""

    PEER_TTL_SECONDS = 12.0
    BEACON_INTERVAL_SECONDS = 1.2

    def __init__(
        self,
        config: ConfigManager,
        bus: EventBus,
        on_group_chat: Optional[Callable[[Dict], None]] = None,
        on_phone_agent: Optional[Callable[[Dict], None]] = None,
        on_peer_seen: Optional[Callable[[Dict], None]] = None,
    ) -> None:
        self._config = config
        self._bus = bus
        self._on_group_chat = on_group_chat
        self._on_phone_agent = on_phone_agent
        self._on_peer_seen = on_peer_seen
        self._lock = threading.RLock()
        self._peers: Dict[str, Dict] = {}
        self._running = False
        self._listening = False
        self._recv_sock: Optional[socket.socket] = None

    @property
    def is_listening(self) -> bool:
        return self._listening

    def start(self) -> None:
        if self._running:
            return
        self._running = True

        for ip in self._config.get("manual_peers", []):
            threading.Thread(target=self.probe_ip, args=(ip, False), daemon=True).start()

        threading.Thread(target=self._listen_loop, name="leha-udp-rx", daemon=True).start()
        threading.Thread(target=self._beacon_loop, name="leha-udp-tx", daemon=True).start()
        threading.Thread(target=self._cleanup_loop, name="leha-udp-gc", daemon=True).start()

    def stop(self) -> None:
        self._running = False
        self._listening = False
        if self._recv_sock:
            try:
                self._recv_sock.close()
            except OSError:
                pass

    def get_peers(self) -> List[Dict]:
        with self._lock:
            peers = list(self._peers.values())
        peers.sort(key=lambda p: (not p.get("online", False), p.get("name", "").lower()))
        return peers

    def get_peer_by_id(self, peer_id: str) -> Optional[Dict]:
        with self._lock:
            return dict(self._peers[peer_id]) if peer_id in self._peers else None

    def broadcast_group_chat(self, payload: Dict) -> None:
        """Broadcast a LAN group message over UDP."""
        self._send_udp_broadcast(json.dumps(payload, ensure_ascii=False).encode("utf-8"))

    def _send_udp_broadcast(self, data: bytes) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.settimeout(1.0)
            targets = {"255.255.255.255"}
            local_ip = get_local_ip()
            ips = {local_ip}
            try:
                for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
                    ips.add(info[4][0])
            except OSError:
                pass
            for ip_addr in ips:
                parts = ip_addr.split(".")
                if len(parts) == 4 and not ip_addr.startswith("127."):
                    targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")
            for target in targets:
                try:
                    sock.sendto(data, (target, PORT_DISCOVERY_UDP))
                except OSError:
                    pass
            for ip in self._config.get("manual_peers", []):
                try:
                    sock.sendto(data, (ip, PORT_DISCOVERY_UDP))
                except OSError:
                    pass
        finally:
            sock.close()

    def _beacon_loop(self) -> None:
        while self._running:
            try:
                packet = {
                    "proto": PROTOCOL_SIGNATURE,
                    "kind": "presence",
                    "device_id": self._config.get("device_id"),
                    "name": self._config.get("device_name"),
                    "port": PORT_TRANSFER_TCP,
                    "os": platform.system(),
                    "version": __version__,
                    "pin_required": bool(self._config.get("pair_pin")),
                    "chat_enabled": bool(self._config.get("chat_lan_enabled")),
                    "mac": get_local_mac(),
                }
                self._send_udp_broadcast(json.dumps(packet, ensure_ascii=False).encode("utf-8"))
            except Exception:
                pass
            time.sleep(self.BEACON_INTERVAL_SECONDS)

    def _listen_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self._recv_sock = sock
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if hasattr(socket, "SO_REUSEPORT"):
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
                except OSError:
                    pass
            sock.bind(("", PORT_DISCOVERY_UDP))
            sock.settimeout(1.0)
            self._listening = True
        except OSError:
            self._listening = False
            return

        local_id = self._config.get("device_id")
        while self._running:
            try:
                raw, addr = sock.recvfrom(65535)
                msg = json.loads(raw.decode("utf-8"))
                if msg.get("proto") != PROTOCOL_SIGNATURE:
                    continue
                sender_id = msg.get("device_id")
                if not sender_id or sender_id == local_id:
                    continue

                kind = msg.get("kind")
                if kind == "presence":
                    self._upsert_peer(
                        device_id=sender_id,
                        name=msg.get("name") or addr[0],
                        ip=addr[0],
                        port=int(msg.get("port", PORT_TRANSFER_TCP)),
                        os_name=msg.get("os", "PC"),
                        version=msg.get("version", "1.3.0"),
                        pin_required=bool(msg.get("pin_required", False)),
                        chat_enabled=bool(msg.get("chat_enabled", True)),
                        manual=False,
                        mac=str(msg.get("mac", "")),
                    )
                elif kind == "lan_group_msg" and self._on_group_chat:
                    msg["sender_ip"] = addr[0]
                    self._on_group_chat(msg)
                elif kind == "phone_agent" and self._on_phone_agent:
                    msg["sender_ip"] = addr[0]
                    self._on_phone_agent(msg)
            except socket.timeout:
                continue
            except Exception:
                continue

    def _upsert_peer(
        self,
        device_id: str,
        name: str,
        ip: str,
        port: int,
        os_name: str,
        version: str,
        pin_required: bool,
        chat_enabled: bool,
        manual: bool,
        mac: str = "",
    ) -> None:
        now = time.time()
        changed = False
        with self._lock:
            existing = self._peers.get(device_id)
            record = {
                "device_id": device_id,
                "name": name,
                "ip": ip,
                "port": port,
                "os": os_name,
                "version": version,
                "pin_required": pin_required,
                "chat_enabled": chat_enabled,
                "manual": manual or (existing.get("manual", False) if existing else False),
                "mac": normalize_mac(mac) or (existing.get("mac", "") if existing else ""),
                "online": True,
                "last_seen": now,
            }
            if not existing or (
                existing["name"] != name
                or existing["ip"] != ip
                or existing["pin_required"] != pin_required
                or existing["chat_enabled"] != chat_enabled
                or not existing["online"]
            ):
                changed = True
            self._peers[device_id] = record

        norm_mac = normalize_mac(mac)
        if norm_mac:
            hosts = list(self._config.get("known_wol_hosts", []) or [])
            updated_hosts = [h for h in hosts if h.get("mac") != norm_mac]
            updated_hosts.insert(0, {"name": name, "ip": ip, "mac": norm_mac})
            if updated_hosts != hosts:
                self._config.update({"known_wol_hosts": updated_hosts[:24]})
        if self._on_peer_seen:
            try:
                self._on_peer_seen(dict(record))
            except Exception:
                pass
        if changed:
            self._bus.publish("peers_updated", {"peers": self.get_peers()})

    def _cleanup_loop(self) -> None:
        while self._running:
            time.sleep(3.0)
            now = time.time()
            changed = False
            with self._lock:
                expired = []
                for pid, peer in self._peers.items():
                    if now - peer["last_seen"] > self.PEER_TTL_SECONDS:
                        if peer.get("manual"):
                            if peer["online"]:
                                peer["online"] = False
                                changed = True
                        else:
                            expired.append(pid)
                            changed = True
                for pid in expired:
                    del self._peers[pid]
            if changed:
                self._bus.publish("peers_updated", {"peers": self.get_peers()})

    def probe_ip(self, ip: str, persist: bool = True) -> Dict:
        """Directly verify and register a peer by IPv4 address."""
        clean_ip = ip.strip()
        if not clean_ip:
            return {"ok": False, "error": "IP address cannot be empty."}

        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(3.0)
        try:
            sock.connect((clean_ip, PORT_TRANSFER_TCP))
            send_json_frame(
                sock,
                {"proto": PROTOCOL_SIGNATURE, "type": "ping", "device_id": self._config.get("device_id")},
            )
            resp = recv_json_frame(sock)
            if resp and resp.get("type") == "pong":
                peer_id = resp.get("device_id") or f"node-{clean_ip}"
                self._upsert_peer(
                    device_id=peer_id,
                    name=resp.get("name") or clean_ip,
                    ip=clean_ip,
                    port=PORT_TRANSFER_TCP,
                    os_name=resp.get("os", "PC"),
                    version=resp.get("version", "1.3.0"),
                    pin_required=bool(resp.get("pin_required", False)),
                    chat_enabled=bool(resp.get("chat_enabled", True)),
                    manual=True,
                )
                if persist:
                    saved = list(self._config.get("manual_peers", []))
                    if clean_ip not in saved:
                        saved.append(clean_ip)
                        self._config.update({"manual_peers": saved})
                return {"ok": True, "peer": self.get_peer_by_id(peer_id)}
            return {"ok": False, "error": "Host replied with an incompatible protocol."}
        except OSError as exc:
            return {"ok": False, "error": f"Unable to connect to {clean_ip}:{PORT_TRANSFER_TCP} ({exc})"}
        finally:
            sock.close()

    def scan_subnet(self) -> List[Dict]:
        """Actively probe the local /24 subnet on TCP 53411 for PCs even when UDP broadcast is filtered."""
        from concurrent.futures import ThreadPoolExecutor

        local_ip = get_local_ip()
        parts = local_ip.split(".")
        if len(parts) != 4 or local_ip.startswith("127."):
            return self.get_peers()
        prefix = f"{parts[0]}.{parts[1]}.{parts[2]}"
        candidates = [f"{prefix}.{i}" for i in range(1, 255) if f"{prefix}.{i}" != local_ip]

        def _check(ip: str) -> None:
            sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            sock.settimeout(0.35)
            try:
                if sock.connect_ex((ip, PORT_TRANSFER_TCP)) == 0:
                    sock.close()
                    self.probe_ip(ip, persist=False)
                    return
            except OSError:
                pass
            finally:
                try:
                    sock.close()
                except OSError:
                    pass

        with ThreadPoolExecutor(max_workers=48) as ex:
            list(ex.map(_check, candidates))
        return self.get_peers()
