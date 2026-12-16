"""Low-latency remote desktop frame engine with Win32 GDI BitBlt, hardware cursor overlay, and multi-monitor support."""

import ctypes
import io
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

QUALITY_PRESETS: Dict[str, Dict[str, Any]] = {
    "fast": {"label": "Siêu mượt", "max_width": 768, "quality": 38, "fps": 25},
    "balanced": {"label": "Cân bằng", "max_width": 1120, "quality": 56, "fps": 20},
    "hd": {"label": "Rõ nét HD", "max_width": 1440, "quality": 74, "fps": 16},
    "ultra": {"label": "Siêu nét", "max_width": 1920, "quality": 86, "fps": 12},
}


def is_windows_admin() -> bool:
    """Return True if the current process holds Administrator privileges on Windows."""
    if os.name != "nt":
        return os.geteuid() == 0 if hasattr(os, "geteuid") else False
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


def relaunch_as_admin(app_root: Path) -> Tuple[bool, str]:
    """Request Windows UAC elevation so Remote PC can control elevated/admin windows."""
    if os.name != "nt":
        return False, "Chỉ hỗ trợ nâng quyền UAC trên Windows."
    if is_windows_admin():
        return True, "Ứng dụng đang chạy với quyền Quản trị viên."
    try:
        if getattr(sys, "frozen", False):
            exe = sys.executable
            params = ""
        else:
            exe = sys.executable
            if exe.lower().endswith("python.exe"):
                candidate = Path(exe).with_name("pythonw.exe")
                if candidate.is_file():
                    exe = str(candidate)
            params = f'"{app_root / "main.py"}"'
        ret = ctypes.windll.shell32.ShellExecuteW(None, "runas", exe, params, str(app_root), 1)
        if int(ret) > 32:
            return True, "Đang khởi động lại với quyền Quản trị viên..."
        return False, "Yêu cầu nâng quyền đã bị hủy."
    except Exception as exc:
        return False, str(exc)


def list_monitors() -> List[Dict[str, Any]]:
    """Enumerate display monitors with virtual desktop coordinates."""
    if os.name != "nt":
        return [{"id": 0, "name": "Màn hình chính", "left": 0, "top": 0, "width": 1920, "height": 1080, "primary": True}]

    try:
        from ctypes import wintypes

        user32 = ctypes.windll.user32
        try:
            user32.SetProcessDPIAware()
        except Exception:
            pass

        class RECT(ctypes.Structure):
            _fields_ = [
                ("left", wintypes.LONG),
                ("top", wintypes.LONG),
                ("right", wintypes.LONG),
                ("bottom", wintypes.LONG),
            ]

        monitors: List[Dict[str, Any]] = []
        MONITORENUMPROC = ctypes.WINFUNCTYPE(
            ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p, ctypes.POINTER(RECT), ctypes.c_void_p
        )

        def _cb(hmon, _hdc, rect_ptr, _lparam):
            r = rect_ptr.contents
            w = max(1, int(r.right - r.left))
            h = max(1, int(r.bottom - r.top))
            idx = len(monitors)
            is_prim = (r.left == 0 and r.top == 0)
            monitors.append(
                {
                    "id": idx,
                    "name": f"Màn hình {idx + 1}" + (" (Chính)" if is_prim else ""),
                    "left": int(r.left),
                    "top": int(r.top),
                    "width": w,
                    "height": h,
                    "primary": is_prim,
                }
            )
            return 1

        user32.EnumDisplayMonitors(0, 0, MONITORENUMPROC(_cb), 0)
        if monitors:
            # Sort primary monitor first
            monitors.sort(key=lambda m: (not m["primary"], m["left"], m["top"]))
            for idx, m in enumerate(monitors):
                m["id"] = idx
                m["name"] = f"Màn hình {idx + 1}" + (" (Chính)" if m["primary"] else "")
            if len(monitors) > 1:
                min_l = min(m["left"] for m in monitors)
                min_t = min(m["top"] for m in monitors)
                max_r = max(m["left"] + m["width"] for m in monitors)
                max_b = max(m["top"] + m["height"] for m in monitors)
                monitors.append(
                    {
                        "id": -1,
                        "name": "Tất cả màn hình",
                        "left": min_l,
                        "top": min_t,
                        "width": max_r - min_l,
                        "height": max_b - min_t,
                        "primary": False,
                    }
                )
            return monitors
    except Exception:
        pass

    try:
        user32 = ctypes.windll.user32
        w = int(user32.GetSystemMetrics(0)) or 1920
        h = int(user32.GetSystemMetrics(1)) or 1080
    except Exception:
        w, h = 1920, 1080
    return [{"id": 0, "name": "Màn hình 1 (Chính)", "left": 0, "top": 0, "width": w, "height": h, "primary": True}]


