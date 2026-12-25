from __future__ import annotations

import time
from typing import Dict, List

_KEYSYM_ALIASES: Dict[str, str] = {
    "ctrl": "Control_L", "control": "Control_L", "shift": "Shift_L", "alt": "Alt_L",
    "win": "Super_L", "meta": "Super_L", "super": "Super_L",
    "enter": "Return", "return": "Return", "esc": "Escape", "escape": "Escape",
    "space": "space", "tab": "Tab", "backspace": "BackSpace",
    "delete": "Delete", "del": "Delete", "insert": "Insert",
    "home": "Home", "end": "End", "pageup": "Prior", "pagedown": "Next",
    "up": "Up", "down": "Down", "left": "Left", "right": "Right",
    "printscreen": "Print", "prtsc": "Print",
    "media_next": "XF86AudioNext", "media_prev": "XF86AudioPrev",
    "media_stop": "XF86AudioStop", "media_play_pause": "XF86AudioPlay",
    "vol_mute": "XF86AudioMute", "vol_up": "XF86AudioRaiseVolume",
    "vol_down": "XF86AudioLowerVolume",
}
for _i in range(1, 13):
    _KEYSYM_ALIASES[f"f{_i}"] = f"F{_i}"


def press_hotkey(combo: str) -> None:
    from Xlib import X, XK, display
    from Xlib.ext import xtest

    d = display.Display()
    try:
        parts = [p.strip().lower() for p in combo.split("+") if p.strip()]
        keycodes: List[int] = []
        for p in parts:
            name = _KEYSYM_ALIASES.get(p, p)
            ks = XK.string_to_keysym(name)
            if not ks and len(name) == 1:
                ks = ord(name.upper()) if name.isalpha() else ord(name)
            kc = d.keysym_to_keycode(ks) if ks else 0
            if not kc:
                raise ValueError(f"不支持的按键名称: {p}")
            keycodes.append(kc)
        pressed = []
        try:
            for kc in keycodes:
                xtest.fake_input(d, X.KeyPress, kc)
                pressed.append(kc)
                d.sync()
                time.sleep(0.015)
        finally:
            for kc in reversed(pressed):
                try:
                    xtest.fake_input(d, X.KeyRelease, kc)
                    d.sync()
                    time.sleep(0.01)
                except Exception:
                    pass
    finally:
        d.close()
