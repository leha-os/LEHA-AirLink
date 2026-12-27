"""Main entry point for LEHA AirLink by LEHA.

Copyright © 2026 Le Ha. Licensed under the Apache License, Version 2.0.
"""

import argparse
import json
import sys
import urllib.request
from pathlib import Path
from typing import List

from leha_airlink import PORT_UI_HTTP
from leha_airlink.app import LehaAirLinkApp


def resolve_base_dir() -> Path:
    """Resolve resource root for both source execution and frozen PyInstaller bundles."""
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        return Path(meipass)
    if getattr(sys, "frozen", False):
        exe_dir = Path(sys.executable).resolve().parent
        if (exe_dir / "_internal").is_dir():
            return exe_dir / "_internal"
        return exe_dir
    return Path(__file__).resolve().parent


def _post_running_instance(endpoint: str, payload: dict) -> bool:
    """Send a fast loopback IPC command to an already-running LEHA AirLink daemon."""
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    for port in range(PORT_UI_HTTP, PORT_UI_HTTP + 20):
        try:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}{endpoint}",
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=0.35) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            continue
    return False


def forward_share_to_running_instance(paths: List[str]) -> bool:
    """Send shared file paths to an already running local LEHA AirLink instance."""
    return _post_running_instance("/api/share/enqueue", {"paths": paths})


def wake_running_instance(open_modal: str = "") -> bool:
    """Wake and focus an already running background LEHA AirLink daemon instantly."""
    return _post_running_instance("/api/window/focus", {"open_modal": open_modal})


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="LEHA AirLink Desktop Suite by LEHA")
    parser.add_argument("--headless", action="store_true", help="Run network services without opening a desktop window")
    parser.add_argument("--minimized", action="store_true", help="Launch silently into the system tray")
    parser.add_argument("--share", nargs="+", default=[], help="Enqueue files or folders from OS Share menu")
    parser.add_argument("--quick-link", action="store_true", help="Open directly into Instant Send Link view")
    parser.add_argument("--dropzone", action="store_true", help="Open directly into Receive Dropzone view")
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    if args.share and forward_share_to_running_instance(args.share):
        return

    if not args.headless and not args.minimized:
        modal = "send" if args.quick_link else ("dropzone" if args.dropzone else "")
        if wake_running_instance(open_modal=modal):
            return

    app = LehaAirLinkApp(
        base_dir=resolve_base_dir(),
        headless=args.headless,
        minimized=args.minimized,
        initial_share_paths=args.share,
    )
    app.run()


if __name__ == "__main__":
    main()
