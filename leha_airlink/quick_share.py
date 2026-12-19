"""Quick public file share links with optional expiration and branded browser download page."""

import html
import json
import mimetypes
import os
import re
import secrets
import threading
import time
import urllib.parse
from pathlib import Path
from typing import Dict, List, Optional

from . import __version__

RELEASE_URL = "https://github.com/leha-os/LEHA-AirLink/releases/latest"
SLUG_RE = re.compile(r"[^a-zA-Z0-9_-]+")


def _format_bytes(num: int) -> str:
    val = float(max(0, num))
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if val < 1024.0 or unit == "TB":
            return f"{val:.1f} {unit}" if unit != "B" else f"{int(val)} B"
        val /= 1024.0
    return f"{num} B"


def _format_expiry(expires_at: Optional[float]) -> str:
    if not expires_at:
        return "Không giới hạn thời gian"
    rem = int(expires_at - time.time())
    if rem <= 0:
        return "Đã hết hạn"
    if rem < 3600:
        return f"Còn {max(1, rem // 60)} phút"
    if rem < 86400:
        h = rem // 3600
        m = (rem % 3600) // 60
        return f"Còn {h} giờ {m} phút"
    d = rem // 86400
    h = (rem % 86400) // 3600
    return f"Còn {d} ngày {h} giờ"


