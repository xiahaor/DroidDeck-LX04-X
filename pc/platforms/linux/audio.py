from __future__ import annotations

import re
import shutil
from typing import Tuple

from platforms.common import run


def _wpctl_get():
    rc, out = run(["wpctl", "get-volume", "@DEFAULT_AUDIO_SINK@"])
    if rc != 0 or not out:
        return None, False
    try:
        parts = out.split()
        level = int(round(float(parts[1]) * 100))
        return max(0, min(100, level)), "[MUTED]" in out
    except Exception:
        return None, False


def _pactl_get():
    rc, out = run(["pactl", "get-sink-volume", "@DEFAULT_SINK@"])
    if rc != 0 or not out:
        return None, False
    m = re.search(r"(\d+)%", out)
    if not m:
        return None, False
    _, mout = run(["pactl", "get-sink-mute", "@DEFAULT_SINK@"])
    return max(0, min(100, int(m.group(1)))), "yes" in (mout or "").lower()


def get_system_volume() -> Tuple[int, bool]:
    level, muted = _wpctl_get()
    if level is not None:
        return level, muted
    level, muted = _pactl_get()
    if level is not None:
        return level, muted
    return 50, False


def set_system_volume(level: int) -> Tuple[bool, int]:
    clamped = max(0, min(100, int(level)))
    if shutil.which("wpctl"):
        rc, _ = run(["wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", f"{clamped}%"])
        if rc == 0:
            if clamped > 0:
                run(["wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "0"])
            return True, clamped
    if shutil.which("pactl"):
        rc, _ = run(["pactl", "set-sink-volume", "@DEFAULT_SINK@", f"{clamped}%"])
        if rc == 0:
            if clamped > 0:
                run(["pactl", "set-sink-mute", "@DEFAULT_SINK@", "0"])
            return True, clamped
    return False, clamped


def toggle_system_mute() -> Tuple[bool, bool]:
    if shutil.which("wpctl"):
        rc, _ = run(["wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "toggle"])
        if rc == 0:
            _, muted = _wpctl_get()
            return True, muted
    if shutil.which("pactl"):
        rc, _ = run(["pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle"])
        if rc == 0:
            _, muted = _pactl_get()
            return True, muted
    return False, False
