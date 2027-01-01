from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes as wintypes
import hashlib
import io
import os
import shutil
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import psutil

from .common import icons_dir

# =====================================================================
# Input / hotkeys
# =====================================================================
user32 = ctypes.windll.user32
user32.GetForegroundWindow.argtypes = []
user32.GetForegroundWindow.restype = wintypes.HWND
user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
user32.GetWindowThreadProcessId.restype = wintypes.DWORD
user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
user32.GetWindowTextLengthW.restype = ctypes.c_int
user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
user32.GetWindowTextW.restype = ctypes.c_int

INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_EXTENDEDKEY = 0x0001
ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", ctypes.c_ushort),
        ("wScan", ctypes.c_ushort),
        ("dwFlags", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("dwExtraInfo", ULONG_PTR),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", ctypes.c_long),
        ("dy", ctypes.c_long),
        ("mouseData", ctypes.c_ulong),
        ("dwFlags", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("dwExtraInfo", ULONG_PTR),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", ctypes.c_ulong),
        ("wParamL", ctypes.c_ushort),
        ("wParamH", ctypes.c_ushort),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [("ki", KEYBDINPUT), ("mi", MOUSEINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", ctypes.c_ulong), ("union", _INPUT_UNION)]


VK_MAP: Dict[str, int] = {
    "ctrl": 0x11, "control": 0x11, "shift": 0x10, "alt": 0x12, "win": 0x5B, "meta": 0x5B,
    "enter": 0x0D, "return": 0x0D, "esc": 0x1B, "escape": 0x1B, "space": 0x20, "tab": 0x09,
    "backspace": 0x08, "delete": 0x2E, "del": 0x2E, "insert": 0x2D, "home": 0x24, "end": 0x23,
    "pageup": 0x21, "pagedown": 0x22, "up": 0x26, "down": 0x28, "left": 0x25, "right": 0x27,
    "printscreen": 0x2C, "prtsc": 0x2C,
    "media_next": 0xB0, "media_prev": 0xB1, "media_stop": 0xB2, "media_play_pause": 0xB3,
    "vol_mute": 0xAD, "vol_down": 0xAE, "vol_up": 0xAF,
}
for i in range(1, 13):
    VK_MAP[f"f{i}"] = 0x6F + i
for c in "abcdefghijklmnopqrstuvwxyz":
    VK_MAP[c] = ord(c.upper())
for d in "0123456789":
    VK_MAP[d] = ord(d)

EXTENDED_VKS = {
    0x5B, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E,
    0xAD, 0xAE, 0xAF, 0xB0, 0xB1, 0xB2, 0xB3,
}

MEDIA_ALIASES = {
    "play_pause": "media_play_pause",
    "next": "media_next",
    "prev": "media_prev",
    "stop": "media_stop",
    "mute": "vol_mute",
    "vol_up": "vol_up",
    "vol_down": "vol_down",
}


def _send_vk(vk: int, key_up: bool = False) -> None:
    flags = KEYEVENTF_KEYUP if key_up else 0
    if vk in EXTENDED_VKS:
        flags |= KEYEVENTF_EXTENDEDKEY
    inp = INPUT(
        type=INPUT_KEYBOARD,
        union=_INPUT_UNION(ki=KEYBDINPUT(wVk=vk, wScan=0, dwFlags=flags, time=0, dwExtraInfo=0)),
    )
    user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))


def press_hotkey(combo: str) -> None:
    parts = [p.strip().lower() for p in combo.split("+") if p.strip()]
    vks: List[int] = []
    for p in parts:
        vk = VK_MAP.get(p)
        if vk is None:
            raise ValueError(f"不支持的按键名称: {p}")
        vks.append(vk)
    pressed: List[int] = []
    try:
        for vk in vks:
            _send_vk(vk, key_up=False)
            pressed.append(vk)
            time.sleep(0.015)
    finally:
        for vk in reversed(pressed):
            try:
                _send_vk(vk, key_up=True)
                time.sleep(0.01)
            except Exception:
                pass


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
    vk = MEDIA_ALIASES.get(cmd)
    if not vk:
        return False, f"未知媒体指令: {cmd}"
    press_hotkey(vk)
    return True, f"已执行媒体控制: {cmd}"


# =====================================================================
# Audio
# =====================================================================
_last_good_volume: int = 50
_last_good_muted: bool = False


def get_system_volume() -> Tuple[int, bool]:
    global _last_good_volume, _last_good_muted
    try:
        import comtypes
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        comtypes.CoInitialize()
        try:
            devices = AudioUtilities.GetSpeakers()
            if hasattr(devices, "EndpointVolume"):
                volume = devices.EndpointVolume
            else:
                interface = devices.Activate(IAudioEndpointVolume._iid_, comtypes.CLSCTX_ALL, None)
                volume = ctypes.cast(interface, ctypes.POINTER(IAudioEndpointVolume))
            level = max(0, min(100, int(round(volume.GetMasterVolumeLevelScalar() * 100))))
            muted = bool(volume.GetMute())
            _last_good_volume = level
            _last_good_muted = muted
            return level, muted
        finally:
            comtypes.CoUninitialize()
    except Exception:
        return _last_good_volume, _last_good_muted


def set_system_volume(level: int) -> Tuple[bool, int]:
    clamped = max(0, min(100, int(level)))
    try:
        import comtypes
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        comtypes.CoInitialize()
        try:
            devices = AudioUtilities.GetSpeakers()
            if hasattr(devices, "EndpointVolume"):
                volume = devices.EndpointVolume
            else:
                interface = devices.Activate(IAudioEndpointVolume._iid_, comtypes.CLSCTX_ALL, None)
                volume = ctypes.cast(interface, ctypes.POINTER(IAudioEndpointVolume))
            volume.SetMasterVolumeLevelScalar(clamped / 100.0, None)
            if clamped > 0 and volume.GetMute():
                volume.SetMute(0, None)
            return True, clamped
        finally:
            comtypes.CoUninitialize()
    except Exception:
        return False, clamped


def toggle_system_mute() -> Tuple[bool, bool]:
    try:
        import comtypes
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        comtypes.CoInitialize()
        try:
            devices = AudioUtilities.GetSpeakers()
            if hasattr(devices, "EndpointVolume"):
                volume = devices.EndpointVolume
            else:
                interface = devices.Activate(IAudioEndpointVolume._iid_, comtypes.CLSCTX_ALL, None)
                volume = ctypes.cast(interface, ctypes.POINTER(IAudioEndpointVolume))
            next_mute = 0 if volume.GetMute() else 1
            volume.SetMute(next_mute, None)
            return True, bool(next_mute)
        finally:
            comtypes.CoUninitialize()
    except Exception:
        return False, False


# =====================================================================
# Window management / launch
# =====================================================================
def _resolve_lnk_target(path: str) -> str:
    if not path.lower().endswith(".lnk") or not os.path.exists(path):
        return path
    try:
        import re
        raw = open(path, "rb").read()
        found: List[str] = []
        for m in re.findall(r"[A-Za-z]:\\[^\x00\r\n<>\"|?*]{2,240}\.exe", raw.decode("utf-16le", "ignore"), re.I):
            found.append(m)
        for m in re.findall(rb"[A-Za-z]:\\[^\x00\r\n<>\"|?*]{2,240}\.exe", raw, re.I):
            found.append(m.decode("mbcs", "ignore"))
        for cand in found:
            if os.path.exists(cand):
                return cand
        if found:
            return found[0]
    except Exception:
        pass
    return path


def _bring_hwnd_to_front(hwnd: int) -> None:
    SW_RESTORE = 9
    SW_SHOW = 5
    user32.IsIconic.argtypes = [wintypes.HWND]
    user32.IsIconic.restype = wintypes.BOOL
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.IsWindowVisible.restype = wintypes.BOOL
    user32.ShowWindowAsync.argtypes = [wintypes.HWND, ctypes.c_int]
    user32.ShowWindowAsync.restype = wintypes.BOOL
    user32.BringWindowToTop.argtypes = [wintypes.HWND]
    user32.BringWindowToTop.restype = wintypes.BOOL
    user32.SwitchToThisWindow.argtypes = [wintypes.HWND, wintypes.BOOL]
    user32.SwitchToThisWindow.restype = None
    user32.SetForegroundWindow.argtypes = [wintypes.HWND]
    user32.SetForegroundWindow.restype = wintypes.BOOL
    user32.GetForegroundWindow.argtypes = []
    user32.GetForegroundWindow.restype = wintypes.HWND
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.GetWindowThreadProcessId.restype = wintypes.DWORD
    user32.AttachThreadInput.argtypes = [wintypes.DWORD, wintypes.DWORD, wintypes.BOOL]
    user32.AttachThreadInput.restype = wintypes.BOOL

    if user32.IsIconic(hwnd) or not user32.IsWindowVisible(hwnd):
        user32.ShowWindowAsync(hwnd, SW_RESTORE)
        time.sleep(0.05)
    else:
        user32.ShowWindowAsync(hwnd, SW_SHOW)

    cur_tid = ctypes.windll.kernel32.GetCurrentThreadId()
    fg_hwnd = user32.GetForegroundWindow()
    fg_tid = user32.GetWindowThreadProcessId(fg_hwnd, None) if fg_hwnd else 0
    tgt_tid = user32.GetWindowThreadProcessId(hwnd, None)
    attached_fg = False
    attached_tgt = False
    try:
        if fg_tid and fg_tid != cur_tid:
            attached_fg = bool(user32.AttachThreadInput(cur_tid, fg_tid, True))
        if tgt_tid and tgt_tid != cur_tid and tgt_tid != fg_tid:
            attached_tgt = bool(user32.AttachThreadInput(cur_tid, tgt_tid, True))
        user32.BringWindowToTop(hwnd)
        user32.SetForegroundWindow(hwnd)
        user32.SwitchToThisWindow(hwnd, True)
    finally:
        if attached_tgt:
            user32.AttachThreadInput(cur_tid, tgt_tid, False)
        if attached_fg:
            user32.AttachThreadInput(cur_tid, fg_tid, False)


def _is_window_cloaked(hwnd: int) -> bool:
    try:
        dwmapi = ctypes.windll.dwmapi
        DWMWA_CLOAKED = 14
        cloaked = ctypes.c_int(0)
        dwmapi.DwmGetWindowAttribute.argtypes = [wintypes.HWND, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD]
        dwmapi.DwmGetWindowAttribute.restype = ctypes.c_long
        hr = dwmapi.DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, ctypes.byref(cloaked), ctypes.sizeof(cloaked))
        return hr == 0 and cloaked.value != 0
    except Exception:
        return False


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    try:
        import psutil
    except Exception:
        return False, ""
    resolved = _resolve_lnk_target(path_or_cmd)
    exe_name = os.path.basename(resolved).lower()
    if not exe_name:
        return False, ""
    candidates = {exe_name}
    if not exe_name.endswith(".exe"):
        candidates.add(exe_name + ".exe")
    stem_low = os.path.splitext(os.path.basename(path_or_cmd))[0].lower()
    is_wechat = any(k in exe_name or k in stem_low for k in ("wechat", "weixin", "微信"))
    is_qq = exe_name in ("qq.exe", "qqnt.exe", "qqscall.exe") or stem_low == "qq"
    if is_wechat:
        candidates.update({"wechat.exe", "weixin.exe"})
    if is_qq:
        candidates.update({"qq.exe", "qqnt.exe"})
    if "网易云" in stem_low:
        candidates.add("cloudmusic.exe")

    stem_prefix = stem_low if len(stem_low) >= 2 else ""
    pids = set()
    for proc in psutil.process_iter(["pid", "name"]):
        try:
            pname = (proc.info.get("name") or "").lower()
            if pname in candidates or (stem_prefix and pname.startswith(stem_prefix)):
                pids.add(int(proc.info["pid"]))
        except Exception:
            continue
    if not pids and not stem_prefix:
        return False, ""

    GW_OWNER = 4
    GWL_EXSTYLE = -20
    WS_EX_TOOLWINDOW = 0x00000080
    WS_EX_NOACTIVATE = 0x08000000
    noise_titles = {"default ime", "msctfime ui", "gdi+ window", "cicero ui wnd frame"}
    visible_wins = []
    hidden_wins = []

    WNDENUMPROC = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user32.EnumWindows.argtypes = [WNDENUMPROC, wintypes.LPARAM]
    user32.EnumWindows.restype = wintypes.BOOL
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.GetWindowThreadProcessId.restype = wintypes.DWORD
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.IsWindowVisible.restype = wintypes.BOOL
    user32.IsWindowEnabled.argtypes = [wintypes.HWND]
    user32.IsWindowEnabled.restype = wintypes.BOOL
    user32.IsIconic.argtypes = [wintypes.HWND]
    user32.IsIconic.restype = wintypes.BOOL
    user32.GetWindow.argtypes = [wintypes.HWND, wintypes.UINT]
    user32.GetWindow.restype = wintypes.HWND
    user32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
    user32.GetWindowLongW.restype = ctypes.c_long
    user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
    user32.GetWindowTextLengthW.restype = ctypes.c_int
    user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    user32.GetWindowRect.restype = wintypes.BOOL

    def _cb(hwnd, _lparam):
        pid = wintypes.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        pid_hit = pid.value in pids
        tlen = user32.GetWindowTextLengthW(hwnd)
        if tlen <= 0:
            return True
        buf = ctypes.create_unicode_buffer(tlen + 1)
        user32.GetWindowTextW(hwnd, buf, tlen + 1)
        title = buf.value.strip()
        low_title = title.lower()
        if not title or low_title in noise_titles:
            return True
        if not pid_hit and not (stem_prefix and stem_prefix in low_title):
            return True
        if not user32.IsWindowEnabled(hwnd):
            return True
        if user32.GetWindow(hwnd, GW_OWNER):
            return True
        ex_style = user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
        if ex_style & (WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE):
            return True
        is_vis = bool(user32.IsWindowVisible(hwnd))
        iconic = bool(user32.IsIconic(hwnd))
        rect = wintypes.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(rect))
        w = max(0, rect.right - rect.left)
        h = max(0, rect.bottom - rect.top)
        if is_vis and not _is_window_cloaked(hwnd):
            if not iconic and (w < 120 or h < 80):
                return True
            score = (3 if pid_hit else 2, 1 if iconic else 2, w * h)
            visible_wins.append((score, hwnd, title))
        elif pid_hit and w >= 120 and h >= 80:
            # Hidden tray-resident main window (e.g. minimized to notification area)
            hidden_wins.append(((1 if iconic else 2, w * h), hwnd, title))
        return True

    user32.EnumWindows(WNDENUMPROC(_cb), 0)
    if visible_wins:
        visible_wins.sort(key=lambda x: x[0], reverse=True)
        _bring_hwnd_to_front(visible_wins[0][1])
        return True, f"已呼出窗口: {os.path.splitext(os.path.basename(path_or_cmd))[0]}"
    if hidden_wins:
        hidden_wins.sort(key=lambda x: x[0], reverse=True)
        _bring_hwnd_to_front(hidden_wins[0][1])
        return True, f"已从托盘恢复窗口: {os.path.splitext(os.path.basename(path_or_cmd))[0]}"
    if is_qq:
        press_hotkey("ctrl+alt+z")
        return True, "已从托盘呼出 QQ"
    if is_wechat:
        press_hotkey("ctrl+alt+w")
        return True, "已从托盘呼出微信"
    return False, ""


