from __future__ import annotations

import re
import time
from datetime import datetime
from typing import Any, Dict, List, Tuple

from platforms import backend

APP_PROFILES: List[Tuple[str, str, str, str]] = [
    ("wechat", "微信", "#07C160", "微"),
    ("weixin", "微信", "#07C160", "微"),
    ("微信", "微信", "#07C160", "微"),
    ("tencent.qq", "QQ", "#12B7F5", "Q"),
    ("qqnt", "QQ", "#12B7F5", "Q"),
    ("qq", "QQ", "#12B7F5", "Q"),
    ("feishu", "飞书", "#3370FF", "飞"),
    ("lark", "飞书", "#3370FF", "飞"),
    ("飞书", "飞书", "#3370FF", "飞"),
    ("dingtalk", "钉钉", "#0089FF", "钉"),
    ("钉钉", "钉钉", "#0089FF", "钉"),
    ("wecom", "企业微信", "#2B7BFB", "企"),
    ("wxwork", "企业微信", "#2B7BFB", "企"),
    ("企业微信", "企业微信", "#2B7BFB", "企"),
    ("telegram", "Telegram", "#26A5E4", "TG"),
    ("discord", "Discord", "#5865F2", "DC"),
    ("slack", "Slack", "#E01E5A", "SL"),
    ("teams", "Teams", "#6264A7", "TM"),
    ("outlook", "Outlook", "#0078D4", "邮"),
    ("mail", "邮件", "#0078D4", "邮"),
    ("steam", "Steam", "#1B9CFC", "ST"),
    ("msedge", "Edge", "#0EA5E9", "E"),
    ("chrome", "Chrome", "#F59E0B", "C"),
    ("cloudmusic", "网易云音乐", "#E11D48", "乐"),
    ("qqmusic", "QQ音乐", "#22C55E", "乐"),
    ("bilibili", "哔哩哔哩", "#FB7299", "B"),
    ("antigravity", "Antigravity", "#818CF8", "AG"),
    ("code", "VS Code", "#007ACC", "VS"),
]


def _resolve_app_profile(primary_id: str, display_name: str) -> Tuple[str, str, str]:
    raw_combined = f"{display_name} {primary_id}".lower()
    for kw, friendly, color, badge in APP_PROFILES:
        if kw in raw_combined:
            return friendly, color, badge
    name = (display_name or "").strip()
    if not name:
        pid = (primary_id or "").strip()
        pid = re.sub(r"^electron\.app\.", "", pid, flags=re.IGNORECASE)
        if "!" in pid:
            pid = pid.split("!")[-1]
        if "\\" in pid:
            pid = pid.split("\\")[-1]
        if pid.lower().endswith(".exe"):
            pid = pid[:-4]
        if pid.startswith("{") and pid.endswith("}"):
            pid = "系统通知"
        name = pid or "系统通知"
    badge = name[0].upper() if name else "通"
    return name[:18], "#38BDF8", badge


class NotificationTracker:
    """Turn platform notification events into panel items."""

    def __init__(self):
        self.recent: List[Dict[str, Any]] = []
        self._test_seq: int = 0
        self._source = backend.create_notification_source()

    def poll_new(self, config: Dict[str, Any]) -> List[Dict[str, Any]]:
        srv = config.get("server", {})
        if not srv.get("notifications_enabled", True):
            return []
        raw_items = self._source.poll_new()
        if not raw_items:
            return []
        privacy = bool(srv.get("notification_privacy", False))
        duration = max(3, min(15, int(srv.get("notification_duration", 6) or 6)))
        ignore_raw = str(srv.get("notification_ignore_apps", "") or "")
        ignore_kws = [x.strip().lower() for x in ignore_raw.replace("，", ",").split(",") if x.strip()]
        fresh: List[Dict[str, Any]] = []
        for raw in raw_items:
            primary_id = str(raw.get("primary_id") or "")
            display_name = str(raw.get("display_name") or "")
            title = str(raw.get("title") or "")
            body = str(raw.get("body") or "")
            app_name, color, badge = _resolve_app_profile(primary_id, display_name)
            haystack = f"{app_name} {primary_id} {display_name} {title}".lower()
            if any(kw in haystack for kw in ignore_kws):
                continue
            if privacy:
                title = f"{app_name} 新消息"
                body = "已开启隐私保护模式，请在电脑上查看内容"
            item = {
                "type": "notification",
                "id": f"notif_{int(time.time() * 1000)}_{len(self.recent)}",
                "app": app_name,
                "badge": badge,
                "color": color,
                "title": title,
                "body": body,
                "time": datetime.now().strftime("%H:%M"),
                "duration": duration,
            }
            fresh.append(item)
            self.recent.insert(0, item)
            if len(self.recent) > 12:
                self.recent = self.recent[:12]
        return fresh

    def make_test_notification(self, config: Dict[str, Any]) -> Dict[str, Any]:
        srv = config.get("server", {})
        privacy = bool(srv.get("notification_privacy", False))
        duration = max(3, min(15, int(srv.get("notification_duration", 6) or 6)))
        samples = [
            ("微信", "微", "#07C160", "产品研发群 (3条新消息)", "产品经理：新版 DroidDeck 通知弹窗太帅了，什么时候发版？"),
            ("QQ", "Q", "#12B7F5", "极客小分队", "老王：今晚 8 点开黑吗，等你上号！"),
            ("飞书", "飞", "#3370FF", "日程提醒", "15 分钟后有【桌面生态需求评审】会议"),
        ]
        app, badge, color, title, body = samples[self._test_seq % len(samples)]
        self._test_seq += 1
        if privacy:
            title = f"{app} 新消息"
            body = "已开启隐私保护模式，请在电脑上查看内容"
        item = {
            "type": "notification",
            "id": f"test_{int(time.time() * 1000)}",
            "app": app,
            "badge": badge,
            "color": color,
            "title": title,
            "body": body,
            "time": datetime.now().strftime("%H:%M"),
            "duration": duration,
        }
        self.recent.insert(0, item)
        if len(self.recent) > 12:
            self.recent = self.recent[:12]
        return item

    def stop(self) -> None:
        try:
            self._source.stop()
        except Exception:
            pass


# Backwards-compatible alias
WindowsNotificationTracker = NotificationTracker
