from __future__ import annotations

import os
import subprocess
from typing import Optional


def session_type() -> str:
    """Return "wayland", "x11" or "headless" for the running session."""
    if os.environ.get("XDG_SESSION_TYPE", "").lower() == "wayland" or os.environ.get("WAYLAND_DISPLAY"):
        return "wayland"
    if os.environ.get("DISPLAY"):
        return "x11"
    return "headless"


def kwin_running() -> bool:
    """Check whether KWin (KDE Plasma) owns the session bus name."""
    try:
        out = subprocess.run(
            ["gdbus", "call", "--session", "--dest", "org.freedesktop.DBus",
             "--object-path", "/org/freedesktop/DBus", "--method",
             "org.freedesktop.DBus.NameHasOwner", "org.kde.KWin"],
            capture_output=True, text=True, timeout=2,
        )
        return "(true,)" in (out.stdout or "")
    except Exception:
        return False
