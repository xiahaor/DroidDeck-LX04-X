from __future__ import annotations

import os
import subprocess
import webbrowser
from typing import Dict, Tuple

from platforms import backend

# Backwards-compatible re-exports used by server.py / monitor.py
get_system_volume = backend.get_system_volume
set_system_volume = backend.set_system_volume
toggle_system_mute = backend.toggle_system_mute
press_hotkey = backend.press_hotkey


def execute_action(action: Dict[str, str]) -> Tuple[bool, str]:
    kind = (action.get("kind") or "").strip().lower()
    value = (action.get("value") or "").strip()

    try:
        if kind == "hotkey":
            if not value:
                return False, "快捷键为空"
            backend.press_hotkey(value)
            return True, f"已发送快捷键: {value}"

        if kind == "media":
            low_v = value.lower()
            if low_v not in ("play_pause", "next", "prev", "stop", "mute", "vol_up", "vol_down"):
                return False, f"未知媒体指令: {value}"
            return backend.press_media_key(low_v)

        if kind == "launch":
            if not value:
                return False, "程序路径为空"
            clean_path = value.strip().strip('"')
            label_name = os.path.splitext(os.path.basename(clean_path))[0] or value
            focused, fmsg = backend.focus_running_app(clean_path)
            if focused:
                return True, fmsg or f"已呼出窗口: {label_name}"
            backend.launch_path(clean_path, label_name)
            return True, f"已启动: {label_name}"

        if kind == "open_url":
            if not value:
                return False, "网址为空"
            if not value.startswith(("http://", "https://")):
                value = "https://" + value
            webbrowser.open(value)
            return True, f"已打开网址: {value}"

        if kind == "shell":
            if not value:
                return False, "命令为空"
            subprocess.Popen(
                value,
                shell=True,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            return True, f"已执行命令: {value}"

        if kind == "system":
            if value == "lock":
                backend.lock_screen()
                return True, "已锁定电脑"
            if value == "show_desktop":
                backend.show_desktop()
                return True, "已切换显示桌面"
            if value == "sleep":
                backend.sleep_system()
                return True, "已进入睡眠"
            return False, f"未知系统操作: {value}"

        return False, f"未知动作类型: {kind}"
    except Exception as e:
        return False, f"执行失败: {e}"