class QuickShareManager:
    """Manages time-limited or permanent direct-download links without requiring recipients to install an app."""

    def __init__(self) -> None:
        self._lock = threading.RLock()
        if os.name == "nt":
            base = Path(os.environ.get("APPDATA") or str(Path.home())) / "LEHA_AirLink"
        else:
            base = Path.home() / ".config" / "leha_airlink"
        self._store_dir = base / "quick_shares"
        self._store_dir.mkdir(parents=True, exist_ok=True)
        self._meta_file = base / "quick_shares.json"
        self._items: Dict[str, Dict] = {}
        self._load()

    def _load(self) -> None:
        if not self._meta_file.is_file():
            return
        try:
            raw = json.loads(self._meta_file.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                self._items = raw
        except Exception:
            self._items = {}

    def _save(self) -> None:
        try:
            tmp = self._meta_file.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._items, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(tmp, self._meta_file)
        except Exception:
            pass

    def _make_slug(self, custom_slug: str = "") -> str:
        cleaned = SLUG_RE.sub("-", (custom_slug or "").strip()).strip("-")[:40]
        if cleaned and cleaned not in self._items:
            return cleaned
        for _ in range(10):
            cand = f"{cleaned}-{secrets.token_urlsafe(3)}" if cleaned else secrets.token_urlsafe(5).replace("_", "-")
            if cand not in self._items:
                return cand
        return secrets.token_hex(6)

    def create_from_path(self, file_path: str, ttl_seconds: int = 0, custom_slug: str = "") -> Dict:
        p = Path(file_path)
        if not p.is_file():
            raise FileNotFoundError(f"File not found: {file_path}")
        with self._lock:
            slug = self._make_slug(custom_slug)
            now = time.time()
            expires_at = (now + int(ttl_seconds)) if int(ttl_seconds or 0) > 0 else None
            rec = {
                "id": slug,
                "path": str(p.resolve()),
                "filename": p.name,
                "size": p.stat().st_size,
                "created_at": now,
                "expires_at": expires_at,
                "downloads": 0,
                "managed_copy": False,
            }
            self._items[slug] = rec
            self._save()
            return self._public_record(rec)

    def create_from_stream(self, filename: str, stream, content_length: int, ttl_seconds: int = 0, custom_slug: str = "") -> Dict:
        safe_name = os.path.basename((filename or "shared-file.bin").strip()) or "shared-file.bin"
        with self._lock:
            slug = self._make_slug(custom_slug)
            dest = self._store_dir / f"{slug}_{safe_name}"
        written = 0
        remaining = max(0, int(content_length or 0))
        with dest.open("wb") as fh:
            while remaining > 0:
                chunk = stream.read(min(1024 * 1024, remaining))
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
                "filename": safe_name,
                "size": written,
                "created_at": now,
                "expires_at": expires_at,
                "downloads": 0,
                "managed_copy": True,
            }
            self._items[slug] = rec
            self._save()
            return self._public_record(rec)

    def delete(self, share_id: str) -> bool:
        with self._lock:
            rec = self._items.pop(share_id, None)
            self._save()
        if rec and rec.get("managed_copy"):
            try:
                Path(rec["path"]).unlink(missing_ok=True)
            except Exception:
                pass
        return rec is not None

    def _public_record(self, rec: Dict) -> Dict:
        now = time.time()
        exp = rec.get("expires_at")
        expired = bool(exp and now > float(exp))
        return {
            "id": rec["id"],
            "filename": rec["filename"],
            "size": rec["size"],
            "size_text": _format_bytes(int(rec.get("size", 0))),
            "created_at": rec.get("created_at"),
            "expires_at": exp,
            "expiry_text": _format_expiry(exp),
            "expired": expired,
            "downloads": rec.get("downloads", 0),
        }

    def list_shares(self) -> List[Dict]:
        with self._lock:
            items = [self._public_record(r) for r in self._items.values()]
        items.sort(key=lambda x: x.get("created_at") or 0, reverse=True)
        return items

    def resolve(self, share_id: str) -> tuple:
        """Returns (status_code, record_or_none)."""
        with self._lock:
            rec = self._items.get(share_id)
            if not rec:
                return 404, None
            exp = rec.get("expires_at")
            if exp and time.time() > float(exp):
                return 410, dict(rec)
            if not Path(rec["path"]).is_file():
                return 404, None
            return 200, dict(rec)

    def mark_downloaded(self, share_id: str) -> None:
        with self._lock:
            if share_id in self._items:
                self._items[share_id]["downloads"] = int(self._items[share_id].get("downloads", 0)) + 1
                self._save()

    def render_page(self, share_id: str, base_url: str) -> tuple:
        status, rec = self.resolve(share_id)
        safe_base = (base_url or "").rstrip("/")
        og_img = f"{safe_base}/logo.png" if safe_base else "/logo.png"
        if status != 200 or not rec:
            title = "Liên kết đã hết hạn — LEHA AirLink" if status == 410 else "Không tìm thấy tệp — LEHA AirLink"
            msg = "Liên kết chia sẻ này đã hết thời hạn tải xuống." if status == 410 else "Tệp không tồn tại hoặc đã được tác giả thu hồi."
            box = f"""<section class="file-box"><div><div class="file-name">{html.escape(title)}</div><div class="file-info">{html.escape(msg)}</div></div></section>"""
            og_desc = msg
        else:
            fname = html.escape(rec["filename"])
            fsize = html.escape(_format_bytes(int(rec.get("size", 0))))
            exp_txt = html.escape(_format_expiry(rec.get("expires_at")))
            dl_href = f"/s/{urllib.parse.quote(share_id)}/download"
            title = f"{rec['filename']} — LEHA AirLink"
            og_desc = f"Tải tệp {rec['filename']} ({fsize}) trực tiếp trên trình duyệt • Nhà phát triển: LEHA"
            box = f"""<section class="file-box">
      <div class="file-meta">
        <div class="file-name">{fname}</div>
        <div class="file-info">{fsize} • Hiệu lực: {exp_txt}</div>
      </div>
      <a class="download-btn" href="{dl_href}">Tải file ngay</a>
    </section>"""

        page = f"""<!doctype html>
<html lang="vi">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>{html.escape(title)}</title>
  <meta property="og:title" content="{html.escape(title)}" />
  <meta property="og:description" content="{html.escape(og_desc)}" />
  <meta property="og:image" content="{html.escape(og_img)}" />
  <meta property="og:type" content="website" />
  <link rel="icon" href="/logo.png" />
  <style>
    :root {{
      --bg: #081224;
      --card: rgba(15, 29, 56, 0.92);
      --text: #f1f5f9;
      --muted: #94a3b8;
      --line: rgba(148, 163, 184, 0.18);
      --btn: #19a7f0;
      --btn-text: #041322;
    }}
    * {{ box-sizing: border-box; }}
    body {{
      margin: 0;
      min-height: 100vh;
      display: grid;
      place-items: center;
      padding: 20px;
      font-family: system-ui, -apple-system, Segoe UI, Roboto, sans-serif;
      background: radial-gradient(circle at 50% 0%, #103263, var(--bg) 65%);
      color: var(--text);
    }}
    .card {{
      width: 100%;
      max-width: 680px;
      background: var(--card);
      border: 1px solid var(--line);
      border-radius: 22px;
      padding: 28px 30px;
      box-shadow: 0 24px 64px rgba(0, 0, 0, 0.42);
    }}
    .head {{ display: flex; align-items: center; gap: 16px; }}
    .logo {{
      width: 58px; height: 58px; border-radius: 14px;
      object-fit: contain; background: rgba(255,255,255,0.04); padding: 6px;
      border: 1px solid var(--line);
    }}
    .meta-top {{ font-size: 12px; letter-spacing: .06em; color: #38bdf8; font-weight: 700; text-transform: uppercase; }}
    h1 {{ margin: 4px 0 0; font-size: 32px; line-height: 1.15; }}
    .sub {{ margin: 18px 0 6px; font-size: 20px; font-weight: 600; }}
    .desc {{ margin: 0 0 20px; color: var(--muted); font-size: 14px; }}
    .file-box {{
      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 14px;
      padding: 16px 18px; border-radius: 14px;
      background: rgba(2, 10, 24, 0.55); border: 1px solid var(--line);
    }}
    .file-meta {{ min-width: 0; flex: 1 1 260px; }}
    .file-name {{ font-weight: 600; font-size: 15px; word-break: break-word; }}
    .file-info {{ color: var(--muted); font-size: 13px; margin-top: 4px; }}
    .download-btn {{
      display: inline-block; text-decoration: none;
      background: var(--btn); color: var(--btn-text);
      font-weight: 700; font-size: 14px; padding: 12px 22px; border-radius: 11px;
      white-space: nowrap;
    }}
    .download-btn:hover {{ filter: brightness(1.08); }}
    .foot {{
      margin-top: 22px; padding-top: 14px; border-top: 1px solid var(--line);
      display: flex; flex-wrap: wrap; gap: 10px 20px; justify-content: space-between;
      font-size: 13px; color: var(--muted);
    }}
    .foot a {{ color: var(--muted); text-decoration: none; }}
    .foot a:hover {{ color: var(--text); text-decoration: underline; }}
  </style>
</head>
<body>
  <main class="card">
    <div class="head">
      <img class="logo" src="/logo.png" alt="LEHA AirLink" />
      <div>
        <div class="meta-top">Nhà phát triển: LEHA • Phiên bản {html.escape(__version__)}</div>
        <h1>LEHA AirLink</h1>
      </div>
    </div>

    <div class="sub">Phần mềm truyền dữ liệu &amp; kết nối không dây đa nền tảng</div>
    <p class="desc">Tải trực tiếp trên trình duyệt cho PC, Android hoặc iOS — không cần cài ứng dụng.</p>

    {box}

    <footer class="foot">
      <span>Tác giả: LEHA</span>
      <span>Hỗ trợ: PC • Android • iOS</span>
      <a href="{RELEASE_URL}">Cài đặt LEHA AirLink</a>
    </footer>
  </main>
</body>
</html>"""
        return status, page.encode("utf-8")

    def stream_download(self, handler, share_id: str) -> None:
        status, rec = self.resolve(share_id)
        if status != 200 or not rec:
            code, body = self.render_page(share_id, "")
            handler.send_response(code)
            handler.send_header("Content-Type", "text/html; charset=utf-8")
            handler.send_header("Content-Length", str(len(body)))
            handler.end_headers()
            handler.wfile.write(body)
            return

        fpath = Path(rec["path"])
        fsize = fpath.stat().st_size
        mime, _ = mimetypes.guess_type(rec["filename"])
        ctype = mime or "application/octet-stream"
        ascii_name = re.sub(r'[^a-zA-Z0-9._-]', '_', rec["filename"])
        utf8_name = urllib.parse.quote(rec["filename"])

        start = 0
        end = fsize - 1
        range_hdr = handler.headers.get("Range")
        if range_hdr and range_hdr.startswith("bytes="):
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

        length = max(0, end - start + 1)
        handler.send_header("Content-Type", ctype)
        handler.send_header("Accept-Ranges", "bytes")
        handler.send_header("Content-Length", str(length))
        handler.send_header("Content-Disposition", f'attachment; filename="{ascii_name}"; filename*=UTF-8' + "''" + utf8_name)
        handler.end_headers()

        self.mark_downloaded(share_id)
        with fpath.open("rb") as fh:
            fh.seek(start)
            left = length
            while left > 0:
                chunk = fh.read(min(1024 * 1024, left))
                if not chunk:
                    break
                try:
                    handler.wfile.write(chunk)
                except OSError:
                    break
                left -= len(chunk)
