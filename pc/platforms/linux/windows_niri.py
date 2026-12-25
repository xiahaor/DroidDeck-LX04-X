from __future__ import annotations

import json
import os
import shutil
import subprocess
from typing import Any, Dict, List, Optional, Tuple

import psutil

_SKIP = {
    "droiddeck", "lx04deck", "waybar", "rofi", "wofi", "fuzzel",
    "mako", "dunst", "swaync",
}


def available() -> bool:
    return bool(os.environ.get("NIRI_SOCKET")) and bool(shutil.which("niri"))


def _niri_json(args: List[str]) -> Any:
    try:
        p = subprocess.run(["niri", "msg", "-j", *args], capture_output=True, text=True, timeout=3)
        if p.returncode == 0 and (p.stdout or "").strip():
            return json.loads(p.stdout)
    except Exception:
        pass
    return None


def _proc_info(pid: int) -> Tuple[str, str]:
    try:
        proc = psutil.Process(pid)
        return proc.name() or "", proc.exe() or ""
    except Exception:
        return "", ""


def _win_label(win: Dict[str, Any]) -> Tuple[str, str]:
    pid = int(win.get("pid") or 0)
    name, exe = _proc_info(pid) if pid else ("", "")
    app_id = str(win.get("app_id") or "").strip()
    name = name or app_id
    exe = exe or app_id or name
    return name, exe


def get_foreground_app() -> Tuple[str, str]:
    win = _niri_json(["focused-window"])
    if not isinstance(win, dict) or not win:
        return "", ""
    name, _exe = _win_label(win)
    return name, str(win.get("title") or "")


def list_running_gui_apps() -> List[Dict[str, str]]:
    windows = _niri_json(["windows"])
    if not isinstance(windows, list):
        return []
    seen = set()
    results: List[Dict[str, str]] = []
    for win in windows:
        if not isinstance(win, dict):
            continue
        name, exe = _win_label(win)
        if not name:
            continue
        low = name.lower()
        if low in seen or low in _SKIP:
            continue
        seen.add(low)
        results.append({"name": name, "display": name, "exe": exe})
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    windows = _niri_json(["windows"])
    if not isinstance(windows, list):
        return False, ""
    target = os.path.basename(path_or_cmd)
    if target.lower().endswith(".desktop"):
        from .desktop import desktop_exec_name
        target = desktop_exec_name(path_or_cmd) or os.path.splitext(target)[0]
    target_low = target.lower()
    stem = os.path.splitext(target_low)[0]
    for win in windows:
        if not isinstance(win, dict):
            continue
        name, _exe = _win_label(win)
        name_low = name.lower()
        app_low = str(win.get("app_id") or "").lower()
        if (
            (target_low and (name_low == target_low or app_low == target_low))
            or (stem and (os.path.splitext(name_low)[0] == stem or os.path.splitext(app_low)[0] == stem))
        ):
            wid = win.get("id")
            if wid is None:
                continue
            try:
                p = subprocess.run(
                    ["niri", "msg", "action", "focus-window", "--id", str(wid)],
                    capture_output=True, text=True, timeout=3,
                )
                if p.returncode == 0:
                    return True, f"已呼出窗口: {name or app_low}"
            except Exception:
                pass
    return False, ""
