from __future__ import annotations

import os
import threading
from typing import Dict, List, Optional, Tuple

import psutil

from .desktop import desktop_exec_name

_X_LOCK = threading.Lock()
_X_DISPLAY = None


def _get_display():
    global _X_DISPLAY
    if _X_DISPLAY is None:
        from Xlib import display
        _X_DISPLAY = display.Display()
    return _X_DISPLAY


def _reset_display() -> None:
    global _X_DISPLAY
    if _X_DISPLAY is not None:
        try:
            _X_DISPLAY.close()
        except Exception:
            pass
        _X_DISPLAY = None


def get_foreground_app() -> Tuple[str, str]:
    with _X_LOCK:
        try:
            from Xlib import X

            d = _get_display()
            root = d.screen().root
            atom = d.intern_atom
            prop = root.get_full_property(atom("_NET_ACTIVE_WINDOW"), X.AnyPropertyType)
            if not prop or not prop.value:
                return "", ""
            wid = int(prop.value[0])
            if not wid:
                return "", ""
            win = d.create_resource_object("window", wid)
            pid_prop = win.get_full_property(atom("_NET_WM_PID"), X.AnyPropertyType)
            name = ""
            if pid_prop and pid_prop.value:
                try:
                    name = psutil.Process(int(pid_prop.value[0])).name() or ""
                except Exception:
                    name = ""
            title_prop = win.get_full_property(atom("_NET_WM_NAME"), atom("UTF8_STRING"))
            if not title_prop:
                title_prop = win.get_full_property(atom("WM_NAME"), X.AnyPropertyType)
            title = ""
            if title_prop and title_prop.value:
                raw = title_prop.value
                title = raw.decode("utf-8", "ignore") if isinstance(raw, (bytes, bytearray)) else str(raw)
            return name, title
        except Exception:
            _reset_display()
            return "", ""


_SKIP = {
    "droiddeck", "lx04deck", "plasmashell", "kwin_wayland", "kwin_x11",
    "systemd", "kded6", "kglobalaccel6", "ksmserver", "kaccess",
}


def _x11_windows() -> Optional[List[Dict[str, str]]]:
    with _X_LOCK:
        try:
            from Xlib import X
            d = _get_display()
        except Exception:
            _reset_display()
            return None
        seen = set()
        results: List[Dict[str, str]] = []
        try:
            root = d.screen().root
            atom = d.intern_atom
            clients = root.get_full_property(atom("_NET_CLIENT_LIST"), X.AnyPropertyType)
            if not clients:
                return []
            for wid in clients.value:
                try:
                    win = d.create_resource_object("window", wid)
                    pid_prop = win.get_full_property(atom("_NET_WM_PID"), X.AnyPropertyType)
                    if not pid_prop or not pid_prop.value:
                        continue
                    pid = int(pid_prop.value[0])
                    proc = psutil.Process(pid)
                    name = proc.name() or ""
                    exe = proc.exe() or ""
                    if not name or not exe:
                        continue
                    low = name.lower()
                    if low in seen or low in _SKIP:
                        continue
                    seen.add(low)
                    display_name = name[:-4] if low.endswith(".exe") else name
                    results.append({"name": name, "display": display_name, "exe": exe})
                except Exception:
                    continue
        except Exception:
            _reset_display()
            return None
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def list_running_gui_apps() -> List[Dict[str, str]]:
    apps = _x11_windows()
    return apps if apps is not None else []


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    exe_name = ""
    if path_or_cmd.lower().endswith(".desktop"):
        exe_name = desktop_exec_name(path_or_cmd)
    if not exe_name:
        exe_name = os.path.basename(path_or_cmd)
    if not exe_name:
        return False, ""
    stem = os.path.splitext(exe_name)[0].lower()
    pids = set()
    for proc in psutil.process_iter(["pid", "name"]):
        try:
            pname = (proc.info.get("name") or "").lower()
            if pname == exe_name.lower() or os.path.splitext(pname)[0] == stem:
                pids.add(int(proc.info["pid"]))
        except Exception:
            continue
    if not pids:
        return False, ""
    with _X_LOCK:
        try:
            from Xlib import X, protocol
            d = _get_display()
            root = d.screen().root
            atom = d.intern_atom
            clients = root.get_full_property(atom("_NET_CLIENT_LIST"), X.AnyPropertyType)
            if not clients:
                return False, ""
            for wid in clients.value:
                win = d.create_resource_object("window", wid)
                pid_prop = win.get_full_property(atom("_NET_WM_PID"), X.AnyPropertyType)
                if not pid_prop or not pid_prop.value or int(pid_prop.value[0]) not in pids:
                    continue
                ev = protocol.event.ClientMessage(
                    window=win,
                    client_type=atom("_NET_ACTIVE_WINDOW"),
                    data=(32, [1, 0, 0, 0, 0]),
                )
                root.send_event(ev, event_mask=X.SubstructureRedirectMask | X.SubstructureNotifyMask)
                try:
                    win.configure(stack_mode=X.Above)
                except Exception:
                    pass
                d.flush()
                return True, f"已呼出窗口: {os.path.splitext(os.path.basename(path_or_cmd))[0]}"
        except Exception:
            _reset_display()
    return False, ""
