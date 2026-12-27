"""Two-way instant browser sharing: Direct Send Links (/s/<slug>) and High-Speed Receive Dropzones (/r/<slug>).

Copyright © 2026 Le Ha. Licensed under the Apache License, Version 2.0.
"""

import html
import io
import json
import mimetypes
import os
import re
import secrets
import shutil
import tempfile
import threading
import time
import urllib.parse
import zipfile
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

from . import __version__
from .qrcode_svg import generate_qr_svg
from .utils import resolve_destination_path, sanitize_filename

RELEASE_URL = "https://github.com/leha-os/LEHA-AirLink/releases/latest"
SLUG_RE = re.compile(r"[^a-zA-Z0-9_-]+")
STREAM_CHUNK = 1024 * 1024  # 1 MB high-throughput streaming window


def _format_bytes(num: int) -> str:
    val = float(max(0, num))
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if val < 1024.0 or unit == "TB":
            return f"{val:.1f} {unit}" if unit != "B" else f"{int(val)} B"
        val /= 1024.0
    return f"{num} B"


def _format_expiry(expires_at: Optional[float]) -> str:
    if not expires_at:
        return "No expiration"
    rem = int(expires_at - time.time())
    if rem <= 0:
        return "Expired"
    if rem < 3600:
        return f"{max(1, rem // 60)}m remaining"
    if rem < 86400:
        return f"{rem // 3600}h {(rem % 3600) // 60}m remaining"
    return f"{rem // 86400}d {(rem % 86400) // 3600}h remaining"


def _collect_paths_stats(paths: List[str]) -> Tuple[List[str], int, int, str]:
    valid: List[str] = []
    total_size = 0
    file_count = 0
    for raw in paths:
        if not raw:
            continue
        p = Path(raw)
        if not p.exists():
            continue
        resolved = str(p.resolve())
        valid.append(resolved)
        if p.is_file():
            total_size += p.stat().st_size
            file_count += 1
        elif p.is_dir():
            for dp, _, fns in os.walk(p):
                for fn in fns:
                    try:
                        total_size += (Path(dp) / fn).stat().st_size
                        file_count += 1
                    except OSError:
                        pass
    if not valid:
        raise FileNotFoundError("No valid files or folders found.")
    if len(valid) == 1 and Path(valid[0]).is_file():
        label = Path(valid[0]).name
    elif len(valid) == 1 and Path(valid[0]).is_dir():
        label = f"{Path(valid[0]).name}.zip"
    else:
        label = f"LEHA_AirLink_Bundle_{file_count}_files.zip"
    return valid, total_size, file_count, label