def launch_path(clean_path: str, label_name: str) -> None:
    if os.path.exists(clean_path):
        os.startfile(clean_path)
    else:
        subprocess.Popen(clean_path, shell=True, creationflags=CREATE_NO_WINDOW)


def lock_screen() -> None:
    user32.LockWorkStation()


def sleep_system() -> None:
    ctypes.windll.powrprof.SetSuspendState(0, 1, 0)


def show_desktop() -> None:
    press_hotkey("win+d")


def get_foreground_app() -> Tuple[str, str]:
    try:
        hwnd = user32.GetForegroundWindow()
        if not hwnd:
            return "", ""
        pid = wintypes.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if not pid.value:
            return "", ""
        proc = psutil.Process(pid.value)
        name = proc.name() or ""
        length = user32.GetWindowTextLengthW(hwnd)
        title = ""
        if length > 0:
            buf = ctypes.create_unicode_buffer(length + 1)
            user32.GetWindowTextW(hwnd, buf, length + 1)
            title = buf.value
        return name, title
    except Exception:
        return "", ""


def list_running_gui_apps() -> List[Dict[str, str]]:
    seen = set()
    results: List[Dict[str, str]] = []
    skip = {
        "svchost.exe", "csrss.exe", "wininit.exe", "services.exe", "lsass.exe",
        "smss.exe", "dwm.exe", "conhost.exe", "runtimebroker.exe", "searchhost.exe",
        "startmenuexperiencehost.exe", "shellexperiencehost.exe", "textinputhost.exe",
        "ctfmon.exe", "sihost.exe", "taskhostw.exe", "fontdrvhost.exe", "droiddeck.exe", "lx04deck.exe",
    }
    for proc in psutil.process_iter(["name", "exe"]):
        try:
            name = (proc.info.get("name") or "").strip()
            exe = (proc.info.get("exe") or "").strip()
            low = name.lower()
            if not name or not exe or low in skip or low in seen:
                continue
            if "\\windows\\system32\\" in exe.lower() and low not in ("notepad.exe", "calc.exe", "mspaint.exe", "cmd.exe"):
                continue
            seen.add(low)
            results.append({"name": name, "display": name[:-4] if low.endswith(".exe") else name, "exe": exe})
        except Exception:
            continue
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def list_installed_apps() -> List[Dict[str, str]]:
    candidates = [
        ("桌面", os.environ.get("USERPROFILE", ""), "Desktop"),
        ("公共桌面", os.environ.get("PUBLIC", ""), "Desktop"),
        ("开始菜单", os.environ.get("APPDATA", ""), os.path.join("Microsoft", "Windows", "Start Menu", "Programs")),
        ("所有程序", os.environ.get("PROGRAMDATA", ""), os.path.join("Microsoft", "Windows", "Start Menu", "Programs")),
    ]
    roots = [(label, Path(base) / rel) for label, base, rel in candidates if base]
    bad_words = ("uninstall", "卸载", "readme", "help", "帮助", "manual", "文档", "更新", "update", "setup", "repair", "修复")
    seen = set()
    items: List[Dict[str, str]] = []
    for src_label, root in roots:
        if not root or not root.exists():
            continue
        try:
            for p in root.rglob("*.lnk"):
                try:
                    stem = p.stem.strip()
                    low = stem.lower()
                    if not stem or low in seen:
                        continue
                    if any(w in low for w in bad_words):
                        continue
                    seen.add(low)
                    items.append({"display": stem, "path": str(p), "source": src_label})
                except Exception:
                    continue
        except Exception:
            continue
    items.sort(key=lambda x: (0 if "桌面" in x["source"] else 1, x["display"].lower()))
    return items[:250]


