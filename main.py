"""Main entry point for LEHA AirLink."""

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
    return Path(__file__).resolve().parent


def forward_share_to_running_instance(paths: List[str]) -> bool:
    """Send shared file paths to an already running local LEHA AirLink instance."""
    payload = json.dumps({"paths": paths}, ensure_ascii=False).encode("utf-8")
    for port in range(PORT_UI_HTTP, PORT_UI_HTTP + 20):
        try:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/share/enqueue",
                data=payload,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=0.6) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            continue
    return False


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="LEHA AirLink Desktop Suite")
    parser.add_argument("--headless", action="store_true", help="Run network services without opening a desktop window")
    parser.add_argument("--minimized", action="store_true", help="Launch silently in background")
    parser.add_argument("--share", nargs="+", default=[], help="Enqueue files or folders from OS Share menu")
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    if args.share and forward_share_to_running_instance(args.share):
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
