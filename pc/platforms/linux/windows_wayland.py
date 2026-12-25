from __future__ import annotations

import os
from typing import Any, Dict, List, Optional, Tuple

from . import wayland_kwin, windows_gnome, windows_niri, windows_wlroots, windows_x11
from .session import session_type

_SELECTED: Optional[Dict[str, Any]] = None


def _select() -> Dict[str, Any]:
    """Pick the best available window backend for this Wayland session (cached)."""
    global _SELECTED
    if _SELECTED is not None:
        return _SELECTED
    name = "none"
    mod = None
    if session_type() == "wayland":
        if wayland_kwin.query_wayland_available():
            name, mod = "kwin", wayland_kwin
        elif windows_gnome.available():
            name, mod = "gnome", windows_gnome
        elif windows_niri.available():
            name, mod = "niri", windows_niri
        elif windows_wlroots.available():
            name, mod = windows_wlroots.backend_name(), windows_wlroots
    if mod is None:
        if os.environ.get("DISPLAY"):
            name, mod = "x11", windows_x11
    _SELECTED = {"name": name, "mod": mod}
    return _SELECTED


def init() -> bool:
    sel = _select()
    if sel["name"] == "kwin":
        return wayland_kwin.start()
    return False


def shutdown() -> None:
    if _select()["name"] == "kwin":
        wayland_kwin.stop()


def capabilities() -> Dict[str, Any]:
    sel = _select()
    name = sel["name"]
    focus_ok = name in ("kwin", "sway", "hyprland", "niri", "x11") or (
        name == "gnome" and windows_gnome.can_focus()
    )
    return {
        "windows": sel["mod"] is not None,
        "focus": focus_ok,
        "window_backend": name,
    }


def get_foreground_app() -> Tuple[str, str]:
    sel = _select()
    mod = sel["mod"]
    if mod is None:
        return "", ""
    try:
        r = mod.get_foreground_app()
    except Exception:
        r = ("", "")
    if r[0] or r[1] or sel["name"] == "x11":
        return r
    # XWayland fallback for compositors without a Wayland window bridge
    try:
        return windows_x11.get_foreground_app()
    except Exception:
        return r


def list_running_gui_apps() -> List[Dict[str, str]]:
    sel = _select()
    mod = sel["mod"]
    if mod is None:
        return []
    try:
        return mod.list_running_gui_apps()
    except Exception:
        return []


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    sel = _select()
    mod = sel["mod"]
    if mod is None:
        return False, ""
    try:
        ok, msg = mod.focus_running_app(path_or_cmd)
    except Exception:
        ok, msg = False, ""
    if ok:
        return ok, msg
    if sel["name"] != "x11":
        try:
            return windows_x11.focus_running_app(path_or_cmd)
        except Exception:
            pass
    return False, ""


def is_click_inside_foreground_window() -> bool:
    """True when a click just landed inside the active window (backend may override)."""
    sel = _select()
    mod = sel["mod"]
    fn = getattr(mod, "is_click_inside_foreground_window", None) if mod is not None else None
    if fn is None:
        return True
    try:
        return bool(fn())
    except Exception:
        return True