# =====================================================================
# Icons
# =====================================================================
shell32 = ctypes.windll.shell32
gdi32 = ctypes.windll.gdi32
shell32.SHGetFileInfoW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, ctypes.c_void_p, wintypes.UINT, wintypes.UINT]
shell32.SHGetFileInfoW.restype = ctypes.c_size_t
user32.GetIconInfo.argtypes = [wintypes.HICON, ctypes.c_void_p]
user32.GetIconInfo.restype = wintypes.BOOL
user32.DestroyIcon.argtypes = [wintypes.HICON]
user32.DestroyIcon.restype = wintypes.BOOL
user32.GetDC.argtypes = [wintypes.HWND]
user32.GetDC.restype = wintypes.HDC
user32.ReleaseDC.argtypes = [wintypes.HWND, wintypes.HDC]
user32.ReleaseDC.restype = ctypes.c_int
gdi32.GetObjectW.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p]
gdi32.GetObjectW.restype = ctypes.c_int
gdi32.GetDIBits.argtypes = [wintypes.HDC, wintypes.HBITMAP, wintypes.UINT, wintypes.UINT, ctypes.c_void_p, ctypes.c_void_p, wintypes.UINT]
gdi32.GetDIBits.restype = ctypes.c_int
gdi32.DeleteObject.argtypes = [wintypes.HGDIOBJ]
gdi32.DeleteObject.restype = wintypes.BOOL

