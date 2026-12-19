"""Background Bluetooth Low Energy (BLE) proximity radar for detecting nearby LEHA AirLink devices."""

import asyncio
import threading
import time
from typing import Callable, Dict, Optional

LEHA_BLE_SERVICE_UUID = "4c454841-5341-4000-8000-4149524c494e"


class BleNearbyScanner:
    """Scans BLE advertisements for nearby LEHA AirLink Android/PC peers even across different Wi-Fi networks."""

    def __init__(self, on_detected: Callable[[Dict], None]) -> None:
        self._on_detected = on_detected
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._seen_at: Dict[str, float] = {}

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="leha-ble-radar", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def _run(self) -> None:
        try:
            from bleak import BleakScanner  # type: ignore
        except Exception:
            return

        async def _loop() -> None:
            while not self._stop.is_set():
                try:
                    def _cb(device, adv_data) -> None:
                        uuids = [u.lower() for u in (getattr(adv_data, "service_uuids", None) or [])]
                        local_name = getattr(adv_data, "local_name", None) or getattr(device, "name", None) or ""
                        if LEHA_BLE_SERVICE_UUID not in uuids and not local_name.startswith("LEHA-"):
                            return
                        addr = getattr(device, "address", "") or local_name
                        now = time.time()
                        if now - self._seen_at.get(addr, 0.0) < 35.0:
                            return
                        self._seen_at[addr] = now
                        display_name = local_name.replace("LEHA-", "", 1).strip() or f"Android ({addr[-5:]})"
                        rssi = getattr(adv_data, "rssi", None)
                        try:
                            self._on_detected({
                                "device_id": f"ble-{addr}",
                                "name": display_name,
                                "device_type": "phone",
                                "ip": "",
                                "via": "Bluetooth BLE",
                                "rssi": rssi,
                            })
                        except Exception:
                            pass

                    scanner = BleakScanner(detection_callback=_cb)
                    await scanner.start()
                    for _ in range(25):
                        if self._stop.is_set():
                            break
                        await asyncio.sleep(0.4)
                    await scanner.stop()
                except Exception:
                    await asyncio.sleep(6.0)

        try:
            asyncio.run(_loop())
        except Exception:
            pass
