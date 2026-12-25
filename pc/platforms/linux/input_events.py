"""Physical mouse-click watcher (evdev, read-only, no grab).

Used by the auto page switcher: a real user click on the PC counts as one
switch even when the window was already the active one.  The watcher only
reads button events from devices that expose mouse/touch buttons; it never
grabs a device, so the desktop keeps receiving input normally.
"""
from __future__ import annotations

import glob
import select
import threading
import time
from typing import Dict

_LOCK = threading.Lock()
_STATE = {
    "seq": 0,
    "ts": 0.0,
    "started": False,
    "thread": None,
    "stop": False,
    "devices": 0,
}

_CODES = None


def _click_codes():
    global _CODES
    if _CODES is None:
        from evdev import ecodes as e
        _CODES = {
            e.BTN_LEFT,
            getattr(e, "BTN_TOUCH", 0x14A),
        }
    return _CODES


def _try_open(path: str):
    """Open an input device if it exposes a click button; otherwise return None."""
    try:
        from evdev import InputDevice, ecodes
        dev = InputDevice(path)
    except Exception:
        return None
    try:
        caps = dev.capabilities()
        keys = caps.get(ecodes.EV_KEY) or []
        if any(k in _click_codes() for k in keys):
            return dev
    except Exception:
        pass
    try:
        dev.close()
    except Exception:
        pass
    return None


def _scan_devices() -> Dict[str, object]:
    devices: Dict[str, object] = {}
    for path in sorted(glob.glob("/dev/input/event*")):
        dev = _try_open(path)
        if dev is not None:
            devices[path] = dev
    return devices


def _record_click() -> None:
    with _LOCK:
        _STATE["seq"] = int(_STATE["seq"]) + 1
        _STATE["ts"] = time.monotonic()


def _reader_loop(devices: Dict[str, object]) -> None:
    try:
        from evdev import ecodes
    except ImportError:
        for dev in devices.values():
            try:
                dev.close()
            except Exception:
                pass
        devices.clear()
        with _LOCK:
            _STATE["devices"] = 0
        return
    codes = _click_codes()
    last_scan = time.monotonic()
    while not _STATE["stop"]:
        now = time.monotonic()
        if now - last_scan > 4.0:
            last_scan = now
            for path in sorted(glob.glob("/dev/input/event*")):
                if path in devices:
                    continue
                dev = _try_open(path)
                if dev is not None:
                    devices[path] = dev
            with _LOCK:
                _STATE["devices"] = len(devices)
        if not devices:
            time.sleep(0.8)
            continue
        try:
            ready, _, _ = select.select(list(devices.values()), [], [], 1.0)
        except Exception:
            for dev in devices.values():
                try:
                    dev.close()
                except Exception:
                    pass
            devices.clear()
            last_scan = 0.0
            continue
        for dev in ready:
            try:
                for ev in dev.read():
                    if ev.type == ecodes.EV_KEY and ev.value == 1 and ev.code in codes:
                        _record_click()
            except Exception:
                path = None
                for p, d in devices.items():
                    if d is dev:
                        path = p
                        break
                if path is not None:
                    devices.pop(path, None)
                try:
                    dev.close()
                except Exception:
                    pass
        with _LOCK:
            _STATE["devices"] = len(devices)
    for dev in devices.values():
        try:
            dev.close()
        except Exception:
            pass
    with _LOCK:
        _STATE["devices"] = 0


def _ensure_started() -> None:
    with _LOCK:
        if _STATE["started"]:
            return
        if not glob.glob("/dev/input/event*"):
            return
        _STATE["started"] = True
    # First scan happens synchronously so has_click_device() is accurate on
    # the very first poll tick instead of after a delayed background scan.
    devices = _scan_devices()
    with _LOCK:
        _STATE["devices"] = len(devices)
        t = threading.Thread(
            target=_reader_loop, args=(devices,), daemon=True, name="DroidDeckInputClicks"
        )
        _STATE["thread"] = t
        t.start()


def get_click_seq() -> int:
    """Monotonic counter incremented on every physical mouse/touch click."""
    _ensure_started()
    with _LOCK:
        return int(_STATE["seq"])


def has_click_device() -> bool:
    _ensure_started()
    with _LOCK:
        return int(_STATE["devices"]) > 0


def stop() -> None:
    with _LOCK:
        _STATE["stop"] = True
        _STATE["started"] = False