SHGFI_ICON = 0x000000100
SHGFI_LARGEICON = 0x000000000
DIB_RGB_COLORS = 0


class SHFILEINFOW(ctypes.Structure):
    _fields_ = [
        ("hIcon", wintypes.HICON),
        ("iIcon", ctypes.c_int),
        ("dwAttributes", wintypes.DWORD),
        ("szDisplayName", wintypes.WCHAR * 260),
        ("szTypeName", wintypes.WCHAR * 80),
    ]


class ICONINFO(ctypes.Structure):
    _fields_ = [
        ("fIcon", wintypes.BOOL),
        ("xHotspot", wintypes.DWORD),
        ("yHotspot", wintypes.DWORD),
        ("hbmMask", wintypes.HBITMAP),
        ("hbmColor", wintypes.HBITMAP),
    ]


class BITMAP(ctypes.Structure):
    _fields_ = [
        ("bmType", ctypes.c_long),
        ("bmWidth", ctypes.c_long),
        ("bmHeight", ctypes.c_long),
        ("bmWidthBytes", ctypes.c_long),
        ("bmPlanes", ctypes.c_ushort),
        ("bmBitsPixel", ctypes.c_ushort),
        ("bmBits", ctypes.c_void_p),
    ]


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wintypes.DWORD),
        ("biWidth", ctypes.c_long),
        ("biHeight", ctypes.c_long),
        ("biPlanes", ctypes.c_ushort),
        ("biBitCount", ctypes.c_ushort),
        ("biCompression", wintypes.DWORD),
        ("biSizeImage", wintypes.DWORD),
        ("biXPelsPerMeter", ctypes.c_long),
        ("biYPelsPerMeter", ctypes.c_long),
        ("biClrUsed", wintypes.DWORD),
        ("biClrImportant", wintypes.DWORD),
    ]