def get_monitor_rect(monitor_id: int = 0) -> Tuple[int, int, int, int]:
    """Return (left, top, width, height) for the selected monitor id."""
    mons = list_monitors()
    for m in mons:
        if m["id"] == monitor_id:
            return m["left"], m["top"], m["width"], m["height"]
    m0 = mons[0]
    return m0["left"], m0["top"], m0["width"], m0["height"]


def _capture_win32_gdi_with_cursor(left: int, top: int, width: int, height: int, draw_cursor: bool = True):
    """Capture desktop region using fast Win32 GDI BitBlt and composite the real system cursor."""
    from ctypes import wintypes
    from PIL import Image  # type: ignore

    user32 = ctypes.windll.user32
    gdi32 = ctypes.windll.gdi32

    SRCCOPY = 0x00CC0020
    CAPTUREBLT = 0x40000000
    DIB_RGB_COLORS = 0
    BI_RGB = 0
    CURSOR_SHOWING = 0x00000001
    DI_NORMAL = 0x0003

    class BITMAPINFOHEADER(ctypes.Structure):
        _fields_ = [
            ("biSize", wintypes.DWORD),
            ("biWidth", wintypes.LONG),
            ("biHeight", wintypes.LONG),
            ("biPlanes", wintypes.WORD),
            ("biBitCount", wintypes.WORD),
            ("biCompression", wintypes.DWORD),
            ("biSizeImage", wintypes.DWORD),
            ("biXPelsPerMeter", wintypes.LONG),
            ("biYPelsPerMeter", wintypes.LONG),
            ("biClrUsed", wintypes.DWORD),
            ("biClrImportant", wintypes.DWORD),
        ]

    class POINT(ctypes.Structure):
        _fields_ = [("x", wintypes.LONG), ("y", wintypes.LONG)]

    class CURSORINFO(ctypes.Structure):
        _fields_ = [
            ("cbSize", wintypes.DWORD),
            ("flags", wintypes.DWORD),
            ("hCursor", ctypes.c_void_p),
            ("ptScreenPos", POINT),
        ]

    class ICONINFO(ctypes.Structure):
        _fields_ = [
            ("fIcon", wintypes.BOOL),
            ("xHotspot", wintypes.DWORD),
            ("yHotspot", wintypes.DWORD),
            ("hbmMask", ctypes.c_void_p),
            ("hbmColor", ctypes.c_void_p),
        ]

    hdc_screen = user32.GetDC(0)
    hdc_mem = gdi32.CreateCompatibleDC(hdc_screen)
    hbmp = gdi32.CreateCompatibleBitmap(hdc_screen, width, height)
    old_obj = gdi32.SelectObject(hdc_mem, hbmp)

    try:
        gdi32.BitBlt(hdc_mem, 0, 0, width, height, hdc_screen, left, top, SRCCOPY | CAPTUREBLT)

        if draw_cursor:
            ci = CURSORINFO()
            ci.cbSize = ctypes.sizeof(CURSORINFO)
            if user32.GetCursorInfo(ctypes.byref(ci)) and (ci.flags & CURSOR_SHOWING) and ci.hCursor:
                hx, hy = 0, 0
                ii = ICONINFO()
                if user32.GetIconInfo(ctypes.c_void_p(ci.hCursor), ctypes.byref(ii)):
                    hx, hy = int(ii.xHotspot), int(ii.yHotspot)
                    if ii.hbmMask:
                        gdi32.DeleteObject(ctypes.c_void_p(ii.hbmMask))
                    if ii.hbmColor:
                        gdi32.DeleteObject(ctypes.c_void_p(ii.hbmColor))
                cx = int(ci.ptScreenPos.x) - left - hx
                cy = int(ci.ptScreenPos.y) - top - hy
                user32.DrawIconEx(hdc_mem, cx, cy, ctypes.c_void_p(ci.hCursor), 0, 0, 0, 0, DI_NORMAL)

        bmi = BITMAPINFOHEADER()
        bmi.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.biWidth = width
        bmi.biHeight = -height  # top-down DIB
        bmi.biPlanes = 1
        bmi.biBitCount = 32
        bmi.biCompression = BI_RGB

        buf = ctypes.create_string_buffer(width * height * 4)
        gdi32.GetDIBits(hdc_mem, hbmp, 0, height, buf, ctypes.byref(bmi), DIB_RGB_COLORS)
        return Image.frombuffer("RGB", (width, height), buf, "raw", "BGRX", 0, 1)
    finally:
        gdi32.SelectObject(hdc_mem, old_obj)
        gdi32.DeleteObject(hbmp)
        gdi32.DeleteDC(hdc_mem)
        user32.ReleaseDC(0, hdc_screen)


