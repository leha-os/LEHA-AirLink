"""Zero-dependency E2EE relay server for LEHA AirLink remote messaging and encrypted file drops.

Stores only client-encrypted ciphertext messages and encrypted binary blobs in memory.
"""

import argparse
import json
import threading
import time
import urllib.parse
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Dict, List, Optional

TTL_SECONDS = 7 * 24 * 3600
FILE_TTL_SECONDS = 24 * 3600
MAX_FILE_BYTES = 100 * 1024 * 1024  # 100 MB per encrypted relay drop
PEER_TIMEOUT_SECONDS = 20.0


class RelayStore:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._messages: Dict[str, List[Dict]] = {}
        self._peers: Dict[str, Dict[str, Dict]] = {}
        self._files: Dict[str, Dict] = {}

    def heartbeat(self, room: str, device_id: str, name: str) -> List[Dict]:
        now = time.time()
        with self._lock:
            room_peers = self._peers.setdefault(room, {})
            room_peers[device_id] = {"device_id": device_id, "name": name, "last_seen": now}
            stale = [pid for pid, p in room_peers.items() if now - p["last_seen"] > PEER_TIMEOUT_SECONDS]
            for pid in stale:
                del room_peers[pid]
            return list(room_peers.values())

    def push_message(self, payload: Dict) -> None:
        room = payload.get("room") or "leha-vault"
        now = time.time()
        payload.setdefault("timestamp", now)
        with self._lock:
            bucket = self._messages.setdefault(room, [])
            bucket.append(payload)
            cutoff = now - TTL_SECONDS
            self._messages[room] = [m for m in bucket if float(m.get("timestamp", 0)) >= cutoff][-500:]

    def get_messages(self, room: str, since: float) -> List[Dict]:
        with self._lock:
            bucket = self._messages.get(room, [])
            return [m for m in bucket if float(m.get("timestamp", 0)) > since]

    def store_encrypted_file(self, room: str, meta_name: str, iv: str, blob: bytes) -> str:
        now = time.time()
        fid = uuid.uuid4().hex[:12]
        with self._lock:
            cutoff = now - FILE_TTL_SECONDS
            expired = [k for k, v in self._files.items() if v["created_at"] < cutoff]
            for k in expired:
                del self._files[k]
            self._files[fid] = {
                "id": fid,
                "room": room,
                "name": meta_name,
                "iv": iv,
                "blob": blob,
                "size": len(blob),
                "created_at": now,
            }
        return fid

    def list_files(self, room: str) -> List[Dict]:
        now = time.time()
        cutoff = now - FILE_TTL_SECONDS
        with self._lock:
            return [
                {"id": v["id"], "name": v["name"], "iv": v["iv"], "size": v["size"], "created_at": v["created_at"]}
                for v in self._files.values()
                if v["room"] == room and v["created_at"] >= cutoff
            ]

    def get_file(self, fid: str) -> Optional[Dict]:
        with self._lock:
            return self._files.get(fid)


def run_relay(host: str, port: int) -> None:
    store = RelayStore()

    class RelayHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args) -> None:
            return

        def _send_json(self, status: int, data: Dict) -> None:
            raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            if parsed.path == "/api/messages":
                room = (qs.get("room") or ["leha-vault"])[0]
                since = float((qs.get("since") or ["0"])[0])
                self._send_json(200, {"ok": True, "messages": store.get_messages(room, since)})
                return
            if parsed.path == "/api/files":
                room = (qs.get("room") or ["leha-vault"])[0]
                self._send_json(200, {"ok": True, "files": store.list_files(room)})
                return
            if parsed.path.startswith("/api/files/"):
                fid = parsed.path.split("/")[-1]
                item = store.get_file(fid)
                if not item:
                    self._send_json(404, {"ok": False, "error": "File expired or not found"})
                    return
                blob = item["blob"]
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(len(blob)))
                self.send_header("X-File-Name", urllib.parse.quote(item["name"]))
                self.send_header("X-File-IV", item["iv"])
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                self.wfile.write(blob)
                return
            self._send_json(200, {"service": "LEHA AirLink Relay", "version": "1.3.0", "status": "ok"})

        def do_POST(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            length = int(self.headers.get("Content-Length", "0"))

            if parsed.path == "/api/files":
                if length <= 0 or length > MAX_FILE_BYTES:
                    self._send_json(400, {"ok": False, "error": "Invalid payload size (max 100MB)."})
                    return
                room = (qs.get("room") or ["leha-vault"])[0]
                name = urllib.parse.unquote((qs.get("name") or ["encrypted.bin"])[0])
                iv = (qs.get("iv") or [""])[0]
                blob = self.rfile.read(length)
                fid = store.store_encrypted_file(room, name, iv, blob)
                self._send_json(200, {"ok": True, "id": fid})
                return

            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            if parsed.path == "/api/heartbeat":
                peers = store.heartbeat(
                    body.get("room", "leha-vault"),
                    body.get("device_id", ""),
                    body.get("name", "Node"),
                )
                self._send_json(200, {"ok": True, "peers": peers})
                return
            if parsed.path == "/api/messages":
                store.push_message(body)
                self._send_json(200, {"ok": True})
                return
            self._send_json(404, {"ok": False})

    srv = ThreadingHTTPServer((host, port), RelayHandler)
    print(f"LEHA AirLink E2EE Relay listening on http://{host}:{port}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="LEHA AirLink E2EE Relay Server")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=53420)
    args = parser.parse_args()
    run_relay(args.host, args.port)
