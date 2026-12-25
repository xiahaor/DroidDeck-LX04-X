from __future__ import annotations

APP_NAME_MAP = {
    "cloudmusic": "网易云音乐", "netease": "网易云音乐", "qqmusic": "QQ音乐",
    "kugou": "酷狗音乐", "kuwo": "酷我音乐", "spotify": "Spotify",
    "applemusic": "Apple Music", "chrome": "Chrome", "msedge": "Edge",
    "firefox": "Firefox", "potplayer": "PotPlayer", "foobar": "Foobar2000",
    "vlc": "VLC", "bilibili": "哔哩哔哩", "foliam": "Folia 音乐",
    "folia": "Folia 音乐", "yesplay": "YesPlayMusic", "lx-music": "洛雪音乐",
}

VIDEO_APP_HINTS = (
    "msedge", "chrome", "firefox", "brave", "opera", "vivaldi",
    "potplayer", "vlc", "bilibili", "mpv", "kodi", "douyin",
    "iqiyi", "youku", "qqvideo", "tencentvideo", "wmplayer", "movies",
)
MUSIC_APP_HINTS = (
    "cloudmusic", "netease", "qqmusic", "kugou", "kuwo",
    "spotify", "applemusic", "foobar", "foliam", "folia", "yesplay", "lx-music",
)


def friendly_app_name(app_id: str) -> str:
    low = (app_id or "").lower()
    for k, v in APP_NAME_MAP.items():
        if k in low:
            return v
    if not app_id:
        return "媒体播放"
    base = app_id.split("!")[0].split("\\")[-1].replace(".exe", "")
    return base[:16] or "媒体播放"


def is_music_app(low_app_id: str) -> bool:
    return any(k in low_app_id for k in MUSIC_APP_HINTS)


def is_video_app(low_app_id: str) -> bool:
    return any(k in low_app_id for k in VIDEO_APP_HINTS)
