"""Thread-safe persistent configuration storage with atomic disk commits.

Copyright © 2026 Le Ha. Licensed under the Apache License, Version 2.0.
"""

import json
import os
import secrets
import socket
import threading
import uuid
from pathlib import Path
from typing import Any, Dict


def _default_config_dir() -> Path:
    if os.name == "nt":
        base = os.environ.get("APPDATA") or str(Path.home())
        return Path(base) / "LEHA_AirLink"
    return Path.home() / ".config" / "leha_airlink"


def _default_receive_dir() -> str:
    return str(Path.home() / "Downloads" / "LEHA_AirLink")


def _default_media_sync_dir() -> str:
    return str(Path.home() / "Pictures" / "LEHA_MediaSync")


class ConfigManager:
    """Manages application preferences with instant atomic persistence."""

    DEFAULTS: Dict[str, Any] = {
        "device_id": "",
        "device_name": "",
        "mobile_bridge_token": "",
        "start_with_windows": True,
        "start_minimized": True,
        "keep_background_service": True,
        "sound_transfer": True,
        "receive_dir": "",
        "media_sync_dir": "",
        "separate_mobile_media": False,
        "flow_auto_save_downloads": True,
        "duplicate_policy": "rename",
        "chat_lan_enabled": True,
        "chat_remote_enabled": False,
        "remote_relay_url": "",
        "remote_room_code": "leha-vault",
        "sound_chat": True,
        "pair_pin": "",
        "confirm_incoming": False,
        "auto_accept_pin": True,
        "mobile_bridge_enabled": True,
        "pc_browse_enabled": True,
        "pc_browse_scope": "full",
        "pc_shared_roots": [],
        "remote_control_enabled": True,
        "remote_full_control": True,
        "clipboard_auto_sync": False,
        "theme": "light",
        "manual_peers": [],
        "known_wol_hosts": [],
    }

    def __init__(self, config_path: Path | None = None) -> None:
        self._lock = threading.RLock()
        self._dir = _default_config_dir()
        self._dir.mkdir(parents=True, exist_ok=True)
        self._path = config_path or (self._dir / "settings.json")
        self._data: Dict[str, Any] = {}
        self._load()

    def _load(self) -> None:
        with self._lock:
            loaded: Dict[str, Any] = {}
            if self._path.exists():
                try:
                    loaded = json.loads(self._path.read_text(encoding="utf-8"))
                except (OSError, json.JSONDecodeError):
                    loaded = {}

            merged = dict(self.DEFAULTS)
            merged.update(loaded)

            if not merged.get("device_id"):
                merged["device_id"] = uuid.uuid4().hex[:12]
            if not merged.get("device_name"):
                merged["device_name"] = socket.gethostname() or "LEHA-Node"
            if not merged.get("mobile_bridge_token"):
                merged["mobile_bridge_token"] = secrets.token_urlsafe(6).replace("-", "").replace("_", "")[:8].lower()
            if not merged.get("receive_dir"):
                merged["receive_dir"] = _default_receive_dir()
            if not merged.get("media_sync_dir"):
                merged["media_sync_dir"] = _default_media_sync_dir()

            self._data = merged
            Path(self._data["receive_dir"]).mkdir(parents=True, exist_ok=True)
            Path(self._data["media_sync_dir"]).mkdir(parents=True, exist_ok=True)
            self._save_locked()

    def _save_locked(self) -> None:
        tmp_path = self._path.with_suffix(".tmp")
        tmp_path.write_text(
            json.dumps(self._data, indent=2, ensure_ascii=False),
            encoding="utf-8",
        )
        os.replace(tmp_path, self._path)

    def get_all(self) -> Dict[str, Any]:
        with self._lock:
            return dict(self._data)

    def get(self, key: str, default: Any = None) -> Any:
        with self._lock:
            return self._data.get(key, default)

    def update(self, patch: Dict[str, Any]) -> Dict[str, Any]:
        with self._lock:
            for key, value in patch.items():
                if key in self.DEFAULTS:
                    self._data[key] = value
            if patch.get("receive_dir"):
                Path(self._data["receive_dir"]).mkdir(parents=True, exist_ok=True)
            if patch.get("media_sync_dir"):
                Path(self._data["media_sync_dir"]).mkdir(parents=True, exist_ok=True)
            self._save_locked()
            return dict(self._data)
