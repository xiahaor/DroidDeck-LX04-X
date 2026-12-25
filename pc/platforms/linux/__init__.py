from __future__ import annotations

from typing import Dict, List, Tuple

from . import audio, autostart, desktop, icons, instance, media, monitor, notifications
from . import input_events, input_wayland, input_x11
from . import windows_wayland, windows_x11
from .session import session_type
import os
import shutil

# ---------------------------------------------------------------------------
# audio
# ---------------------------------------------------------------------------
get_system_volume = audio.get_system_volume
set_system_volume = audio.set_system_volume
toggle_system_mute = audio.toggle_system_mute

# ---------------------------------------------------------------------------
# input
# ---------------------------------------------------------------------------
_MEDIA_KEY_NAMES = {
    "play_pause": "media_play_pause",
    "next": "media_next",
    "prev": "media_prev",
    "stop": "media_stop",
    "mute": "vol_mute",
    "vol_up": "vol_up",
    "vol_down": "vol_down",
}


def press_hotkey(combo: str) -> None:
    if session_type() == "wayland":
        try:
            input_wayland.press_hotkey(combo)
            return
        except Exception:
            pass
    try:
        input_x11.press_hotkey(combo)
    except Exception:
        if session_type() != "wayland":
            raise
        input_wayland.press_hotkey(combo)


def press_media_key(cmd: str) -> Tuple[bool, str]:
    cmd = (cmd or "").strip().lower()
    if cmd not in ("play_pause", "next", "prev", "stop", "mute", "vol_up", "vol_down"):
        return False, f"未知媒体指令: {cmd}"
    if cmd == "mute":
        ok, muted = toggle_system_mute()
        return (True, "已静音" if muted else "已取消静音") if ok else (False, "无法控制系统静音")
    if cmd in ("vol_up", "vol_down"):
        cur, _ = get_system_volume()
        nxt = max(0, min(100, cur + (5 if cmd == "vol_up" else -5)))
        ok, actual = set_system_volume(nxt)
        return (True, f"音量 {actual}%") if ok else (False, "无法控制系统音量")
    ok, msg = media.mpris_control_sync(cmd)
    if ok:
        return True, f"已执行媒体控制: {cmd}"
    try:
        press_hotkey(_MEDIA_KEY_NAMES[cmd])
        return True, f"已执行媒体控制: {cmd}"
    except Exception:
        return False, "没有可用的媒体播放器（MPRIS 未发现，媒体键也不可用）"


# ---------------------------------------------------------------------------
# media session
# ---------------------------------------------------------------------------
async def media_poll():
    return await media.media_poll()


async def media_control(cmd: str) -> Tuple[bool, str]:
    return await media.media_control(cmd)


# ---------------------------------------------------------------------------
# windows / apps
# ---------------------------------------------------------------------------
def get_foreground_app() -> Tuple[str, str]:
    return windows_wayland.get_foreground_app()


def get_click_seq() -> int:
    return input_events.get_click_seq()


def is_click_inside_foreground_window() -> bool:
    return windows_wayland.is_click_inside_foreground_window()


def has_click_device() -> bool:
    return input_events.has_click_device()


def list_running_gui_apps() -> List[Dict[str, str]]:
    return windows_wayland.list_running_gui_apps()


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    return windows_wayland.focus_running_app(path_or_cmd)


list_installed_apps = desktop.list_installed_apps
launch_path = desktop.launch_path
default_task_action = desktop.default_task_action


# ---------------------------------------------------------------------------
# icons / autostart / monitor / instance
# ---------------------------------------------------------------------------
extract_icon_from_path = icons.extract_icon_from_path
pick_file_dialog = icons.pick_file_dialog
is_autostart_enabled = autostart.is_autostart_enabled
set_autostart = autostart.set_autostart
gpu_percent = monitor.gpu_percent
disk_root = monitor.disk_root
acquire_single_instance = instance.acquire_single_instance


# ---------------------------------------------------------------------------
# system actions
# ---------------------------------------------------------------------------
def lock_screen() -> None:
    desktop.lock_screen()
    # if loginctl/xdg-screensaver did not handle it, fall back to the lock hotkey
    # (best effort; may be a no-op on some desktops)
    try:
        import shutil
        if not (shutil.which("loginctl") or shutil.which("xdg-screensaver")):
            press_hotkey("win+l")
    except Exception:
        pass


def sleep_system() -> None:
    desktop.sleep_system()


def show_desktop() -> None:
    press_hotkey("win+d")


def create_notification_source():
    return notifications.NotificationSource()


def capabilities() -> Dict[str, object]:
    session = session_type()
    has_bus = bool(os.environ.get("DBUS_SESSION_BUS_ADDRESS")) or os.path.exists(f"/run/user/{os.getuid()}/bus")
    has_audio = bool(shutil.which("wpctl") or shutil.which("pactl"))
    if session == "headless":
        return {
            "session": "headless",
            "input": False,
            "windows": False,
            "focus": False,
            "window_backend": "none",
            "media": False,
            "notifications": False,
            "audio": has_audio,
            "tray": False,
        }
    if session == "wayland":
        uinput_ok = os.access("/dev/uinput", os.W_OK)
        win_caps = windows_wayland.capabilities()
        return {
            "session": "wayland",
            "input": bool(uinput_ok),
            "windows": bool(win_caps["windows"]),
            "focus": bool(win_caps["focus"]),
            "window_backend": win_caps["window_backend"],
            "media": has_bus,
            "notifications": has_bus,
            "audio": has_audio,
            "tray": True,
        }
    return {
        "session": "x11",
        "input": True,
        "windows": True,
        "focus": True,
        "window_backend": "x11",
        "media": has_bus,
        "notifications": has_bus,
        "audio": has_audio,
        "tray": True,
    }


def init() -> bool:
    if session_type() == "headless":
        return False
    return windows_wayland.init()


def shutdown() -> None:
    windows_wayland.shutdown()
    input_wayland.close()
    try:
        input_events.stop()
    except Exception:
        pass