def _hicon_to_pil(hicon: int):
    from PIL import Image

    ii = ICONINFO()
    if not user32.GetIconInfo(hicon, ctypes.byref(ii)):
        return None
    try:
        hbm = ii.hbmColor or ii.hbmMask
        if not hbm:
            return None
        bmp = BITMAP()
        if not gdi32.GetObjectW(hbm, ctypes.sizeof(BITMAP), ctypes.byref(bmp)):
            return None
        w, h = bmp.bmWidth, bmp.bmHeight
        if not ii.hbmColor:
            h = h // 2
        if w <= 0 or h <= 0:
            return None
        bmi = BITMAPINFOHEADER()
        bmi.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.biWidth = w
        bmi.biHeight = -h
        bmi.biPlanes = 1
        bmi.biBitCount = 32
        bmi.biCompression = 0
        buf = ctypes.create_string_buffer(w * h * 4)
        hdc = user32.GetDC(0)
        try:
            gdi32.GetDIBits(hdc, hbm, 0, h, buf, ctypes.byref(bmi), DIB_RGB_COLORS)
        finally:
            user32.ReleaseDC(0, hdc)
        return Image.frombuffer("RGBA", (w, h), buf.raw, "raw", "BGRA", 0, 1).copy()
    finally:
        if ii.hbmColor:
            gdi32.DeleteObject(ii.hbmColor)
        if ii.hbmMask:
            gdi32.DeleteObject(ii.hbmMask)


def extract_icon_from_path(file_path: str) -> Optional[str]:
    if not file_path or not os.path.exists(file_path):
        return None
    shfi = SHFILEINFOW()
    res = shell32.SHGetFileInfoW(file_path, 0, ctypes.byref(shfi), ctypes.sizeof(SHFILEINFOW), SHGFI_ICON | SHGFI_LARGEICON)
    if not res or not shfi.hIcon:
        return None
    try:
        img = _hicon_to_pil(shfi.hIcon)
        if img is None:
            return None
        from PIL import Image
        img = img.resize((96, 96), Image.Resampling.LANCZOS)
        buf = io.BytesIO()
        img.save(buf, format="PNG", optimize=True)
        raw = buf.getvalue()
        fname = "app_" + hashlib.md5(file_path.lower().encode("utf-8")).hexdigest()[:10] + ".png"
        (icons_dir() / fname).write_bytes(raw)
        return fname
    finally:
        user32.DestroyIcon(shfi.hIcon)


def pick_file_dialog() -> Optional[str]:
    try:
        comdlg32 = ctypes.windll.comdlg32

        class OPENFILENAMEW(ctypes.Structure):
            _fields_ = [
                ("lStructSize", wintypes.DWORD), ("hwndOwner", wintypes.HWND), ("hInstance", wintypes.HINSTANCE),
                ("lpstrFilter", wintypes.LPCWSTR), ("lpstrCustomFilter", wintypes.LPWSTR), ("nMaxCustFilter", wintypes.DWORD),
                ("nFilterIndex", wintypes.DWORD), ("lpstrFile", wintypes.LPWSTR), ("nMaxFile", wintypes.DWORD),
                ("lpstrFileTitle", wintypes.LPWSTR), ("nMaxFileTitle", wintypes.DWORD), ("lpstrInitialDir", wintypes.LPCWSTR),
                ("lpstrTitle", wintypes.LPCWSTR), ("Flags", wintypes.DWORD), ("nFileOffset", wintypes.WORD),
                ("nFileExtension", wintypes.WORD), ("lpstrDefExt", wintypes.LPCWSTR), ("lCustData", ctypes.c_void_p),
                ("lpfnHook", ctypes.c_void_p), ("lpTemplateName", wintypes.LPCWSTR), ("pvReserved", ctypes.c_void_p),
                ("dwReserved", wintypes.DWORD), ("FlagsEx", wintypes.DWORD),
            ]

        buf = ctypes.create_unicode_buffer(1024)
        ofn = OPENFILENAMEW()
        ofn.lStructSize = ctypes.sizeof(OPENFILENAMEW)
        ofn.lpstrFilter = "应用程序与快捷方式 (*.exe;*.lnk)\0*.exe;*.lnk\0所有文件 (*.*)\0*.*\0\0"
        ofn.lpstrFile = ctypes.cast(buf, wintypes.LPWSTR)
        ofn.nMaxFile = 1024
        ofn.lpstrTitle = "选择要快速启动的软件"
        ofn.Flags = 0x00001000 | 0x00000800 | 0x00000008
        if comdlg32.GetOpenFileNameW(ctypes.byref(ofn)):
            return buf.value
    except Exception:
        pass
    return None


# =====================================================================
# Autostart
# =====================================================================
RUN_KEY_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"
APP_RUN_NAME = "DroidDeck"
LEGACY_RUN_NAME = "LX04Deck"


def _startup_command() -> str:
    if getattr(sys, "frozen", False):
        return f'"{Path(sys.executable).resolve()}" --no-browser'
    main_py = Path(__file__).resolve().parents[1] / "main.py"
    return f'"{Path(sys.executable).resolve()}" "{main_py}" --no-browser'


def is_autostart_enabled() -> bool:
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY_PATH, 0, winreg.KEY_READ) as key:
            val, _ = winreg.QueryValueEx(key, APP_RUN_NAME)
            return bool(val)
    except Exception:
        return False


