"""Extended Second Screen manager for turning tablets and foldables into a secondary PC monitor."""

import os
import subprocess
from pathlib import Path
from typing import Any, Dict, Tuple

from .remote_stream import list_monitors


class ExtendDisplayManager:
    """Detects physical/virtual secondary displays and controls Windows DisplaySwitch projection modes."""

    def __init__(self, app_root: Path) -> None:
        self._app_root = app_root

    def get_status(self) -> Dict[str, Any]:
        monitors = list_monitors()
        physical = [m for m in monitors if m["id"] >= 0]
        has_second = len(physical) >= 2
        recommended_id = 1 if has_second else 0
        return {
            "monitors": monitors,
            "monitor_count": len(physical),
            "has_extended_display": has_second,
            "recommended_monitor_id": recommended_id,
            "installer_available": (self._app_root / "Install_Virtual_Display.bat").is_file(),
        }

    def set_windows_projection(self, mode: str) -> Tuple[bool, str]:
        """Switch Windows display topology (extend, clone, internal, external)."""
        if os.name != "nt":
            return False, "Chuyển chế độ hiển thị chỉ khả dụng trên Windows."

        FLAG_MAP = {
            "extend": "/extend",
            "clone": "/clone",
            "internal": "/internal",
            "external": "/external",
        }
        flag = FLAG_MAP.get((mode or "").strip().lower())
        if not flag:
            return False, f"Chế độ không hợp lệ: {mode}"

        try:
            subprocess.Popen(
                ["DisplaySwitch.exe", flag],
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            labels = {
                "extend": "Mở rộng màn hình (Extend)",
                "clone": "Nhân đôi màn hình (Clone)",
                "internal": "Chỉ màn hình chính",
                "external": "Chỉ màn hình phụ",
            }
            return True, f"Đã chuyển sang chế độ: {labels[mode.lower()]}"
        except Exception as exc:
            return False, str(exc)

    def launch_virtual_display_installer(self) -> Tuple[bool, str]:
        """Launch the bundled Windows Virtual Display Driver setup helper."""
        if os.name != "nt":
            return False, "Trình cài màn hình ảo chỉ hỗ trợ Windows 10/11."
        bat = self._app_root / "Install_Virtual_Display.bat"
        if not bat.is_file():
            return False, "Không tìm thấy Install_Virtual_Display.bat."
        try:
            os.startfile(str(bat))  # type: ignore[attr-defined]
            return True, "Đã mở trình cài đặt Virtual Display Driver."
        except Exception as exc:
            return False, str(exc)