class QuickShareManager:
    """Manages instant browser Send Links (/s/<slug>) and Receive Dropzones (/r/<slug>)."""

    def __init__(
        self,
        receive_dir_provider: Optional[Callable[[], Path]] = None,
        on_dropzone_received: Optional[Callable[[Dict, Dict], None]] = None,
        store_base: Optional[Path] = None,
    ) -> None:
        self._lock = threading.RLock()
        if store_base is not None:
            base = Path(store_base)
        elif os.name == "nt":
            base = Path(os.environ.get("APPDATA") or str(Path.home())) / "LEHA_AirLink"
        else:
            base = Path.home() / ".config" / "leha_airlink"
        self._base = base
        self._store_dir = base / "quick_shares"
        self._store_dir.mkdir(parents=True, exist_ok=True)
        self._meta_file = base / "quick_shares.json"
        self._dropzone_file = base / "dropzones.json"
        self._receive_dir_provider = receive_dir_provider or (lambda: Path.home() / "Downloads" / "LEHA_AirLink")
        self._on_dropzone_received = on_dropzone_received
        self._items: Dict[str, Dict] = {}
        self._dropzones: Dict[str, Dict] = {}
        self._load()

    def _load(self) -> None:
        if self._meta_file.is_file():
            try:
                raw = json.loads(self._meta_file.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    self._items = raw
            except Exception:
                self._items = {}
        if self._dropzone_file.is_file():
            try:
                raw = json.loads(self._dropzone_file.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    self._dropzones = raw
            except Exception:
                self._dropzones = {}

    def _save_shares(self) -> None:
        try:
            tmp = self._meta_file.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._items, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(tmp, self._meta_file)
        except Exception:
            pass

    def _save_dropzones(self) -> None:
        try:
            tmp = self._dropzone_file.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._dropzones, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(tmp, self._dropzone_file)
        except Exception:
            pass

    def _make_slug(self, existing: Dict[str, Dict], custom_slug: str = "") -> str:
        cleaned = SLUG_RE.sub("-", (custom_slug or "").strip()).strip("-")[:40]
        if cleaned and cleaned not in existing:
            return cleaned
        for _ in range(12):
            token = secrets.token_urlsafe(5).replace("_", "-")
            cand = f"{cleaned}-{token[:4]}" if cleaned else token
            if cand not in existing:
                return cand
        return secrets.token_hex(6)

    # ==================== SEND LINKS (/s/<slug>) ====================

    def create_from_path(
        self,
        file_path: str,
        ttl_seconds: int = 0,
        custom_slug: str = "",
        pin: str = "",
        private: bool = False,
        max_downloads: int = 0,
    ) -> Dict:
        return self.create_from_paths(
            [file_path],
            ttl_seconds=ttl_seconds,
            custom_slug=custom_slug,
            pin=pin,
            private=private,
            max_downloads=max_downloads,
        )

    def create_from_paths(
        self,
        paths: List[str],
        ttl_seconds: int = 0,
        custom_slug: str = "",
        pin: str = "",
        private: bool = False,
        max_downloads: int = 0,
    ) -> Dict:
        """Create a zero-copy instant Send Link (public or private PIN-locked, timed, optional burn-after-read)."""
        valid, total_size, file_count, label = _collect_paths_stats(paths)
        is_bundle = len(valid) > 1 or Path(valid[0]).is_dir()
        clean_pin = (pin or "").strip()[:24]
        if private and not clean_pin:
            clean_pin = f"{secrets.randbelow(900000) + 100000}"
        is_private = bool(private or clean_pin)
        with self._lock:
            slug = self._make_slug(self._items, custom_slug)
            now = time.time()
            expires_at = (now + int(ttl_seconds)) if int(ttl_seconds or 0) > 0 else None
            rec = {
                "id": slug,
                "path": valid[0],
                "paths": valid,
                "is_bundle": is_bundle,
                "file_count": file_count,
                "filename": label,
                "size": total_size,
                "pin": clean_pin,
                "private": is_private,
                "max_downloads": max(0, int(max_downloads or 0)),
                "created_at": now,
                "expires_at": expires_at,
                "downloads": 0,
                "managed_copy": False,
            }
            self._items[slug] = rec
            self._save_shares()
            return self._public_record(rec)

    def create_from_stream(
        self,
        filename: str,
        stream,
        content_length: int,
        ttl_seconds: int = 0,
        custom_slug: str = "",
        pin: str = "",
        private: bool = False,
        max_downloads: int = 0,
    ) -> Dict:
        safe_name = sanitize_filename(filename or "shared-file.bin")
        clean_pin = (pin or "").strip()[:24]
        if private and not clean_pin:
            clean_pin = f"{secrets.randbelow(900000) + 100000}"
        is_private = bool(private or clean_pin)
        with self._lock:
            slug = self._make_slug(self._items, custom_slug)
            dest = self._store_dir / f"{slug}_{safe_name}"
        written = 0
        remaining = max(0, int(content_length or 0))
        with dest.open("wb") as fh:
            while remaining > 0:
                chunk = stream.read(min(STREAM_CHUNK, remaining))
                if not chunk:
                    break
                fh.write(chunk)
                written += len(chunk)
                remaining -= len(chunk)
        with self._lock:
            now = time.time()
            expires_at = (now + int(ttl_seconds)) if int(ttl_seconds or 0) > 0 else None
            rec = {
                "id": slug,
                "path": str(dest.resolve()),
                "paths": [str(dest.resolve())],
                "is_bundle": False,
                "file_count": 1,
                "filename": safe_name,
                "size": written,
                "pin": clean_pin,
                "private": is_private,
                "max_downloads": max(0, int(max_downloads or 0)),
                "created_at": now,
                "expires_at": expires_at,
                "downloads": 0,
                "managed_copy": True,
            }
            self._items[slug] = rec
            self._save_shares()
            return self._public_record(rec)

    def extend_share(self, share_id: str, extra_seconds: int = 86400) -> Optional[Dict]:
        with self._lock:
            rec = self._items.get(share_id)
            if not rec:
                return None
            base = max(time.time(), float(rec.get("expires_at") or time.time()))
            rec["expires_at"] = base + max(60, int(extra_seconds))
            self._save_shares()
            return self._public_record(rec)

    def delete(self, share_id: str) -> bool:
        with self._lock:
            rec = self._items.pop(share_id, None)
            self._save_shares()
        if rec and rec.get("managed_copy"):
            try:
                Path(rec["path"]).unlink(missing_ok=True)
            except Exception:
                pass
        return rec is not None

    def _public_record(self, rec: Dict) -> Dict:
        now = time.time()
        exp = rec.get("expires_at")
        max_dl = int(rec.get("max_downloads", 0) or 0)
        dls = int(rec.get("downloads", 0) or 0)
        burned = bool(max_dl > 0 and dls >= max_dl)
        expired = bool((exp and now > float(exp)) or burned)
        return {
            "id": rec["id"],
            "filename": rec["filename"],
            "is_bundle": bool(rec.get("is_bundle", False)),
            "file_count": int(rec.get("file_count", 1)),
            "size": int(rec.get("size", 0)),
            "size_text": _format_bytes(int(rec.get("size", 0))),
            "private": bool(rec.get("private") or rec.get("pin")),
            "pin_protected": bool(rec.get("pin")),
            "pin_code": rec.get("pin", ""),
            "max_downloads": max_dl,
            "burned": burned,
            "created_at": rec.get("created_at"),
            "expires_at": exp,
            "expiry_text": "Download limit reached" if burned else _format_expiry(exp),
            "expired": expired,
            "downloads": dls,
        }

    def list_shares(self) -> List[Dict]:
        with self._lock:
            items = [self._public_record(r) for r in self._items.values()]
        items.sort(key=lambda x: x.get("created_at") or 0, reverse=True)
        return items

    def resolve(self, share_id: str) -> Tuple[int, Optional[Dict]]:
        with self._lock:
            rec = self._items.get(share_id)
            if not rec:
                return 404, None
            exp = rec.get("expires_at")
            if exp and time.time() > float(exp):
                return 410, dict(rec)
            max_dl = int(rec.get("max_downloads", 0) or 0)
            if max_dl > 0 and int(rec.get("downloads", 0)) >= max_dl:
                return 410, dict(rec)
            paths = rec.get("paths") or ([rec["path"]] if rec.get("path") else [])
            if not any(Path(p).exists() for p in paths):
                return 404, None
            return 200, dict(rec)

    def mark_downloaded(self, share_id: str) -> None:
        with self._lock:
            if share_id in self._items:
                self._items[share_id]["downloads"] = int(self._items[share_id].get("downloads", 0)) + 1
                self._save_shares()

    def render_page(self, share_id: str, base_url: str, supplied_pin: str = "") -> Tuple[int, bytes]:
        status, rec = self.resolve(share_id)
        safe_base = (base_url or "").rstrip("/")
        og_img = f"{safe_base}/logo.png" if safe_base else "/logo.png"
        if status != 200 or not rec:
            is_exp = status == 410
            max_dl = int((rec or {}).get("max_downloads", 0) or 0)
            burned = bool(rec and max_dl > 0 and int(rec.get("downloads", 0)) >= max_dl)
            title = "Link Expired — LEHA AirLink" if is_exp else "File Unavailable — LEHA AirLink"
            head = "Download Limit Reached" if burned else ("Link Expired" if is_exp else "File Unavailable")
            msg = (
                "This one-time / limited-download link has reached its quota and is now closed."
                if burned
                else ("This shared link has expired." if is_exp else "This file no longer exists or has been revoked.")
            )
            og_desc = msg
            box = f"""<section class="file-box">
      <div class="file-meta">
        <div class="file-name">{html.escape(head)}</div>
        <div class="file-info">{html.escape(msg)}</div>
      </div>
    </section>"""
            subtitle = "Direct High-Speed File Transfer"
        else:
            expected_pin = (rec.get("pin") or "").strip()
            is_private = bool(rec.get("private") or expected_pin)
            pin_ok = (not expected_pin) or ((supplied_pin or "").strip() == expected_pin)
            exp_txt = html.escape(_format_expiry(rec.get("expires_at")))
            max_dl = int(rec.get("max_downloads", 0) or 0)
            dls = int(rec.get("downloads", 0) or 0)
            quota_note = f" · {max(0, max_dl - dls)}/{max_dl} downloads left" if max_dl > 0 else ""

            if is_private and not pin_ok:
                # PRIVATE VAULT LOCK SCREEN: Do NOT leak filename or file size until valid passcode is entered!
                title = "Private Share — LEHA AirLink"
                og_desc = "Protected private transfer powered by LEHA AirLink · Enter passcode to unlock."
                subtitle = "Private Passcode-Protected Share"
                bad_pin_msg = (
                    '<div style="color:#fda4af;font-size:12.5px;margin-top:8px;font-weight:600">Incorrect passcode. Please try again.</div>'
                    if supplied_pin
                    else ""
                )
                unlock_action = f"/s/{urllib.parse.quote(share_id)}"
                box = f"""<section class="file-box" style="flex-direction:column;align-items:stretch">
      <div class="file-meta">
        <div class="file-name">🔒 Private File Protected</div>
        <div class="file-info">Filename and content are hidden · {exp_txt}{quota_note}</div>
      </div>
      <form class="pin-row" method="GET" action="{unlock_action}" style="width:100%">
        <input class="pin-input" type="password" name="pin" placeholder="Enter private passcode / PIN" required style="flex:1;min-width:180px" />
        <button class="download-btn" type="submit">Unlock</button>
      </form>
      {bad_pin_msg}
    </section>"""
            else:
                fname = html.escape(rec["filename"])
                fsize = html.escape(_format_bytes(int(rec.get("size", 0))))
                fcount = int(rec.get("file_count", 1))
                count_note = f"{fcount} files · " if fcount > 1 else ""
                pin_qs = f"?pin={urllib.parse.quote(expected_pin)}" if expected_pin else ""
                dl_href = f"/s/{urllib.parse.quote(share_id)}/download{pin_qs}"
                title = f"{rec['filename']} — LEHA AirLink"
                og_desc = f"Direct download via LEHA AirLink ({fsize}) · by LEHA"
                subtitle = "Private Transfer Unlocked" if is_private else "Direct High-Speed File Transfer"
                box = f"""<section class="file-box">
      <div class="file-meta">
        <div class="file-name">{'🔓 ' if is_private else ''}{fname}</div>
        <div class="file-info">{count_note}{fsize} · {exp_txt}{quota_note}</div>
      </div>
      <a class="download-btn" href="{dl_href}">Download Now</a>
    </section>"""

        page = self._wrap_portal_html(
            title=title,
            og_desc=og_desc,
            og_img=og_img,
            subtitle=subtitle,
            desc="Download directly in your browser on Windows, macOS, Android, or iOS — no app required.",
            body_html=box,
        )
        return status, page.encode("utf-8")

    def stream_download(self, handler, share_id: str, supplied_pin: str = "") -> None:
        status, rec = self.resolve(share_id)
        if status != 200 or not rec:
            code, body = self.render_page(share_id, "")
            handler.send_response(code)
            handler.send_header("Content-Type", "text/html; charset=utf-8")
            handler.send_header("Content-Length", str(len(body)))
            handler.end_headers()
            handler.wfile.write(body)
            return

        expected_pin = rec.get("pin") or ""
        if expected_pin and (supplied_pin or "").strip() != expected_pin:
            msg = b"Invalid or missing PIN."
            handler.send_response(403)
            handler.send_header("Content-Type", "text/plain; charset=utf-8")
            handler.send_header("Content-Length", str(len(msg)))
            handler.end_headers()
            handler.wfile.write(msg)
            return

        if rec.get("is_bundle"):
            self._stream_zip_bundle(handler, share_id, rec)
            return

        fpath = Path(rec["path"])
        fsize = fpath.stat().st_size
        mime, _ = mimetypes.guess_type(rec["filename"])
        ctype = mime or "application/octet-stream"
        ascii_name = re.sub(r"[^a-zA-Z0-9._-]", "_", rec["filename"])
        utf8_name = urllib.parse.quote(rec["filename"])

        start, end = 0, max(0, fsize - 1)
        range_hdr = handler.headers.get("Range")
        if fsize > 0 and range_hdr and range_hdr.startswith("bytes="):
            parts = range_hdr.replace("bytes=", "").split("-", 1)
            try:
                start = int(parts[0]) if parts[0] else 0
                end = int(parts[1]) if len(parts) > 1 and parts[1] else fsize - 1
                start = max(0, min(start, fsize - 1))
                end = max(start, min(end, fsize - 1))
                handler.send_response(206)
                handler.send_header("Content-Range", f"bytes {start}-{end}/{fsize}")
            except Exception:
                start, end = 0, fsize - 1
                handler.send_response(200)
        else:
            handler.send_response(200)

        length = 0 if fsize == 0 else (end - start + 1)
        handler.send_header("Content-Type", ctype)
        handler.send_header("Accept-Ranges", "bytes")
        handler.send_header("Content-Length", str(length))
        handler.send_header("Content-Disposition", f'attachment; filename="{ascii_name}"; filename*=UTF-8' + "''" + utf8_name)
        handler.end_headers()

        self.mark_downloaded(share_id)
        if length == 0:
            return
        with fpath.open("rb") as fh:
            fh.seek(start)
            left = length
            while left > 0:
                chunk = fh.read(min(STREAM_CHUNK, left))
                if not chunk:
                    break
                try:
                    handler.wfile.write(chunk)
                except OSError:
                    break
                left -= len(chunk)

    def _stream_zip_bundle(self, handler, share_id: str, rec: Dict) -> None:
        """Build an uncompressed (ZIP_STORED) archive for zero-CPU-overhead multi-file/folder delivery."""
        paths = rec.get("paths") or [rec["path"]]
        tmp_fd, tmp_name = tempfile.mkstemp(prefix="leha_bundle_", suffix=".zip")
        os.close(tmp_fd)
        tmp_path = Path(tmp_name)
        try:
            with zipfile.ZipFile(tmp_path, "w", compression=zipfile.ZIP_STORED, allowZip64=True) as zf:
                for raw in paths:
                    p = Path(raw)
                    if p.is_file():
                        zf.write(p, arcname=p.name)
                    elif p.is_dir():
                        base_parent = p.parent
                        for dp, _, fns in os.walk(p):
                            for fn in fns:
                                fp = Path(dp) / fn
                                try:
                                    zf.write(fp, arcname=str(fp.relative_to(base_parent)))
                                except OSError:
                                    pass

            fsize = tmp_path.stat().st_size
            ascii_name = re.sub(r"[^a-zA-Z0-9._-]", "_", rec["filename"])
            utf8_name = urllib.parse.quote(rec["filename"])
            handler.send_response(200)
            handler.send_header("Content-Type", "application/zip")
            handler.send_header("Content-Length", str(fsize))
            handler.send_header("Content-Disposition", f'attachment; filename="{ascii_name}"; filename*=UTF-8' + "''" + utf8_name)
            handler.end_headers()
            self.mark_downloaded(share_id)
            with tmp_path.open("rb") as fh:
                while True:
                    chunk = fh.read(STREAM_CHUNK)
                    if not chunk:
                        break
                    try:
                        handler.wfile.write(chunk)
                    except OSError:
                        break
        finally:
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass

    # ==================== RECEIVE DROPZONES (/r/<slug>) ====================

    def create_dropzone(
        self,
        title: str = "Instant Dropzone",
        ttl_seconds: int = 3600,
        custom_slug: str = "",
        pin: str = "",
        private: bool = False,
        max_files: int = 200,
    ) -> Dict:
        """Create an instant browser upload dropzone (public or private PIN-protected, timed by minutes/hours/days)."""
        clean_pin = (pin or "").strip()[:24]
        if private and not clean_pin:
            clean_pin = f"{secrets.randbelow(900000) + 100000}"
        with self._lock:
            slug = self._make_slug(self._dropzones, custom_slug)
            now = time.time()
            expires_at = (now + int(ttl_seconds)) if int(ttl_seconds or 0) > 0 else None
            base_recv = Path(self._receive_dir_provider())
            target_dir = base_recv / f"Dropzone_{slug}"
            target_dir.mkdir(parents=True, exist_ok=True)
            rec = {
                "id": slug,
                "title": (title or "Instant Dropzone").strip()[:80],
                "dest_dir": str(target_dir.resolve()),
                "pin": clean_pin,
                "private": bool(private or clean_pin),
                "max_files": max(1, min(2000, int(max_files or 200))),
                "created_at": now,
                "expires_at": expires_at,
                "received_count": 0,
                "received_bytes": 0,
                "received_files": [],
            }
            self._dropzones[slug] = rec
            self._save_dropzones()
            return self._public_dropzone(rec)

    def extend_dropzone(self, slug: str, extra_seconds: int = 86400) -> Optional[Dict]:
        with self._lock:
            rec = self._dropzones.get(slug)
            if not rec:
                return None
            base = max(time.time(), float(rec.get("expires_at") or time.time()))
            rec["expires_at"] = base + max(60, int(extra_seconds))
            self._save_dropzones()
            return self._public_dropzone(rec)

    def delete_dropzone(self, slug: str) -> bool:
        with self._lock:
            removed = self._dropzones.pop(slug, None)
            self._save_dropzones()
            return removed is not None

    def _public_dropzone(self, rec: Dict) -> Dict:
        now = time.time()
        exp = rec.get("expires_at")
        expired = bool(exp and now > float(exp))
        return {
            "id": rec["id"],
            "title": rec.get("title", "Instant Dropzone"),
            "dest_dir": rec.get("dest_dir", ""),
            "private": bool(rec.get("private") or rec.get("pin")),
            "pin_protected": bool(rec.get("pin")),
            "pin_code": rec.get("pin", ""),
            "max_files": int(rec.get("max_files", 50)),
            "received_count": int(rec.get("received_count", 0)),
            "received_bytes": int(rec.get("received_bytes", 0)),
            "received_size_text": _format_bytes(int(rec.get("received_bytes", 0))),
            "received_files": list(rec.get("received_files", []))[:20],
            "created_at": rec.get("created_at"),
            "expires_at": exp,
            "expiry_text": _format_expiry(exp),
            "expired": expired,
        }

    def list_dropzones(self) -> List[Dict]:
        with self._lock:
            items = [self._public_dropzone(r) for r in self._dropzones.values()]
        items.sort(key=lambda x: x.get("created_at") or 0, reverse=True)
        return items

    def resolve_dropzone(self, slug: str) -> Tuple[int, Optional[Dict]]:
        with self._lock:
            rec = self._dropzones.get(slug)
            if not rec:
                return 404, None
            exp = rec.get("expires_at")
            if exp and time.time() > float(exp):
                return 410, dict(rec)
            return 200, dict(rec)

    def render_dropzone_page(self, slug: str, base_url: str) -> Tuple[int, bytes]:
        status, rec = self.resolve_dropzone(slug)
        safe_base = (base_url or "").rstrip("/")
        og_img = f"{safe_base}/logo.png" if safe_base else "/logo.png"
        if status != 200 or not rec:
            is_exp = status == 410
            title = "Dropzone Expired — LEHA AirLink" if is_exp else "Dropzone Unavailable — LEHA AirLink"
            msg = "This upload link has expired." if is_exp else "This upload dropzone was closed or does not exist."
            box = f"""<section class="file-box">
      <div class="file-meta">
        <div class="file-name">{html.escape(title)}</div>
        <div class="file-info">{html.escape(msg)}</div>
      </div>
    </section>"""
            page = self._wrap_portal_html(
                title=title,
                og_desc=msg,
                og_img=og_img,
                subtitle="Instant Receive Dropzone",
                desc="Direct high-speed upload portal powered by LEHA AirLink.",
                body_html=box,
            )
            return status, page.encode("utf-8")

        dz_title = html.escape(rec["title"])
        exp_txt = html.escape(_format_expiry(rec.get("expires_at")))
        max_f = int(rec.get("max_files", 200))
        recv_c = int(rec.get("received_count", 0))
        pin_field = (
            '<input id="dzPin" class="pin-input" type="password" placeholder="Enter PIN required by recipient" style="width:100%;margin-bottom:12px" />'
            if rec.get("pin")
            else ""
        )
        upload_url = f"/r/{urllib.parse.quote(slug)}/upload"
        body_html = f"""<section class="dz-wrap" id="dropArea">
      <div class="dz-meta">
        <span class="dz-title">{dz_title}</span>
        <span class="dz-badge">{exp_txt} · {recv_c}/{max_f} files</span>
      </div>
      {pin_field}
      <div class="picker-grid">
        <label class="pick-tile" id="tileMedia">
          <input type="file" id="dzMedia" accept="image/*,video/*" multiple style="display:none" />
          <div class="pick-ico">🖼</div>
          <div class="pick-t">Photos &amp; Videos</div>
          <div class="pick-s">Original quality · Multi-select</div>
        </label>
        <label class="pick-tile" id="tileAny">
          <input type="file" id="dzFiles" multiple style="display:none" />
          <div class="pick-ico">📁</div>
          <div class="pick-t">All Files &amp; Docs</div>
          <div class="pick-s">PDF, ZIP, APK, Audio, Any type</div>
        </label>
      </div>
      <label class="folder-btn" id="dzFolderLbl">
        <input type="file" id="dzFolder" webkitdirectory directory multiple style="display:none" />
        + Upload Entire Folder
      </label>
      <div class="summary-bar" id="dzSummary">
        <span id="dzSumTxt">Ready</span>
        <span id="dzSumSpd"></span>
      </div>
      <div class="dz-queue" id="dzQueue"></div>
    </section>
    <script>
      (function () {{
        const area = document.getElementById("dropArea");
        const queue = document.getElementById("dzQueue");
        const sumBar = document.getElementById("dzSummary");
        const sumTxt = document.getElementById("dzSumTxt");
        const sumSpd = document.getElementById("dzSumSpd");
        const folderLbl = document.getElementById("dzFolderLbl");
        const inpFolder = document.getElementById("dzFolder");
        if ("webkitdirectory" in inpFolder && !/Android|iPhone|iPad/i.test(navigator.userAgent)) {{
          folderLbl.style.display = "block";
        }}

        const uploadEndpoint = "{upload_url}";
        const pending = [];
        const MAX_PARALLEL = 3;
        let totalQueued = 0, totalDone = 0, totalFailed = 0, activeCount = 0;

        function fmtBytes(n) {{
          const u = ["B", "KB", "MB", "GB"];
          let v = n, i = 0;
          while (v >= 1024 && i < u.length - 1) {{ v /= 1024; i++; }}
          return (i ? v.toFixed(1) : v) + " " + u[i];
        }}

        function updateSummary(lastMb) {{
          sumBar.style.display = "flex";
          sumTxt.textContent = "Sent " + totalDone + " / " + totalQueued + " file(s)" + (totalFailed ? " · " + totalFailed + " failed" : "");
          if (lastMb) sumSpd.textContent = lastMb + " MB/s";
        }}

        function enqueue(fileList) {{
          const arr = Array.from(fileList || []);
          if (!arr.length) return;
          for (const file of arr) {{
            totalQueued++;
            const row = document.createElement("div");
            row.className = "dz-row";
            row.innerHTML = `<div class="dz-row-top"><span class="dz-fname"></span><span class="dz-stat">Queued</span></div>
              <div class="dz-bar"><div class="dz-fill"></div></div>`;
            row.querySelector(".dz-fname").textContent = file.name + " (" + fmtBytes(file.size) + ")";
            queue.prepend(row);
            pending.push({{ file, row }});
          }}
          updateSummary("");
          pump();
        }}

        function pump() {{
          while (activeCount < MAX_PARALLEL && pending.length > 0) {{
            const job = pending.shift();
            activeCount++;
            uploadFile(job).finally(() => {{ activeCount--; pump(); }});
          }}
        }}

        function uploadFile(job) {{
          return new Promise((resolve) => {{
            const {{ file, row }} = job;
            const stat = row.querySelector(".dz-stat");
            const fill = row.querySelector(".dz-fill");
            const oldRetry = row.querySelector(".retry-btn");
            if (oldRetry) oldRetry.remove();

            const pinEl = document.getElementById("dzPin");
            const pinVal = pinEl ? pinEl.value.trim() : "";
            const url = uploadEndpoint + "?name=" + encodeURIComponent(file.name) + (pinVal ? "&pin=" + encodeURIComponent(pinVal) : "");
            const xhr = new XMLHttpRequest();
            const started = performance.now();
            xhr.open("POST", url, true);
            xhr.setRequestHeader("Content-Type", "application/octet-stream");
            xhr.setRequestHeader("X-File-Name", encodeURIComponent(file.name));
            if (pinVal) xhr.setRequestHeader("X-Dropzone-Pin", pinVal);

            xhr.upload.onprogress = function (e) {{
              if (!e.lengthComputable) return;
              const pct = Math.min(100, Math.round((e.loaded / e.total) * 100));
              const sec = Math.max(0.05, (performance.now() - started) / 1000);
              const mbps = ((e.loaded / (1024 * 1024)) / sec).toFixed(1);
              fill.style.width = pct + "%";
              stat.textContent = pct + "% · " + mbps + " MB/s";
              updateSummary(mbps);
            }};
            const onFail = function (msg) {{
              totalFailed++;
              fill.style.background = "#fb7185";
              stat.style.color = "#fda4af";
              stat.textContent = msg;
              const rb = document.createElement("button");
              rb.className = "retry-btn";
              rb.textContent = "Retry";
              rb.onclick = function () {{
                totalFailed = Math.max(0, totalFailed - 1);
                fill.style.width = "0%";
                fill.style.background = "";
                stat.style.color = "";
                pending.push(job);
                pump();
              }};
              row.appendChild(rb);
              updateSummary("");
              resolve();
            }};
            xhr.onload = function () {{
              if (xhr.status >= 200 && xhr.status < 300) {{
                totalDone++;
                fill.style.width = "100%";
                fill.style.background = "#10b981";
                stat.style.color = "#6ee7b7";
                stat.textContent = "Sent ✓";
                updateSummary("");
                resolve();
              }} else {{
                let msg = "Failed (" + xhr.status + ")";
                try {{ msg = JSON.parse(xhr.responseText).error || msg; }} catch (_) {{}}
                onFail(msg);
              }}
            }};
            xhr.onerror = function () {{ onFail("Network error"); }};
            xhr.send(file);
          }});
        }}

        ["dzMedia", "dzFiles", "dzFolder"].forEach((id) => {{
          const el = document.getElementById(id);
          if (el) el.addEventListener("change", () => {{ enqueue(el.files); el.value = ""; }});
        }});
        ["dragenter", "dragover"].forEach((ev) => area.addEventListener(ev, (e) => {{ e.preventDefault(); document.getElementById("tileAny").classList.add("over"); }}));
        ["dragleave", "drop"].forEach((ev) => area.addEventListener(ev, (e) => {{ e.preventDefault(); document.getElementById("tileAny").classList.remove("over"); }}));
        area.addEventListener("drop", (e) => {{ enqueue(e.dataTransfer.files); }});
      }})();
    </script>"""
        page = self._wrap_portal_html(
            title=f"Send Files to {rec['title']} — LEHA AirLink",
            og_desc=f"Upload files directly at full speed to {rec['title']} via LEHA AirLink.",
            og_img=og_img,
            subtitle="Instant High-Speed Receive Dropzone",
            desc="Upload unlimited photos, videos, PDFs, ZIPs, or any files directly from any phone or PC browser without compression.",
            body_html=body_html,
        )
        return 200, page.encode("utf-8")

    def handle_dropzone_upload(self, handler, slug: str) -> Tuple[int, Dict]:
        """Stream an incoming file upload directly to the dropzone folder with 1 MB chunks."""
        status, rec = self.resolve_dropzone(slug)
        if status != 200 or not rec:
            return status, {"ok": False, "error": "Dropzone expired or unavailable."}

        parsed_req = urllib.parse.urlparse(getattr(handler, "path", "") or "")
        q_params = urllib.parse.parse_qs(parsed_req.query)
        expected_pin = rec.get("pin") or ""
        supplied_pin = (handler.headers.get("X-Dropzone-Pin") or (q_params.get("pin") or [""])[0] or "").strip()
        if expected_pin and supplied_pin != expected_pin:
            return 403, {"ok": False, "error": "Invalid PIN."}

        if int(rec.get("received_count", 0)) >= int(rec.get("max_files", 200)):
            return 429, {"ok": False, "error": "Dropzone file limit reached."}

        raw_name_hdr = handler.headers.get("X-File-Name") or (q_params.get("name") or ["upload.bin"])[0]
        raw_name = urllib.parse.unquote(raw_name_hdr)
        safe_name = sanitize_filename(raw_name)
        clen = int(handler.headers.get("Content-Length", "0") or "0")
        if clen < 0:
            return 400, {"ok": False, "error": "Invalid Content-Length."}

        dest_dir = Path(rec["dest_dir"])
        dest_dir.mkdir(parents=True, exist_ok=True)
        dest_path, _ = resolve_destination_path(dest_dir, safe_name, policy="rename")
        if not dest_path:
            return 500, {"ok": False, "error": "Failed to resolve destination path."}

        tmp_path = dest_path.with_name(dest_path.name + ".airlink_part")
        written = 0
        started = time.monotonic()
        try:
            with tmp_path.open("wb") as fh:
                remaining = clen
                while remaining > 0:
                    chunk = handler.rfile.read(min(STREAM_CHUNK, remaining))
                    if not chunk:
                        break
                    fh.write(chunk)
                    written += len(chunk)
                    remaining -= len(chunk)
            os.replace(tmp_path, dest_path)
        except Exception as exc:
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass
            return 500, {"ok": False, "error": f"Upload interrupted: {exc}"}

        elapsed = max(0.05, time.monotonic() - started)
        file_rec = {
            "filename": dest_path.name,
            "path": str(dest_path),
            "size": written,
            "size_text": _format_bytes(written),
            "speed_mbps": round((written / (1024 * 1024)) / elapsed, 2),
            "sender_ip": handler.client_address[0] if getattr(handler, "client_address", None) else "",
            "received_at": time.time(),
        }

        with self._lock:
            live = self._dropzones.get(slug)
            if live is not None:
                live["received_count"] = int(live.get("received_count", 0)) + 1
                live["received_bytes"] = int(live.get("received_bytes", 0)) + written
                files = list(live.get("received_files", []))
                files.insert(0, file_rec)
                live["received_files"] = files[:30]
                self._save_dropzones()
                dz_public = self._public_dropzone(live)
            else:
                dz_public = self._public_dropzone(rec)

        if self._on_dropzone_received:
            try:
                self._on_dropzone_received(dz_public, file_rec)
            except Exception:
                pass

        return 200, {"ok": True, "file": file_rec, "dropzone": dz_public}

    def build_qr_svg(self, url: str) -> str:
        if not url:
            return ""
        return generate_qr_svg(url, fg="#0f172a", bg="#ffffff", border=2)

    @staticmethod
    def _wrap_portal_html(title: str, og_desc: str, og_img: str, subtitle: str, desc: str, body_html: str) -> str:
        ver_esc = html.escape(__version__)
        return f"""<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
  <title>{html.escape(title)}</title>
  <meta property="og:title" content="{html.escape(title)}" />
  <meta property="og:description" content="{html.escape(og_desc)}" />
  <meta property="og:image" content="{html.escape(og_img)}" />
  <meta property="og:type" content="website" />
  <link rel="icon" href="/logo.png" />
  <style>
    :root {{
      --bg: #060d18;
      --card: rgba(13, 24, 42, 0.88);
      --panel: rgba(7, 15, 29, 0.72);
      --text: #f8fafc;
      --muted: #94a3b8;
      --line: rgba(148, 163, 184, 0.16);
      --accent: #14b8a6;
      --accent-2: #0ea5e9;
    }}
    * {{ box-sizing: border-box; }}
    body {{
      margin: 0; min-height: 100vh; padding: max(22px, 5vh) 16px 36px;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;
      background:
        radial-gradient(900px 480px at 50% -10%, rgba(20,184,166,.26), transparent 60%),
        radial-gradient(700px 420px at 90% 10%, rgba(56,189,248,.18), transparent 55%),
        linear-gradient(180deg, #081526 0%, var(--bg) 100%);
      color: var(--text);
    }}
    .wrap {{ width: 100%; max-width: 660px; margin: 0 auto; }}
    .card {{
      width: 100%; background: var(--card); border: 1px solid var(--line);
      border-radius: 26px; padding: 26px 24px; backdrop-filter: blur(18px);
      box-shadow: 0 28px 70px rgba(0, 0, 0, 0.52), inset 0 1px 0 rgba(255,255,255,.06);
    }}
    .head {{ display: flex; align-items: center; gap: 15px; }}
    .logo {{
      width: 56px; height: 56px; border-radius: 16px; object-fit: contain;
      background: linear-gradient(145deg, rgba(20,184,166,.18), rgba(56,189,248,.1));
      padding: 6px; border: 1px solid var(--line);
    }}
    .meta-top {{
      display: inline-flex; align-items: center; gap: 6px; padding: 4px 10px; border-radius: 999px;
      background: rgba(20,184,166,.14); border: 1px solid rgba(45,212,191,.28);
      font-size: 11px; letter-spacing: .06em; color: #5eead4; font-weight: 700; text-transform: uppercase;
    }}
    h1 {{ margin: 6px 0 0; font-size: 27px; line-height: 1.15; letter-spacing: -.02em; }}
    .sub {{ margin: 16px 0 6px; font-size: 17px; font-weight: 700; }}
    .desc {{ margin: 0 0 18px; color: var(--muted); font-size: 13.5px; line-height: 1.5; }}
    .file-box {{
      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 14px;
      padding: 16px 18px; border-radius: 16px; background: var(--panel); border: 1px solid var(--line);
    }}
    .file-meta {{ min-width: 0; flex: 1 1 260px; }}
    .file-name {{ font-weight: 700; font-size: 15px; word-break: break-word; }}
    .file-info {{ color: var(--muted); font-size: 13px; margin-top: 4px; }}
    .download-btn {{
      display: inline-block; text-decoration: none; border: none; cursor: pointer;
      background: linear-gradient(135deg, var(--accent), var(--accent-2)); color: #041322;
      font-weight: 800; font-size: 14px; padding: 12px 22px; border-radius: 12px; white-space: nowrap;
      box-shadow: 0 10px 24px rgba(14,165,233,.28);
    }}
    .download-btn:hover {{ filter: brightness(1.08); }}
    .pin-row {{ display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }}
    .pin-input {{
      padding: 11px 14px; border-radius: 12px; border: 1px solid var(--line);
      background: var(--panel); color: var(--text); font-size: 14px;
    }}
    .dz-meta {{ display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-bottom: 12px; flex-wrap: wrap; }}
    .dz-title {{ font-weight: 700; font-size: 15.5px; }}
    .dz-badge {{ font-size: 12px; color: #5eead4; background: rgba(20,184,166,.14); border: 1px solid rgba(45,212,191,.28); padding: 4px 11px; border-radius: 999px; font-weight: 600; }}
    .picker-grid {{ display: grid; grid-template-columns: 1fr 1fr; gap: 10px; margin-bottom: 12px; }}
    .pick-tile {{
      display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center;
      padding: 22px 14px; border-radius: 18px; border: 1.5px dashed rgba(56,189,248,.42);
      background: linear-gradient(160deg, rgba(14,165,233,.11), rgba(20,184,166,.08));
      cursor: pointer; transition: all .16s ease;
    }}
    .pick-tile:hover, .pick-tile.over {{ border-color: #2dd4bf; background: rgba(20,184,166,.18); transform: translateY(-1px); }}
    .pick-ico {{
      width: 44px; height: 44px; border-radius: 14px; display: grid; place-items: center; margin-bottom: 9px;
      background: linear-gradient(135deg, #14b8a6, #0ea5e9); color: #041322; font-size: 19px; font-weight: 900;
    }}
    .pick-t {{ font-size: 14px; font-weight: 750; color: #f8fafc; }}
    .pick-s {{ font-size: 12px; color: var(--muted); margin-top: 3px; }}
    .folder-btn {{
      display: none; width: 100%; padding: 10px 14px; border-radius: 12px; margin-bottom: 12px;
      border: 1px solid var(--line); background: rgba(255,255,255,.04); color: #cbd5e1;
      font-size: 13px; font-weight: 650; cursor: pointer; text-align: center;
    }}
    .summary-bar {{
      display: none; align-items: center; justify-content: space-between; gap: 10px;
      padding: 10px 13px; border-radius: 12px; margin-bottom: 10px;
      background: rgba(16,185,129,.12); border: 1px solid rgba(16,185,129,.3); font-size: 12.5px; font-weight: 650; color: #a7f3d0;
    }}
    .dz-queue {{ display: grid; gap: 8px; }}
    .dz-row {{ background: var(--panel); border: 1px solid var(--line); border-radius: 14px; padding: 10px 12px; }}
    .dz-row-top {{ display: flex; justify-content: space-between; gap: 10px; font-size: 13px; margin-bottom: 6px; }}
    .dz-fname {{ word-break: break-word; font-weight: 600; }}
    .dz-stat {{ color: #38bdf8; white-space: nowrap; font-weight: 700; font-size: 12px; }}
    .dz-bar {{ height: 6px; border-radius: 999px; background: rgba(148,163,184,.18); overflow: hidden; }}
    .dz-fill {{ height: 100%; width: 0%; background: linear-gradient(90deg, #14b8a6, #38bdf8); transition: width .12s; }}
    .retry-btn {{
      margin-top: 6px; padding: 5px 10px; border-radius: 8px; border: 1px solid rgba(251,113,133,.4);
      background: rgba(251,113,133,.14); color: #fecdd3; font-size: 11.5px; font-weight: 700; cursor: pointer;
    }}
    .foot {{
      margin-top: 22px; padding-top: 14px; border-top: 1px solid var(--line);
      display: flex; flex-wrap: wrap; gap: 10px 20px; justify-content: space-between;
      font-size: 12.5px; color: #64748b;
    }}
    .foot a {{ color: #94a3b8; text-decoration: none; }}
    .foot a:hover {{ color: var(--text); text-decoration: underline; }}
  </style>
</head>
<body>
  <div class="wrap">
    <main class="card">
      <div class="head">
        <img class="logo" src="/logo.png" alt="LEHA AirLink" />
        <div>
          <div class="meta-top">by LEHA · Version {ver_esc}</div>
          <h1>LEHA AirLink</h1>
        </div>
      </div>
      <div class="sub">{html.escape(subtitle)}</div>
      <p class="desc">{html.escape(desc)}</p>
      {body_html}
      <footer class="foot">
        <span>Copyright © 2026 Le Ha</span>
        <span>Windows · Android · iOS</span>
        <a href="{RELEASE_URL}">Install LEHA AirLink</a>
      </footer>
    </main>
  </div>
</body>
</html>"""
