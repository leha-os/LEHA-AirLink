#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if command -v python3 >/dev/null 2>&1; then
  exec python3 main.py "$@"
elif command -v python >/dev/null 2>&1; then
  exec python main.py "$@"
else
  echo "[LEHA AirLink] Python 3.9+ is required."
  exit 1
fi
