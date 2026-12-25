from __future__ import annotations

import json
import os
import threading
from typing import Any, Dict, List, Optional, Tuple

_BRIDGE_BUS = "io.droiddeck.WindowBridge"
_BRIDGE_PATH = "/io/droiddeck/WindowBridge"
_BRIDGE_IFACE = "io.droiddeck.WindowBridge"

_MODE: Optional[str] = None  # "bridge" | "introspect" | "none"
_DBUS_LOCK = threading.Lock()


def _detect_mode() -> str:
    """Prefer DroidDeck's GNOME Shell extension bridge; fall back to read-only Introspect."""
    global _MODE
    with _DBUS_LOCK:
        if _MODE is not None:
            return _MODE
        try:
            import dbus

            bus = dbus.SessionBus()
            try:
                if bus.name_has_owner(_BRIDGE_BUS):
                    obj = bus.get_object(_BRIDGE_BUS, _BRIDGE_PATH)
                    dbus.Interface(obj, _BRIDGE_IFACE).GetFocusedWindow()
                    _MODE = "bridge"
                    return _MODE
            except Exception:
                pass
            try:
                if not bus.name_has_owner("org.gnome.Shell"):
                    _MODE = "none"
                    return _MODE
            except Exception:
                pass
            obj = bus.get_object("org.gnome.Shell", "/org/gnome/Shell/Introspect")
            dbus.Interface(obj, "org.gnome.Shell.Introspect").GetWindows()
            _MODE = "introspect"
        except Exception:
            _MODE = "none"
        return _MODE


def available() -> bool:
    return _detect_mode() != "none"


def can_focus() -> bool:
    return _detect_mode() == "bridge"


def _bridge_iface():
    import dbus

    bus = dbus.SessionBus()
    obj = bus.get_object(_BRIDGE_BUS, _BRIDGE_PATH)
    return dbus.Interface(obj, _BRIDGE_IFACE)


def _bridge_focused() -> Optional[Dict[str, Any]]:
    global _MODE
    with _DBUS_LOCK:
        try:
            raw = str(_bridge_iface().GetFocusedWindow() or "{}")
            data = json.loads(raw)
            return data if isinstance(data, dict) else None
        except Exception:
            _MODE = None
            return None


def _introspect_windows() -> List[Dict[str, object]]:
    with _DBUS_LOCK:
        try:
            import dbus

            bus = dbus.SessionBus()
            obj = bus.get_object("org.gnome.Shell", "/org/gnome/Shell/Introspect")
            iface = dbus.Interface(obj, "org.gnome.Shell.Introspect")
            raw = iface.GetWindows()
            out: List[Dict[str, object]] = []
            for _wid, info in raw.items():
                d: Dict[str, object] = {}
                for k, v in info.items():
                    d[str(k)] = v
                out.append(d)
            return out
        except Exception:
            return []


def _win_name(info: Dict[str, object]) -> str:
    wm = str(info.get("wm-class") or info.get("wm_class") or "").strip()
    app_id = str(info.get("app-id") or info.get("app_id") or "").strip()
    return wm or app_id


def get_foreground_app() -> Tuple[str, str]:
    mode = _detect_mode()
    if mode == "bridge":
        info = _bridge_focused()
        if not info:
            return "", ""
        return _win_name(info), str(info.get("title") or "")
    for info in _introspect_windows():
        try:
            if bool(info.get("has-focus")):
                return _win_name(info), str(info.get("title") or "")
        except Exception:
            continue
    return "", ""


def is_click_inside_foreground_window() -> bool:
    if _detect_mode() != "bridge":
        return True
    info = _bridge_focused()
    if not info:
        return True
    try:
        cx = int(info.get("cursor_x", -1))
        cy = int(info.get("cursor_y", -1))
        w = int(info.get("w", 0))
        h = int(info.get("h", 0))
        if cx < 0 or cy < 0 or w <= 0 or h <= 0:
            return True
        x = int(info.get("x", 0))
        y = int(info.get("y", 0))
        return x <= cx <= x + w and y <= cy <= y + h
    except Exception:
        return True


def list_running_gui_apps() -> List[Dict[str, str]]:
    mode = _detect_mode()
    raw_list: List[Dict[str, object]] = []
    if mode == "bridge":
        try:
            parsed = json.loads(str(_bridge_iface().ListWindows() or "[]"))
            if isinstance(parsed, list):
                raw_list = parsed
        except Exception:
            return []
    else:
        raw_list = _introspect_windows()

    seen = set()
    results: List[Dict[str, str]] = []
    for info in raw_list:
        try:
            if bool(info.get("is-hidden")) or bool(info.get("hidden")):
                continue
            name = _win_name(info)
            if not name:
                continue
            low = name.lower()
            if low in seen:
                continue
            seen.add(low)
            app_id = str(info.get("app-id") or info.get("app_id") or name)
            results.append({"name": name, "display": name, "exe": app_id})
        except Exception:
            continue
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    if _detect_mode() != "bridge":
        # GNOME Shell's public Introspect interface is read-only.
        return False, ""
    target = os.path.basename(path_or_cmd)
    if target.lower().endswith(".desktop"):
        from .desktop import desktop_exec_name
        target = desktop_exec_name(path_or_cmd) or target
    if not target:
        return False, ""
    try:
        ok = bool(_bridge_iface().ActivateWindow(target))
        if ok:
            return True, f"已呼出窗口: {os.path.splitext(target)[0]}"
    except Exception:
        pass
    return False, ""