def set_autostart(enabled: bool) -> Tuple[bool, str]:
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY_PATH, 0, winreg.KEY_SET_VALUE) as key:
            try:
                winreg.DeleteValue(key, LEGACY_RUN_NAME)
            except FileNotFoundError:
                pass
            if enabled:
                winreg.SetValueEx(key, APP_RUN_NAME, 0, winreg.REG_SZ, _startup_command())
                return True, "已开启 Windows 开机静默自启（驻留系统托盘）"
            try:
                winreg.DeleteValue(key, APP_RUN_NAME)
            except FileNotFoundError:
                pass
            return True, "已关闭开机自启"
    except Exception as e:
        return False, f"设置开机自启失败: {e}"


# =====================================================================
# Monitor / single instance
# =====================================================================
CREATE_NO_WINDOW = 0x08000000


def gpu_percent() -> float:
    if shutil.which("nvidia-smi"):
        try:
            p = subprocess.run(
                ["nvidia-smi", "--query-gpu=utilization.gpu", "--format=csv,noheader,nounits"],
                capture_output=True, text=True, timeout=3, creationflags=CREATE_NO_WINDOW,
            )
            line = (p.stdout or "").strip().splitlines()[0].strip()
            return max(0.0, min(100.0, float(line)))
        except Exception:
            pass
    try:
        p = subprocess.run(
            ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command",
             "try { $s = (Get-Counter '\\GPU Engine(*engtype_3D)\\Utilization Percentage' -ErrorAction Stop).CounterSamples | Measure-Object CookedValue -Sum; [math]::Round($s.Sum, 1) } catch { 0 }"],
            capture_output=True, text=True, timeout=5, creationflags=CREATE_NO_WINDOW,
        )
        line = (p.stdout or "").strip().splitlines()[-1].strip()
        return max(0.0, min(100.0, float(line)))
    except Exception:
        return 0.0


def disk_root() -> str:
    return "C:\\"


def acquire_single_instance():
    ERROR_ALREADY_EXISTS = 183
    k32 = ctypes.windll.kernel32
    handle = k32.CreateMutexW(None, False, "DroidDeck_SingleInstance_Mutex")
    if k32.GetLastError() == ERROR_ALREADY_EXISTS:
        if handle:
            k32.CloseHandle(handle)
        return None
    return handle


def capabilities() -> Dict[str, object]:
    return {
        "session": "windows",
        "input": True,
        "windows": True,
        "focus": True,
        "window_backend": "win32",
        "media": True,
        "notifications": True,
        "audio": True,
        "tray": True,
    }


# =====================================================================
# Physical mouse click tracking (for click-driven auto page switching)
# =====================================================================
_CLICK_LOCK = threading.Lock()
_CLICK_STATE: Dict[str, Any] = {
    "started": False,
    "stop": False,
    "seq": 0,
    "pos": None,
}


def _click_poll_loop() -> None:
    VK_LBUTTON, VK_RBUTTON, VK_MBUTTON = 0x01, 0x02, 0x04
    user32.GetAsyncKeyState.argtypes = [ctypes.c_int]
    user32.GetAsyncKeyState.restype = ctypes.c_short
    user32.GetCursorPos.argtypes = [ctypes.POINTER(wintypes.POINT)]
    user32.GetCursorPos.restype = wintypes.BOOL
    prev = {VK_LBUTTON: False, VK_RBUTTON: False, VK_MBUTTON: False}
    while not _CLICK_STATE["stop"]:
        for vk in (VK_LBUTTON, VK_RBUTTON, VK_MBUTTON):
            down = bool(user32.GetAsyncKeyState(vk) & 0x8000)
            if down and not prev[vk]:
                pt = wintypes.POINT()
                pos = (pt.x, pt.y) if user32.GetCursorPos(ctypes.byref(pt)) else None
                with _CLICK_LOCK:
                    _CLICK_STATE["seq"] = int(_CLICK_STATE["seq"]) + 1
                    _CLICK_STATE["pos"] = pos
            prev[vk] = down
        time.sleep(0.03)


def _ensure_click_watcher() -> None:
    with _CLICK_LOCK:
        if _CLICK_STATE["started"]:
            return
        _CLICK_STATE["started"] = True
        _CLICK_STATE["stop"] = False
        threading.Thread(target=_click_poll_loop, daemon=True, name="DroidDeckWinClicks").start()


def get_click_seq() -> int:
    _ensure_click_watcher()
    with _CLICK_LOCK:
        return int(_CLICK_STATE["seq"])


def has_click_device() -> bool:
    _ensure_click_watcher()
    return True


def is_click_inside_foreground_window() -> bool:
    _ensure_click_watcher()
    try:
        hwnd = user32.GetForegroundWindow()
        if not hwnd:
            return False
        user32.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
        user32.GetWindowRect.restype = wintypes.BOOL
        rect = wintypes.RECT()
        if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
            return True
        with _CLICK_LOCK:
            pos = _CLICK_STATE["pos"]
        if pos is None:
            pt = wintypes.POINT()
            if not user32.GetCursorPos(ctypes.byref(pt)):
                return True
            px, py = pt.x, pt.y
        else:
            px, py = pos
        return rect.left <= px <= rect.right and rect.top <= py <= rect.bottom
    except Exception:
        return True


def init() -> bool:
    _ensure_click_watcher()
    return True


def shutdown() -> None:
    with _CLICK_LOCK:
        _CLICK_STATE["stop"] = True
        _CLICK_STATE["started"] = False


def default_task_action() -> Tuple[str, Dict[str, str]]:
    return "任务管理", {"kind": "hotkey", "value": "ctrl+shift+esc"}