def capture_remote_frame_jpeg(
    preset: str = "balanced",
    monitor_id: int = 0,
    max_width: Optional[int] = None,
    quality: Optional[int] = None,
    draw_cursor: bool = True,
) -> Optional[bytes]:
    """Capture a single compressed JPEG frame with real cursor overlay using the selected preset."""
    cfg = QUALITY_PRESETS.get((preset or "balanced").lower(), QUALITY_PRESETS["balanced"])
    target_w = max(360, min(1920, int(max_width or cfg["max_width"])))
    target_q = max(25, min(92, int(quality or cfg["quality"])))

    left, top, width, height = get_monitor_rect(monitor_id)
    img = None

    if os.name == "nt":
        try:
            img = _capture_win32_gdi_with_cursor(left, top, width, height, draw_cursor=draw_cursor)
        except Exception:
            img = None

    if img is None:
        try:
            from PIL import ImageGrab  # type: ignore

            bbox = (left, top, left + width, top + height) if os.name == "nt" else None
            img = ImageGrab.grab(bbox=bbox)
        except Exception:
            img = None

    if img is not None:
        try:
            from PIL import Image  # type: ignore

            if img.width > target_w:
                ratio = target_w / float(img.width)
                img = img.resize((target_w, max(1, int(img.height * ratio))), Image.Resampling.BILINEAR)
            if img.mode != "RGB":
                img = img.convert("RGB")
            out = io.BytesIO()
            img.save(out, format="JPEG", quality=target_q, subsampling=2)
            return out.getvalue()
        except Exception:
            pass

    return None


def resolve_preset_fps(preset: str = "balanced") -> int:
    cfg = QUALITY_PRESETS.get((preset or "balanced").lower(), QUALITY_PRESETS["balanced"])
    return int(cfg["fps"])


def map_normalized_to_screen(nx: float, ny: float, monitor_id: int = 0) -> Tuple[int, int]:
    """Map normalized [0..1] remote viewer coordinates onto the selected physical monitor."""
    left, top, width, height = get_monitor_rect(monitor_id)
    clamped_x = max(0.0, min(1.0, float(nx)))
    clamped_y = max(0.0, min(1.0, float(ny)))
    return int(left + clamped_x * max(1, width - 1)), int(top + clamped_y * max(1, height - 1))
