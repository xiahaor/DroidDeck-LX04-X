from __future__ import annotations

import json
import os
import shutil
import subprocess
from typing import Any, Dict, List, Optional, Tuple

import psutil


def _which(name: str) -> Optional[str]:
    return shutil.which(name)


def _sway_available() -> bool:
    return bool(os.environ.get("SWAYSOCK")) and bool(_which("swaymsg"))


def _hypr_available() -> bool:
    return bool(os.environ.get("HYPRLAND_INSTANCE_SIGNATURE")) and bool(_which("hyprctl"))


def available() -> bool:
    return _sway_available() or _hypr_available()


def backend_name() -> str:
    if _sway_available():
        return "sway"
    if _hypr_available():
        return "hyprland"
    return ""


def _proc_info(pid: int) -> Tuple[str, str]:
    try:
        p = psutil.Process(pid)
        return p.name() or "", p.exe() or ""
    except Exception:
        return "", ""


# ---------------------------------------------------------------------------
# Sway
# ---------------------------------------------------------------------------
def _sway_tree() -> Optional[Dict[str, Any]]:
    try:
        p = subprocess.run(["swaymsg", "-t", "get_tree", "-r"], capture_output=True, text=True, timeout=3)
        if p.returncode == 0:
            return json.loads(p.stdout or "{}")
    except Exception:
        pass
    return None


def _sway_walk(node: Any):
    if not isinstance(node, dict):
        return
    yield node
    for child in (node.get("nodes") or []) + (node.get("floating_nodes") or []):
        yield from _sway_walk(child)


def _sway_active(tree: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    for node in _sway_walk(tree):
        if node.get("focused") and (node.get("app_id") or node.get("pid")):
            return node
    return None


def _sway_get_foreground() -> Tuple[str, str]:
    tree = _sway_tree()
    if not tree:
        return "", ""
    node = _sway_active(tree)
    if not node:
        return "", ""
    pid = int(node.get("pid") or 0)
    name, _exe = _proc_info(pid) if pid else ("", "")
    name = name or str(node.get("app_id") or "")
    return name, str(node.get("name") or "")


_SKIP = {
    "droiddeck", "lx04deck", "plasmashell", "kwin_wayland", "kwin_x11",
    "systemd", "sway", "swaybar", "swaybg", "waybar", "hyprland", "hyprpaper",
    "rofi", "wofi", "dunst", "mako",
}


def _name_matches(name: str, app_id: str, target: str, stem: str) -> bool:
    name_low = (name or "").lower()
    app_low = (app_id or "").lower()
    target_low = (target or "").lower()
    if target_low and (name_low == target_low or app_low == target_low):
        return True
    if stem and (os.path.splitext(name_low)[0] == stem or os.path.splitext(app_low)[0] == stem):
        return True
    return False


def _sway_list_apps() -> List[Dict[str, str]]:
    tree = _sway_tree()
    if not tree:
        return []
    seen = set()
    results: List[Dict[str, str]] = []
    for node in _sway_walk(tree):
        if not (node.get("app_id") or node.get("window")):
            continue
        try:
            pid = int(node.get("pid") or 0)
            name, exe = _proc_info(pid) if pid else ("", "")
            name = name or str(node.get("app_id") or "")
            exe = exe or name
            if not name:
                continue
            low = name.lower()
            if low in seen or low in _SKIP:
                continue
            seen.add(low)
            results.append({"name": name, "display": name, "exe": exe})
        except Exception:
            continue
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def _sway_focus(path_or_cmd: str) -> Tuple[bool, str]:
    tree = _sway_tree()
    if not tree:
        return False, ""
    target = os.path.basename(path_or_cmd)
    if target.lower().endswith(".desktop"):
        from .desktop import desktop_exec_name
        target = desktop_exec_name(path_or_cmd) or os.path.splitext(target)[0]
    stem = os.path.splitext(target)[0].lower()
    for node in _sway_walk(tree):
        if not (node.get("app_id") or node.get("pid")):
            continue
        pid = int(node.get("pid") or 0)
        name, _exe = _proc_info(pid) if pid else ("", "")
        if _name_matches(name, str(node.get("app_id") or ""), target, stem):
            try:
                p = subprocess.run(["swaymsg", "-q", f"[con_id={node.get('id')}] focus"], capture_output=True, text=True, timeout=3)
                if p.returncode == 0:
                    return True, f"已呼出窗口: {stem or name}"
            except Exception:
                pass
    return False, ""


# ---------------------------------------------------------------------------
# Hyprland
# ---------------------------------------------------------------------------
def _hypr_json(args: List[str]) -> Any:
    try:
        p = subprocess.run(["hyprctl", *args], capture_output=True, text=True, timeout=3)
        if p.returncode == 0:
            return json.loads(p.stdout or "{}")
    except Exception:
        pass
    return None


def _hypr_get_foreground() -> Tuple[str, str]:
    info = _hypr_json(["activewindow", "-j"])
    if not isinstance(info, dict) or not info:
        return "", ""
    pid = int(info.get("pid") or 0)
    name, _exe = _proc_info(pid) if pid else ("", "")
    name = name or str(info.get("class") or "")
    return name, str(info.get("title") or "")


def _hypr_list_apps() -> List[Dict[str, str]]:
    clients = _hypr_json(["clients", "-j"])
    if not isinstance(clients, list):
        return []
    seen = set()
    results: List[Dict[str, str]] = []
    for c in clients:
        try:
            pid = int(c.get("pid") or 0)
            name, exe = _proc_info(pid) if pid else ("", "")
            name = name or str(c.get("class") or "")
            exe = exe or name
            if not name:
                continue
            low = name.lower()
            if low in seen or low in _SKIP:
                continue
            seen.add(low)
            results.append({"name": name, "display": name, "exe": exe})
        except Exception:
            continue
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def _hypr_focus(path_or_cmd: str) -> Tuple[bool, str]:
    clients = _hypr_json(["clients", "-j"])
    if not isinstance(clients, list):
        return False, ""
    target = os.path.basename(path_or_cmd)
    if target.lower().endswith(".desktop"):
        from .desktop import desktop_exec_name
        target = desktop_exec_name(path_or_cmd) or os.path.splitext(target)[0]
    stem = os.path.splitext(target)[0].lower()
    for c in clients:
        try:
            pid = int(c.get("pid") or 0)
            name, _exe = _proc_info(pid) if pid else ("", "")
            cls = str(c.get("class") or "")
            if _name_matches(name, cls, target, stem):
                addr = c.get("address")
                if not addr:
                    continue
                p = subprocess.run(["hyprctl", "dispatch", "focuswindow", f"address:{addr}"], capture_output=True, text=True, timeout=3)
                if p.returncode == 0:
                    return True, f"已呼出窗口: {name or cls}"
        except Exception:
            continue
    return False, ""


# ---------------------------------------------------------------------------
# Unified wlroots-compositor facade
# ---------------------------------------------------------------------------
def get_foreground_app() -> Tuple[str, str]:
    if _sway_available():
        return _sway_get_foreground()
    if _hypr_available():
        return _hypr_get_foreground()
    return "", ""


def list_running_gui_apps() -> List[Dict[str, str]]:
    if _sway_available():
        return _sway_list_apps()
    if _hypr_available():
        return _hypr_list_apps()
    return []


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    if _sway_available():
        return _sway_focus(path_or_cmd)
    if _hypr_available():
        return _hypr_focus(path_or_cmd)
    return False, ""