# =====================================================================
# Media session (WinRT SMTC)
# =====================================================================
class _WinMediaProvider:
    def __init__(self):
        self._manager = None
        self._winrt_ok = True
        self._current_key = ""
        self._last_pos_sec = 0.0
        self._last_pos_ts = time.monotonic()
        self._prev_raw_pos = -1.0
        self._prev_last_updated_iso = ""
        self._duration_sec = 0.0
        self._is_playing = False
        self._cover_raw = None
        self._cover_id = ""
        self._media_type = "music"

    async def poll(self) -> Optional[Dict[str, Any]]:
        if not self._winrt_ok:
            return None
        try:
            from winrt.windows.media.control import (
                GlobalSystemMediaTransportControlsSessionManager as SessionManager,
                GlobalSystemMediaTransportControlsSessionPlaybackStatus as PlaybackStatus,
            )
            from winrt.windows.storage.streams import Buffer, InputStreamOptions
        except Exception:
            self._winrt_ok = False
            return None
        try:
            if self._manager is None:
                self._manager = await SessionManager.request_async()
            session = self._manager.get_current_session()
            if session is None:
                self._current_key = ""
                return None
            props = await session.try_get_media_properties_async()
            pb = session.get_playback_info()
            tl = session.get_timeline_properties()
            title = (props.title or "").strip() if props else ""
            artist = (props.artist or "").strip() if props else ""
            app_id = session.source_app_user_model_id or ""
            from .win_media_util import friendly_app_name, is_music_app, is_video_app
            app_name = friendly_app_name(app_id)
            low_app_id = app_id.lower()
            music_app = is_music_app(low_app_id)
            video_app = is_video_app(low_app_id)
            is_playing = bool(pb and pb.playback_status == PlaybackStatus.PLAYING)
            if not title:
                return None

            raw_pos = tl.position.total_seconds() if (tl and tl.position) else 0.0
            duration = tl.end_time.total_seconds() if (tl and tl.end_time) else 0.0
            lu_iso = ""
            lu_elapsed: Optional[float] = None
            if tl and tl.last_updated_time:
                try:
                    lu = tl.last_updated_time
                    if isinstance(lu, datetime):
                        if lu.tzinfo is None:
                            lu = lu.replace(tzinfo=timezone.utc)
                        lu_iso = lu.isoformat()
                        el = (datetime.now(timezone.utc) - lu).total_seconds()
                        if 0.0 <= el <= 12.0:
                            lu_elapsed = el
                except Exception:
                    pass

            now_mono = time.monotonic()
            track_key = f"{title}||{artist}"
            if track_key != self._current_key:
                self._current_key = track_key
                init_pos = max(0.0, raw_pos)
                if duration > 10.0 and init_pos >= duration - 1.5:
                    init_pos = 0.0
                elif is_playing and lu_elapsed is not None and init_pos > 0:
                    init_pos = min(duration, init_pos + lu_elapsed) if duration > 0 else (init_pos + lu_elapsed)
                self._last_pos_sec = init_pos
                self._last_pos_ts = now_mono
                self._prev_raw_pos = raw_pos
                self._prev_last_updated_iso = lu_iso
                self._cover_raw = None
                self._cover_id = ""
                if props and props.thumbnail:
                    try:
                        stream = await props.thumbnail.open_read_async()
                        size = int(stream.size)
                        if 0 < size < 8 * 1024 * 1024:
                            buf = Buffer(size)
                            await stream.read_async(buf, size, InputStreamOptions.READ_AHEAD)
                            raw_bytes = bytes(buf)
                            self._cover_raw = raw_bytes
                            self._cover_id = hashlib.md5(raw_bytes).hexdigest()[:10]
                    except Exception:
                        pass
                self._media_type = "video" if (not music_app and video_app) else "music"
            else:
                raw_changed = abs(raw_pos - self._prev_raw_pos) > 0.05
                lu_changed = bool(lu_iso and lu_iso != self._prev_last_updated_iso)
                if raw_changed:
                    self._last_pos_sec = max(0.0, raw_pos)
                    self._last_pos_ts = now_mono
                elif lu_changed and is_playing and raw_pos >= 0:
                    synced = raw_pos + (lu_elapsed if lu_elapsed is not None else 0.0)
                    self._last_pos_sec = max(0.0, synced)
                    self._last_pos_ts = now_mono
                elif not is_playing:
                    if self._is_playing:
                        self._last_pos_sec = self._last_pos_sec + (now_mono - self._last_pos_ts)
                    elif raw_pos > 0 and abs(raw_pos - self._last_pos_sec) > 1.5:
                        self._last_pos_sec = raw_pos
                    self._last_pos_ts = now_mono
                elif not self._is_playing and is_playing:
                    self._last_pos_ts = now_mono
                self._prev_raw_pos = raw_pos
                self._prev_last_updated_iso = lu_iso

            if is_playing:
                est_pos = self._last_pos_sec + (now_mono - self._last_pos_ts)
                if raw_pos == 0 and duration == 0:
                    self._last_pos_sec = est_pos
                    self._last_pos_ts = now_mono
            else:
                est_pos = self._last_pos_sec
            self._is_playing = is_playing
            self._duration_sec = duration
            if duration > 0:
                est_pos = min(est_pos, duration)
            return {
                "title": title,
                "artist": artist,
                "app": app_name,
                "is_playing": is_playing,
                "position": max(0.0, est_pos),
                "duration": max(0.0, duration),
                "cover_raw": self._cover_raw,
                "cover_id": self._cover_id,
                "media_type": self._media_type,
            }
        except Exception:
            return None

    async def control(self, cmd: str) -> Tuple[bool, str]:
        c = (cmd or "").strip().lower()
        if c not in ("play_pause", "next", "prev", "stop"):
            return False, ""
        try:
            from winrt.windows.media.control import (
                GlobalSystemMediaTransportControlsSessionManager as SessionManager,
            )
            if self._manager is None:
                self._manager = await SessionManager.request_async()
            session = self._manager.get_current_session()
            if session is None:
                sessions = self._manager.get_sessions()
                if sessions:
                    session = sessions[0]
            if session is None:
                return False, ""
            ok = False
            label = c
            if c == "play_pause":
                ok = bool(await session.try_toggle_play_pause_async()); label = "播放/暂停"
            elif c == "next":
                ok = bool(await session.try_skip_next_async()); label = "下一曲"
            elif c == "prev":
                ok = bool(await session.try_skip_previous_async()); label = "上一曲"
            elif c == "stop":
                ok = bool(await session.try_stop_async()); label = "停止播放"
            if ok:
                return True, f"已执行: {label}"
        except Exception:
            pass
        return False, ""


