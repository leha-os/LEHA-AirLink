"""Wire framing, socket throughput tuning, and HMAC PIN authentication primitives."""

import hashlib
import hmac
import json
import socket
import struct
from typing import Any, Dict, Optional

PROTOCOL_SIGNATURE = "LEHA-LINK/1.0"
CHUNK_SIZE = 1024 * 1024  # 1 MB high-throughput streaming frames
SOCKET_BUF_SIZE = 4 * 1024 * 1024  # 4 MB TCP send/receive window


def tune_socket_for_speed(sock: socket.socket) -> None:
    """Enable TCP_NODELAY and enlarge kernel send/receive buffers for LAN saturation."""
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except OSError:
        pass
    for opt in (socket.SO_SNDBUF, socket.SO_RCVBUF):
        try:
            sock.setsockopt(socket.SOL_SOCKET, opt, SOCKET_BUF_SIZE)
        except OSError:
            pass


def compute_pin_digest(pin: str, salt: str = "leha-airlink-auth-v1") -> str:
    """Derive a constant-time comparable HMAC-SHA256 digest for pairing PIN checks."""
    if not pin:
        return ""
    return hmac.new(salt.encode("utf-8"), pin.encode("utf-8"), hashlib.sha256).hexdigest()


def verify_pin_digest(local_pin: str, remote_digest: str) -> bool:
    """Verify remote pairing digest against local PIN."""
    if not local_pin:
        return True
    expected = compute_pin_digest(local_pin)
    return hmac.compare_digest(expected, remote_digest or "")


def send_json_frame(sock: socket.socket, payload: Dict[str, Any]) -> None:
    """Transmit a length-prefixed UTF-8 JSON control frame."""
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    sock.sendall(struct.pack("!I", len(raw)) + raw)


def recv_exact(sock: socket.socket, num_bytes: int) -> Optional[bytes]:
    """Read an exact byte count from a TCP socket."""
    buf = bytearray()
    while len(buf) < num_bytes:
        chunk = sock.recv(num_bytes - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def recv_json_frame(sock: socket.socket, max_size: int = 2 * 1024 * 1024) -> Optional[Dict[str, Any]]:
    """Receive and parse a length-prefixed JSON control frame."""
    raw_len = recv_exact(sock, 4)
    if not raw_len:
        return None
    (length,) = struct.unpack("!I", raw_len)
    if length <= 0 or length > max_size:
        raise ValueError(f"Frame length out of bounds: {length}")
    body = recv_exact(sock, length)
    if not body:
        return None
    return json.loads(body.decode("utf-8"))
