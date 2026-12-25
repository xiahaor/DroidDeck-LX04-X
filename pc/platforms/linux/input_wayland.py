from __future__ import annotations

import threading
import time
from typing import Dict, List

_LOCK = threading.Lock()
_UI = None
_CODE_CACHE: Dict[str, int] = {}


def _evdev():
    from evdev import ecodes
    return ecodes


def _build_map():
    e = _evdev()
    m = {
        "ctrl": e.KEY_LEFTCTRL, "control": e.KEY_LEFTCTRL,
        "shift": e.KEY_LEFTSHIFT, "alt": e.KEY_LEFTALT,
        "win": e.KEY_LEFTMETA, "meta": e.KEY_LEFTMETA, "super": e.KEY_LEFTMETA,
        "enter": e.KEY_ENTER, "return": e.KEY_ENTER,
        "esc": e.KEY_ESC, "escape": e.KEY_ESC,
        "space": e.KEY_SPACE, "tab": e.KEY_TAB,
        "backspace": e.KEY_BACKSPACE, "delete": e.KEY_DELETE, "del": e.KEY_DELETE,
        "insert": e.KEY_INSERT, "home": e.KEY_HOME, "end": e.KEY_END,
        "pageup": e.KEY_PAGEUP, "pagedown": e.KEY_PAGEDOWN,
        "up": e.KEY_UP, "down": e.KEY_DOWN, "left": e.KEY_LEFT, "right": e.KEY_RIGHT,
        "printscreen": e.KEY_SYSRQ, "prtsc": e.KEY_SYSRQ,
        "media_next": e.KEY_NEXTSONG, "media_prev": e.KEY_PREVIOUSSONG,
        "media_stop": e.KEY_STOPCD, "media_play_pause": e.KEY_PLAYPAUSE,
        "vol_mute": e.KEY_MUTE, "vol_up": e.KEY_VOLUMEUP, "vol_down": e.KEY_VOLUMEDOWN,
    }
    for i in range(1, 13):
        m[f"f{i}"] = getattr(e, f"KEY_F{i}")
    for c in "abcdefghijklmnopqrstuvwxyz":
        m[c] = getattr(e, f"KEY_{c.upper()}")
    for d in "0123456789":
        m[d] = getattr(e, f"KEY_{d}")
    return m


def _get_ui():
    global _UI
    if _UI is not None:
        return _UI
    from evdev import UInput
    e = _evdev()
    mapping = _build_map()
    codes = sorted(set(mapping.values()))
    _UI = UInput({e.EV_KEY: codes}, name="DroidDeck Virtual Keyboard")
    return _UI


def press_hotkey(combo: str) -> None:
    """Inject a key combination via a uinput virtual keyboard (Wayland-safe)."""
    mapping = _build_map()
    parts = [p.strip().lower() for p in combo.split("+") if p.strip()]
    codes: List[int] = []
    for p in parts:
        code = mapping.get(p)
        if code is None:
            if len(p) == 1:
                code = mapping.get(p.lower())
            if code is None:
                raise ValueError(f"不支持的按键名称: {p}")
        codes.append(code)
    if not codes:
        return
    with _LOCK:
        ui = _get_ui()
        e = _evdev()
        pressed: List[int] = []
        try:
            for code in codes:
                ui.write(e.EV_KEY, code, 1)
                pressed.append(code)
                ui.syn()
                time.sleep(0.015)
        finally:
            for code in reversed(pressed):
                try:
                    ui.write(e.EV_KEY, code, 0)
                    ui.syn()
                    time.sleep(0.01)
                except Exception:
                    pass
            try:
                ui.syn()
            except Exception:
                pass


def close() -> None:
    global _UI
    with _LOCK:
        if _UI is not None:
            try:
                _UI.close()
            except Exception:
                pass
            _UI = None