_MEDIA = _WinMediaProvider()


async def media_poll() -> Optional[Dict[str, Any]]:
    return await _MEDIA.poll()


async def media_control(cmd: str) -> Tuple[bool, str]:
    return await _MEDIA.control(cmd)


# =====================================================================
# Notifications
# =====================================================================
class NotificationSource:
    """Read Windows Toast notifications from wpndatabase.db (read-only)."""

    def __init__(self):
        self.db_path = Path(os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\Windows\Notifications\wpndatabase.db"))
        self.wal_path = Path(str(self.db_path) + "-wal")
        self._last_sig = (0.0, 0, 0.0, 0)
        self._seen_ids: set = set()
        self._last_arrival = 0
        self._initialized = False

    def _file_sig(self):
        try:
            st1 = self.db_path.stat(); m1, s1 = st1.st_mtime, st1.st_size
        except Exception:
            m1, s1 = 0.0, 0
        try:
            st2 = self.wal_path.stat(); m2, s2 = st2.st_mtime, st2.st_size
        except Exception:
            m2, s2 = 0.0, 0
        return (m1, s1, m2, s2)

    def _open_ro(self):
        if not self.db_path.exists():
            return None
        try:
            import sqlite3
            uri = f"{self.db_path.as_uri()}?mode=ro"
            return sqlite3.connect(uri, uri=True, timeout=1.5)
        except Exception:
            return None

    def _query_recent_rows(self, limit=25):
        con = self._open_ro()
        if not con:
            return []
        try:
            cur = con.cursor()
            return cur.execute(
                """
                SELECT n.Id, COALESCE(h.PrimaryId, ''),
                       COALESCE((SELECT a.AssetValue FROM HandlerAssets a WHERE a.HandlerId = n.HandlerId AND a.AssetKey = 'DisplayName' LIMIT 1), ''),
                       n.Payload, COALESCE(n.ArrivalTime, 0)
                FROM Notification n LEFT JOIN NotificationHandler h ON n.HandlerId = h.RecordId
                WHERE n.Type = 'toast' ORDER BY n.ArrivalTime DESC, n.Id DESC LIMIT ?
                """, (limit,)
            ).fetchall()
        except Exception:
            return []
        finally:
            try:
                con.close()
            except Exception:
                pass

    def poll_new(self) -> List[Dict[str, Any]]:
        if not self._initialized:
            self._last_sig = self._file_sig()
            for rid, _pid, _dn, _payload, arrival in self._query_recent_rows(50):
                self._seen_ids.add(int(rid))
                if int(arrival) > self._last_arrival:
                    self._last_arrival = int(arrival)
            self._initialized = True
            return []
        sig = self._file_sig()
        if sig == self._last_sig:
            return []
        self._last_sig = sig
        rows = self._query_recent_rows(20)
        if not rows:
            return []
        out: List[Dict[str, Any]] = []
        for rid, primary_id, display_name, payload, arrival in reversed(rows):
            rid_int = int(rid)
            arr_int = int(arrival)
            if rid_int in self._seen_ids:
                continue
            self._seen_ids.add(rid_int)
            if arr_int and self._last_arrival and arr_int < self._last_arrival:
                continue
            if arr_int > self._last_arrival:
                self._last_arrival = arr_int
            title, body = _parse_toast_xml(payload)
            if not title and not body:
                continue
            out.append({
                "primary_id": str(primary_id or ""),
                "display_name": str(display_name or ""),
                "title": title,
                "body": body,
            })
        if len(self._seen_ids) > 500:
            self._seen_ids = set(list(self._seen_ids)[-300:])
        return out

    def stop(self) -> None:
        pass


def _parse_toast_xml(payload: Any) -> Tuple[str, str]:
    import re
    import xml.etree.ElementTree as ET
    if not payload:
        return "", ""
    if isinstance(payload, bytes):
        try:
            text_xml = payload.decode("utf-8", errors="ignore")
        except Exception:
            return "", ""
    else:
        text_xml = str(payload)
    text_xml = text_xml.strip("\x00 \r\n\t")
    if not text_xml:
        return "", ""
    texts: List[str] = []
    try:
        root = ET.fromstring(text_xml)
        for elem in root.iter():
            tag = elem.tag.split("}")[-1].lower()
            if tag == "text":
                t = (elem.text or "").strip()
                if t:
                    texts.append(t)
    except Exception:
        for m in re.findall(r"<text[^>]*>(.*?)</text>", text_xml, flags=re.DOTALL | re.IGNORECASE):
            cleaned = re.sub(r"<[^>]+>", "", m).strip()
            if cleaned:
                texts.append(cleaned)
    if not texts:
        return "", ""
    if len(texts) == 1:
        return texts[0][:80], ""
    return texts[0][:80], " ".join(texts[1:])[:200]


def create_notification_source() -> NotificationSource:
    return NotificationSource()
