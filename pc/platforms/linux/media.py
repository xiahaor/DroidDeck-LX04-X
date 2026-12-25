from __future__ import annotations

import asyncio
import base64
import os
import threading
import urllib.parse
import urllib.request
from typing import Any, Dict, Optional, Tuple

_COVER_CACHE: Dict[str, bytes] = {}
_COVER_LOCK = threading.Lock()
_DBUS_LOCK = threading.Lock()


def _session_bus():
    import dbus
    return dbus.SessionBus()


def _player_names(bus) -> list:
    return [str(n) for n in bus.list_names() if str(n).startswith("org.mpris.MediaPlayer2.")]


def _pick_player(bus, names):
    """Prefer a Playing player, else the first one with metadata."""
    fallback = None
    for name in names:
        try:
            import dbus
            obj = bus.get_object(name, "/org/mpris/MediaPlayer2")
            props = dbus.Interface(obj, "org.freedesktop.DBus.Properties")
            status = str(props.Get("org.mpris.MediaPlayer2.Player", "PlaybackStatus"))
            if status == "Playing":
                return name, obj, props
            if fallback is None:
                fallback = (name, obj, props)
        except Exception:
            continue
    return fallback


def _get_cover_bytes(url: str) -> Optional[bytes]:
    if not url:
        return None
    with _COVER_LOCK:
        if url in _COVER_CACHE:
            return _COVER_CACHE[url]
    data: Optional[bytes] = None
    try:
        if url.startswith("file://"):
            p = urllib.parse.unquote(url[7:])
            if os.path.exists(p) and os.path.getsize(p) < 8 * 1024 * 1024:
                with open(p, "rb") as f:
                    data = f.read()
        elif url.startswith("data:"):
            if "," in url:
                data = base64.b64decode(url.split(",", 1)[1])
        elif url.startswith("http://") or url.startswith("https://"):
            req = urllib.request.Request(url, headers={"User-Agent": "DroidDeck/2.0"})
            with urllib.request.urlopen(req, timeout=3) as resp:
                raw = resp.read(8 * 1024 * 1024)
                data = raw
    except Exception:
        data = None
    if data:
        with _COVER_LOCK:
            if len(_COVER_CACHE) > 32:
                _COVER_CACHE.clear()
            _COVER_CACHE[url] = data
    return data


def _poll_sync() -> Optional[Dict[str, Any]]:
    cover_url = ""
    with _DBUS_LOCK:
        try:
            bus = _session_bus()
        except Exception:
            return None
        try:
            names = _player_names(bus)
            picked = _pick_player(bus, names)
            if not picked:
                return None
            name, obj, props = picked
            meta = props.Get("org.mpris.MediaPlayer2.Player", "Metadata")
            title = str(meta.get("xesam:title", "") or "")
            if not title:
                return None
            artists = meta.get("xesam:artist", [])
            if isinstance(artists, str):
                artist = artists
            else:
                artist = ", ".join(str(a) for a in artists) if artists else ""
            status = str(props.Get("org.mpris.MediaPlayer2.Player", "PlaybackStatus"))
            is_playing = status == "Playing"
            try:
                pos = props.Get("org.mpris.MediaPlayer2.Player", "Position")
                position = float(pos) / 1_000_000.0 if pos is not None else 0.0
            except Exception:
                position = 0.0
            duration = float(meta.get("mpris:length", 0) or 0) / 1_000_000.0
            cover_url = str(meta.get("mpris:artUrl", "") or "")
            try:
                identity = str(props.Get("org.mpris.MediaPlayer2", "Identity") or "").strip()
            except Exception:
                identity = ""
            # Electron players often register a generic bus name (e.g.
            # org.mpris.MediaPlayer2.chromium.instance25482) while exposing a proper
            # display identity ("Folia") through the MPRIS root interface.
            app_name = identity or name.split("org.mpris.MediaPlayer2.")[-1].split(".")[0].title()
        except Exception:
            return None
    cover_raw = _get_cover_bytes(cover_url)
    return {
        "title": title,
        "artist": artist,
        "app": app_name,
        "is_playing": is_playing,
        "position": max(0.0, position),
        "duration": max(0.0, duration),
        "cover_raw": cover_raw,
        "media_type": "music",
    }


async def media_poll() -> Optional[Dict[str, Any]]:
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(None, _poll_sync)


def mpris_control_sync(cmd: str) -> Tuple[bool, str]:
    method_map = {"play_pause": "PlayPause", "next": "Next", "prev": "Previous", "stop": "Stop"}
    method = method_map.get(cmd)
    if not method:
        return False, ""
    with _DBUS_LOCK:
        try:
            bus = _session_bus()
            names = _player_names(bus)
            picked = _pick_player(bus, names)
            if not picked:
                return False, ""
            _, obj, _props = picked
            import dbus
            iface = dbus.Interface(obj, "org.mpris.MediaPlayer2.Player")
            getattr(iface, method)()
            label = {"play_pause": "播放/暂停", "next": "下一曲", "prev": "上一曲", "stop": "停止播放"}.get(cmd, cmd)
            return True, label
        except Exception:
            return False, ""


async def media_control(cmd: str) -> Tuple[bool, str]:
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(None, mpris_control_sync, cmd)
