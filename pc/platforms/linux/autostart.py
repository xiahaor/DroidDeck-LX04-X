from __future__ import annotations

import os
import sys
from pathlib import Path
from typing import Tuple


def _desktop_path() -> Path:
    return Path(os.path.expanduser("~")) / ".config" / "autostart" / "droiddeck.desktop"


def _startup_command() -> str:
    if getattr(sys, "frozen", False):
        return f'"{Path(sys.executable).resolve()}" --no-browser'
    pc_dir = Path(__file__).resolve().parents[2]
    main_py = pc_dir / "main.py"
    # Keep the venv interpreter path (do not resolve symlinks).
    return f'"{sys.executable}" "{main_py}" --no-browser'


def is_autostart_enabled() -> bool:
    return _desktop_path().exists()


def set_autostart(enabled: bool) -> Tuple[bool, str]:
    path = _desktop_path()
    try:
        if enabled:
            path.parent.mkdir(parents=True, exist_ok=True)
            content = (
                "[Desktop Entry]\n"
                "Type=Application\n"
                "Name=DroidDeck\n"
                "Comment=DroidDeck LX04 控制台\n"
                f"Exec={_startup_command()}\n"
                "Terminal=false\n"
                "X-GNOME-Autostart-enabled=true\n"
            )
            path.write_text(content, encoding="utf-8")
            return True, "已开启 Linux 桌面自启（~/.config/autostart/droiddeck.desktop）"
        if path.exists():
            path.unlink()
        return True, "已关闭开机自启"
    except Exception as e:
        return False, f"设置开机自启失败: {e}"
