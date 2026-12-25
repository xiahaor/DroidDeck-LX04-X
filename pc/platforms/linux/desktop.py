from __future__ import annotations

import os
import shlex
import shutil
import subprocess
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from platforms.common import run


def desktop_exec_tokens(exec_line: str) -> List[str]:
    """Split Exec= honoring quotes, drop %f-like field codes and env wrappers."""
    try:
        parts = shlex.split(exec_line)
    except Exception:
        parts = exec_line.split()
    parts = [p for p in parts if not (p.startswith("%") and len(p) == 2)]
    while parts and parts[0] == "env":
        parts = parts[1:]
        while parts and "=" in parts[0] and not parts[0].startswith("/"):
            parts = parts[1:]
    return parts


def desktop_exec_name(path: str) -> str:
    try:
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                if line.startswith("Exec="):
                    tokens = desktop_exec_tokens(line.split("=", 1)[1].strip())
                    if not tokens:
                        return ""
                    exe = tokens[0]
                    if os.path.basename(exe) == "flatpak":
                        return ""
                    return os.path.basename(exe)
    except Exception:
        pass
    return ""


def _desktop_entry_info(path: Path) -> Optional[Dict[str, str]]:
    try:
        name = ""
        exec_line = ""
        entry_type = ""
        no_display = False
        hidden = False
        in_main = False
        with path.open("r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                s = line.strip()
                if s.startswith("[") and s.endswith("]"):
                    in_main = (s == "[Desktop Entry]")
                    continue
                if not in_main:
                    continue
                if s.startswith("Name=") and not name:
                    name = s.split("=", 1)[1].strip()
                elif s.startswith("Exec=") and not exec_line:
                    exec_line = s.split("=", 1)[1].strip()
                elif s.startswith("Type=") and not entry_type:
                    entry_type = s.split("=", 1)[1].strip()
                elif s.startswith("NoDisplay="):
                    no_display = s.split("=", 1)[1].strip().lower() == "true"
                elif s.startswith("Hidden="):
                    hidden = s.split("=", 1)[1].strip().lower() == "true"
        if no_display or hidden:
            return None
        if entry_type and entry_type != "Application":
            return None
        if not name:
            name = path.stem
        if not exec_line:
            return None
        return {"display": name, "path": str(path), "exec": exec_line}
    except Exception:
        return None


def list_installed_apps() -> List[Dict[str, str]]:
    roots = [
        ("桌面", Path.home() / "Desktop"),
        ("桌面", Path.home() / "桌面"),
        ("开始菜单", Path.home() / ".local" / "share" / "applications"),
        ("所有程序", Path("/usr/share/applications")),
        ("Flatpak", Path("/var/lib/flatpak/exports/share/applications")),
        ("Flatpak", Path.home() / ".local" / "share" / "flatpak" / "exports" / "share" / "applications"),
    ]
    bad_words = ("uninstall", "卸载", "readme", "help", "帮助", "manual", "文档", "更新", "update", "setup", "repair", "修复")
    seen = set()
    items: List[Dict[str, str]] = []
    for src_label, root in roots:
        if not root or not root.exists():
            continue
        try:
            for p in root.rglob("*.desktop"):
                try:
                    info = _desktop_entry_info(p)
                    if not info:
                        continue
                    low = info["display"].lower()
                    if not p.stem.strip() or low in seen:
                        continue
                    if any(w in low for w in bad_words):
                        continue
                    seen.add(low)
                    items.append({"display": info["display"], "path": str(p), "source": src_label})
                except Exception:
                    continue
        except Exception:
            continue
    items.sort(key=lambda x: (0 if "桌面" in x["source"] else 1, x["display"].lower()))
    return items[:250]


_COMMAND_ALTS = {
    "plasma-systemmonitor": ["plasma-systemmonitor", "gnome-system-monitor", "ksysguard", "qps"],
    "gnome-system-monitor": ["gnome-system-monitor", "plasma-systemmonitor", "ksysguard", "qps"],
    "xterm": ["xterm", "konsole", "gnome-terminal", "kitty", "alacritty"],
    "konsole": ["konsole", "xterm", "gnome-terminal", "kitty", "alacritty"],
    "gnome-terminal": ["gnome-terminal", "konsole", "xterm", "kitty", "alacritty"],
}


def _resolve_linux_command(name: str) -> str:
    for cand in _COMMAND_ALTS.get(name, [name]):
        if shutil.which(cand):
            return cand
    return name


def launch_path(clean_path: str, label_name: str) -> None:
    if clean_path.lower().endswith(".desktop") and os.path.exists(clean_path):
        if shutil.which("gio"):
            subprocess.Popen(["gio", "launch", clean_path])
            return
        info = _desktop_entry_info(Path(clean_path))
        tokens = desktop_exec_tokens(info["exec"]) if info else []
        if tokens:
            subprocess.Popen(tokens)
            return
        raise FileNotFoundError(f"无法启动 desktop 文件: {clean_path}")
    if os.path.isdir(clean_path):
        subprocess.Popen(["xdg-open", clean_path])
    elif os.path.exists(clean_path):
        if os.access(clean_path, os.X_OK):
            subprocess.Popen([clean_path])
        else:
            subprocess.Popen(["xdg-open", clean_path])
    elif "/" not in clean_path:
        subprocess.Popen([_resolve_linux_command(clean_path)])
    else:
        tokens = shlex.split(clean_path)
        if not tokens:
            return
        subprocess.Popen(tokens)


def lock_screen() -> None:
    if shutil.which("loginctl"):
        rc, _ = run(["loginctl", "lock-session"])
        if rc == 0:
            return
    # fallback handled by caller (hotkey) — try xdg-screensaver
    if shutil.which("xdg-screensaver"):
        run(["xdg-screensaver", "lock"])
        return


def sleep_system() -> None:
    if shutil.which("systemctl"):
        rc, _ = run(["systemctl", "suspend"])
        if rc == 0:
            return
    if shutil.which("loginctl"):
        run(["loginctl", "suspend"])


def default_task_action() -> Tuple[str, Dict[str, str]]:
    return "系统监视器", {"kind": "launch", "value": "plasma-systemmonitor"}
