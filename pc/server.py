import asyncio
import ipaddress
import json
import socket
import secrets
from typing import Any, Dict, Set
from urllib.parse import urlparse

import psutil
from aiohttp import WSMsgType, web

from actions import execute_action, set_system_volume
from agent_tracker import AgentBalanceTracker
from autostart import is_autostart_enabled, set_autostart
from config_store import ConfigStore, get_resource_dir
from icon_helper import (
    collect_referenced_icons_b64,
    extract_icon_from_path,
    get_icons_dir,
    pick_exe_via_dialog,
    save_uploaded_icon,
)
from media_tracker import MediaTracker
from monitor import SystemMonitor
from notification_tracker import NotificationTracker
from platforms import backend
from scrcpy_manager import ScrcpyManager
from weather_tracker import WeatherTracker, detect_location_sync, fetch_weather_by_coords, fetch_weather_sync
from window_watcher import (
    get_click_seq,
    get_foreground_app,
    is_click_inside_foreground_window,
    list_installed_apps,
    list_running_gui_apps,
)


def _normalize_app_key(name: str) -> str:
    """Normalize an app binding / process name for comparison."""
    s = (name or "").strip().strip('"').strip("'").lower()
    if not s:
        return ""
    s = s.replace("\\", "/")
    if "/" in s:
        s = s.rsplit("/", 1)[-1]
    for suffix in (".exe", ".desktop"):
        if s.endswith(suffix):
            s = s[: -len(suffix)]
    return s.strip()


def _app_matches(binding: str, app_name: str) -> bool:
    """Match a configured name against a process name.

    Exact match, or a prefix at a token boundary (``folia`` matches
    ``folia-major``), with case / path / ``.exe`` / ``.desktop`` normalized away.
    """
    b = _normalize_app_key(binding)
    a = _normalize_app_key(app_name)
    if not b or not a:
        return False
    if a == b:
        return True
    for sep in ("-", "_", ".", " "):
        if a.startswith(b + sep) or b.startswith(a + sep):
            return True
    return False


def get_local_ip() -> str:
    """Prefer real physical LAN IPv4 over proxy TUN (198.18.x.x) or virtual adapters."""
    virtual_keywords = (
        "clash", "mihomo", "meta", "tun", "tap", "wintun",
        "vethernet", "wsl", "vmware", "virtualbox", "docker", "loopback",
    )
    candidates = []
    try:
        stats = psutil.net_if_stats()
        for iface, addrs in psutil.net_if_addrs().items():
            st = stats.get(iface)
            if st and not st.isup:
                continue
            low_name = iface.lower()
            is_virtual = any(k in low_name for k in virtual_keywords)
            for addr in addrs:
                if addr.family != socket.AF_INET:
                    continue
                ip = addr.address
                if ip.startswith(("127.", "169.254.", "198.18.", "198.19.", "0.")):
                    continue
                score = 0
                if not is_virtual:
                    score += 100
                if ip.startswith("192.168."):
                    score += 30
                elif ip.startswith("10."):
                    score += 20
                elif ip.startswith("172."):
                    score += 10
                if "wi-fi" in low_name or "wlan" in low_name or "ethernet" in low_name or "以太网" in low_name:
                    score += 15
                candidates.append((score, ip))
        if candidates:
            candidates.sort(key=lambda x: x[0], reverse=True)
            return candidates[0][1]
    except Exception:
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


class DiscoveryProtocol(asyncio.DatagramProtocol):
    def __init__(self, store: ConfigStore):
        self.store = store
        self.transport = None

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data: bytes, addr):
        try:
            msg = data.decode("utf-8", errors="ignore").strip()
            if msg in ("DROIDDECK_DISCOVER", "LX04DECK_DISCOVER"):
                srv = self.store.data.get("server", {})
                # Reply with the address the device can actually reach us on:
                # pick the local IP of the interface that received the datagram.
                reply_host = get_local_ip()
                try:
                    peer_ip = addr[0]
                    if peer_ip:
                        peer_obj = ipaddress.ip_address(peer_ip)
                        stats = psutil.net_if_stats()
                        matched_ip = None
                        for iface, addrs in psutil.net_if_addrs().items():
                            st = stats.get(iface)
                            if st is not None and not st.isup:
                                continue
                            low = iface.lower()
                            if any(tok in low for tok in ("docker", "veth", "virbr", "vmnet", "vboxnet", "wsl", "tun", "tap", "clash")):
                                continue
                            for a in addrs:
                                if a.family == socket.AF_INET and a.address and a.netmask and not a.address.startswith("127."):
                                    try:
                                        net = ipaddress.ip_interface(f"{a.address}/{a.netmask}").network
                                        if peer_obj in net:
                                            matched_ip = a.address
                                            break
                                    except ValueError:
                                        continue
                            if matched_ip:
                                break
                        if matched_ip:
                            reply_host = matched_ip
                except Exception:
                    pass
                reply = json.dumps(
                    {
                        "type": "DROIDDECK_OFFER" if msg == "DROIDDECK_DISCOVER" else "LX04DECK_OFFER",
                        "name": socket.gethostname() or srv.get("device_name") or "PC",
                        "host": reply_host,
                        "port": int(srv.get("port", 18191)),
                    },
                    ensure_ascii=False,
                ).encode("utf-8")
                if self.transport:
                    self.transport.sendto(reply, addr)
        except Exception:
            pass


class DeckServer:
    def __init__(self, store: ConfigStore):
        self.store = store
        self.monitor = SystemMonitor()
        self.media = MediaTracker()
        self.media.offset_sec = float(store.data.get("server", {}).get("lyric_offset", 0.55))
        self.weather = WeatherTracker(store.data.get("server", {}).get("weather_city", "北京"))
        self.agents = AgentBalanceTracker(store)
        self.notifications = NotificationTracker()
        self._pomo_total: int = 1500
        self._pomo_rem: float = 1500.0
        self._pomo_running: bool = False
        self._pomo_done: bool = False
        self._pomo_last_ts: float = 0.0
        self._last_pushed_cover_id = ""
        self.scrcpy = ScrcpyManager(store)
        self.clients: Set[web.WebSocketResponse] = set()
        self.client_info: Dict[web.WebSocketResponse, Dict[str, Any]] = {}
        self.app = web.Application(middlewares=[self._auth_middleware])
        self._setup_routes()
        self._metrics_task: asyncio.Task | None = None
        self._lyric_task: asyncio.Task | None = None
        self._window_task: asyncio.Task | None = None
        self._notif_task: asyncio.Task | None = None
        self._auto_wake_task: asyncio.Task | None = None
        self._last_fg_app: str = ""
        self._last_fg_title: str = ""
        self._last_click_seq: int = 0
        self._last_click_app: str = ""
        self._in_auto_media: bool = False
        self._discovery_transport = None

    # ------------------------------------------------------------------
    # Access control
    # ------------------------------------------------------------------
    @staticmethod
    def _is_loopback(remote: str) -> bool:
        if not remote:
            return False
        if remote == "localhost":
            return True
        try:
            ip = ipaddress.ip_address(remote)
            if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
                ip = ip.ipv4_mapped
            return ip.is_loopback
        except ValueError:
            return False

    @staticmethod
    def _is_lan(remote: str) -> bool:
        if not remote:
            return False
        try:
            ip = ipaddress.ip_address(remote)
            if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
                ip = ip.ipv4_mapped
            return ip.is_loopback or (ip.is_private and not ip.is_multicast)
        except ValueError:
            return False

    def _allowed_host_ip(self, hostname: str) -> bool:
        if not hostname:
            return False
        h = hostname.strip().lower().strip("[]")
        if h in ("localhost", "127.0.0.1", "::1"):
            return True
        try:
            ip = ipaddress.ip_address(h)
            if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
                ip = ip.ipv4_mapped
            if ip.is_loopback:
                return True
            if ip.is_private and not ip.is_multicast:
                # Only accept IP literals that belong to a local interface (blocks DNS rebinding domains)
                for addrs in psutil.net_if_addrs().values():
                    for a in addrs:
                        if a.address and a.address.split("%", 1)[0].lower() == str(ip).lower():
                            return True
            return False
        except ValueError:
            # Allow the PC's own hostname (e.g. http://<hostname>:18191)
            local_name = (socket.gethostname() or "").strip().lower()
            return bool(local_name) and (h == local_name or h == local_name + ".local")

    def _origin_allowed(self, request: web.Request) -> bool:
        """Reject cross-site browser requests (CSRF / DNS rebinding / WebSocket hijack)."""
        origin = request.headers.get("Origin")
        if not origin:
            return True
        if origin == "null":
            return False
        try:
            o = urlparse(origin)
            if o.scheme not in ("http", "https"):
                return False
            host = request.headers.get("Host", "")
            # Must match exact Host (including port) AND Host must resolve to a valid local identity
            return bool(host) and o.netloc.lower() == host.lower() and self._allowed_host_ip(o.hostname or "")
        except Exception:
            return False

    def _token_ok(self, request: web.Request) -> bool:
        srv = self.store.data.get("server", {})
        if not srv.get("require_token", True):
            return True
        expected = str(srv.get("token") or "")
        if not expected:
            return True
        supplied = request.headers.get("X-DroidDeck-Token") or request.query.get("token") or ""
        return secrets.compare_digest(supplied, expected)

    @web.middleware
    async def _auth_middleware(self, request: web.Request, handler):
        path = request.path
        protected = path.startswith("/api/") or path == "/ws"
        if protected:
            if not self._origin_allowed(request):
                return web.json_response({"ok": False, "message": "cross-origin request rejected"}, status=403)
            remote = request.remote or ""
            trust_lan = bool(self.store.data.get("server", {}).get("trust_lan", True))
            if not self._is_loopback(remote) and not (trust_lan and self._is_lan(remote)) and not self._token_ok(request):
                return web.json_response({"ok": False, "message": "missing or invalid token"}, status=401)
            # Reject simple cross-site form/fetch bodies on write methods
            if request.method in ("POST", "PUT", "PATCH"):
                ct = (request.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                has_body = bool(request.content_length and request.content_length > 0)
                if (ct and ct != "application/json") or (has_body and not ct):
                    return web.json_response({"ok": False, "message": "Content-Type must be application/json"}, status=415)
        return await handler(request)

    def _setup_routes(self) -> None:
        static_dir = get_resource_dir() / "static"
        self.app.router.add_get("/", self._handle_index)
        self.app.router.add_get("/ws", self._handle_ws)
        self.app.router.add_get("/api/info", self._handle_info)
        self.app.router.add_get("/api/config", self._handle_get_config)
        self.app.router.add_put("/api/config", self._handle_put_config)
        self.app.router.add_post("/api/agents/refresh", self._handle_agents_refresh)
        self.app.router.add_post("/api/agents/demo", self._handle_agents_demo)
        self.app.router.add_get("/api/notifications/recent", self._handle_notifications_recent)
        self.app.router.add_post("/api/notifications/test", self._handle_notifications_test)
        self.app.router.add_get("/api/metrics", self._handle_metrics)
        self.app.router.add_get("/api/media/cover", self._handle_media_cover)
        self.app.router.add_post("/api/media/force-lyrics", self._handle_force_lyrics)
        self.app.router.add_post("/api/action/test", self._handle_test_action)
        self.app.router.add_post("/api/volume", self._handle_set_volume)
        self.app.router.add_post("/api/pomodoro", self._handle_pomodoro)
        self.app.router.add_post("/api/weather/locate", self._handle_weather_locate)
        self.app.router.add_post("/api/weather/city", self._handle_weather_city)
        self.app.router.add_get("/api/autostart", self._handle_get_autostart)
        self.app.router.add_post("/api/autostart", self._handle_set_autostart)

        self.app.router.add_get("/api/apps/running", self._handle_running_apps)
        self.app.router.add_get("/api/apps/installed", self._handle_installed_apps)
        self.app.router.add_get("/api/apps/foreground", self._handle_foreground_app)
        self.app.router.add_post("/api/apps/pick", self._handle_pick_app)
        self.app.router.add_post("/api/apps/extract-icon", self._handle_extract_icon)
        self.app.router.add_post("/api/icons/upload", self._handle_upload_icon)
        self.app.router.add_get("/api/icons/{name}", self._handle_get_icon)

        self.app.router.add_get("/api/adb/devices", self._handle_adb_devices)
        self.app.router.add_post("/api/adb/wifi-enable", self._handle_wifi_enable)
        self.app.router.add_post("/api/adb/wifi-connect", self._handle_wifi_connect)
        self.app.router.add_post("/api/adb/wifi-disconnect", self._handle_wifi_disconnect)
        self.app.router.add_post("/api/adb/usb-reverse", self._handle_usb_reverse)
        self.app.router.add_post("/api/adb/install-apk", self._handle_install_apk)
        self.app.router.add_post("/api/adb/launch-app", self._handle_launch_app)
        self.app.router.add_get("/api/device/apps", self._handle_device_apps)
        self.app.router.add_post("/api/device/apps/icons", self._handle_device_app_icons)
        self.app.router.add_get("/api/device/app-icon/{pkg}", self._handle_device_app_icon)
        self.app.router.add_post("/api/device/launch", self._handle_device_launch)
        self.app.router.add_get("/api/device/home", self._handle_get_device_home)
        self.app.router.add_post("/api/device/home", self._handle_device_home)
        self.app.router.add_post("/api/device/helper", self._handle_device_helper)

        self.app.router.add_get("/api/scrcpy/status", self._handle_scrcpy_status)
        self.app.router.add_post("/api/scrcpy/start", self._handle_scrcpy_start)
        self.app.router.add_post("/api/scrcpy/stop", self._handle_scrcpy_stop)

        if static_dir.exists():
            self.app.router.add_static("/static", str(static_dir))

    async def _handle_index(self, request: web.Request) -> web.StreamResponse:
        index_file = get_resource_dir() / "static" / "index.html"
        if index_file.exists():
            return web.FileResponse(
                index_file,
                headers={"Cache-Control": "no-store, no-cache, must-revalidate"},
            )
        return web.Response(text="DroidDeck Server Running", content_type="text/plain")

    async def _handle_info(self, request: web.Request) -> web.Response:
        srv = self.store.data.get("server", {})
        try:
            caps = backend.capabilities()
        except Exception:
            caps = {"session": "unknown"}
        return web.json_response(
            {
                "name": srv.get("device_name") or socket.gethostname(),
                "ip": get_local_ip(),
                "port": int(srv.get("port", 18191)),
                "clients": list(self.client_info.values()),
                "session": caps.get("session"),
                "capabilities": caps,
            }
        )

    async def _handle_get_config(self, request: web.Request) -> web.Response:
        return web.json_response(self.store.data)

    async def _handle_put_config(self, request: web.Request) -> web.Response:
        body = await request.json()
        if not isinstance(body, dict):
            return web.json_response({"ok": False, "message": "invalid config payload"}, status=400)
        # Preserve existing server.token if omitted/blank while require_token is enabled
        cur_srv = self.store.data.get("server", {})
        new_srv = body.get("server")
        if isinstance(new_srv, dict) and not str(new_srv.get("token") or "").strip():
            if new_srv.get("require_token", cur_srv.get("require_token", True)) and cur_srv.get("token"):
                new_srv["token"] = cur_srv["token"]
        saved = self.store.save(body)
        srv = saved.get("server", {})
        self.media.offset_sec = float(srv.get("lyric_offset", 0.55))
        self.weather.set_city(srv.get("weather_city", "北京"))
        asyncio.create_task(self.weather.maybe_refresh())
        self.agents.refresh_async()
        deck = saved.get("deck", {})
        await self.broadcast(
            {
                "type": "config",
                "deck": deck,
                "icons": collect_referenced_icons_b64(deck),
                "kiosk": bool(srv.get("kiosk_mode", False)),
                "offlineAgentSync": self._offline_agent_sync_payload(),
            }
        )
        return web.json_response({"ok": True, "config": saved})

    async def _handle_running_apps(self, request: web.Request) -> web.Response:
        loop = asyncio.get_running_loop()
        apps = await loop.run_in_executor(None, list_running_gui_apps)
        return web.json_response({"ok": True, "apps": apps})

    async def _handle_installed_apps(self, request: web.Request) -> web.Response:
        loop = asyncio.get_running_loop()
        apps = await loop.run_in_executor(None, list_installed_apps)
        return web.json_response({"ok": True, "apps": apps})

    async def _handle_foreground_app(self, request: web.Request) -> web.Response:
        return web.json_response({"app": self._last_fg_app, "title": self._last_fg_title})

    async def _handle_pick_app(self, request: web.Request) -> web.Response:
        import os
        loop = asyncio.get_running_loop()
        path = await loop.run_in_executor(None, pick_exe_via_dialog)
        if not path:
            return web.json_response({"ok": False, "cancelled": True})
        icon_name = await loop.run_in_executor(None, extract_icon_from_path, path)
        base = os.path.splitext(os.path.basename(path))[0]
        return web.json_response(
            {"ok": True, "path": path, "name": base, "icon_image": icon_name or ""}
        )

    async def _handle_extract_icon(self, request: web.Request) -> web.Response:
        body = await request.json()
        path = (body.get("path") or "").strip().strip('"')
        loop = asyncio.get_running_loop()
        icon_name = await loop.run_in_executor(None, extract_icon_from_path, path)
        return web.json_response({"ok": bool(icon_name), "icon_image": icon_name or ""})

    async def _handle_upload_icon(self, request: web.Request) -> web.Response:
        import base64
        body = await request.json()
        data_url = (body.get("data_url") or "").strip()
        if "," in data_url:
            data_url = data_url.split(",", 1)[1]
        try:
            raw = base64.b64decode(data_url)
        except Exception:
            return web.json_response({"ok": False, "message": "图片数据无效"})
        fname = save_uploaded_icon(raw)
        if not fname:
            return web.json_response({"ok": False, "message": "无法解析图片格式"})
        return web.json_response({"ok": True, "icon_image": fname})

    async def _handle_get_icon(self, request: web.Request) -> web.StreamResponse:
        import os
        name = os.path.basename(request.match_info.get("name", ""))
        p = get_icons_dir() / name
        if p.exists() and p.is_file():
            return web.FileResponse(p)
        return web.Response(status=404)

    def _media_lite(self) -> Dict[str, Any]:
        m = dict(self.media.latest)
        m.pop("cover_b64", None)
        return m

    def _pomodoro_snapshot(self) -> Dict[str, Any]:
        import time
        now = time.monotonic()
        if self._pomo_running:
            dt = max(0.0, now - self._pomo_last_ts)
            self._pomo_last_ts = now
            self._pomo_rem = max(0.0, self._pomo_rem - dt)
            if self._pomo_rem <= 0.0:
                self._pomo_running = False
                self._pomo_done = True
        rem_i = int(round(self._pomo_rem))
        mins, secs = divmod(rem_i, 60)
        prog = int(round(100.0 * (1.0 - (self._pomo_rem / max(1, self._pomo_total)))))
        return {
            "running": self._pomo_running,
            "done": self._pomo_done,
            "remaining": rem_i,
            "total": self._pomo_total,
            "text": f"{mins:02d}:{secs:02d}",
            "progress": max(0, min(100, prog)),
            "state": "done" if self._pomo_done else ("running" if self._pomo_running else ("paused" if rem_i < self._pomo_total else "idle")),
        }

    def _apply_pomodoro_cmd(self, cmd: str) -> str:
        import time
        c = (cmd or "toggle").strip().lower()
        self._pomodoro_snapshot()
        if c == "toggle":
            if self._pomo_done or self._pomo_rem <= 0:
                self._pomo_rem = float(self._pomo_total)
                self._pomo_done = False
                self._pomo_running = True
                self._pomo_last_ts = time.monotonic()
                return "番茄钟已重新开始"
            self._pomo_running = not self._pomo_running
            self._pomo_last_ts = time.monotonic()
            return "番茄专注中" if self._pomo_running else "番茄钟已暂停"
        if c == "reset":
            self._pomo_running = False
            self._pomo_done = False
            self._pomo_rem = float(self._pomo_total)
            return "番茄钟已重置"
        if c.startswith("preset_"):
            try:
                mins = max(1, min(120, int(c.split("_", 1)[1])))
                self._pomo_total = mins * 60
                self._pomo_rem = float(self._pomo_total)
                self._pomo_running = False
                self._pomo_done = False
                return f"番茄钟已设为 {mins} 分钟"
            except Exception:
                pass
        return "已更新番茄钟"

    def _offline_agent_sync_payload(self) -> Dict[str, Any]:
        srv = self.store.data.get("server", {})
        if not bool(srv.get("sync_agent_keys_offline", False)):
            return {"enabled": False, "providers": []}
        items = []
        for c in (self.store.data.get("agents") or []):
            if not isinstance(c, dict) or c.get("enabled") is False:
                continue
            key = str(c.get("api_key") or "").strip()
            if not key:
                continue
            items.append(
                {
                    "id": str(c.get("id") or ""),
                    "name": str(c.get("name") or ""),
                    "provider": str(c.get("provider") or "deepseek").strip().lower(),
                    "base_url": str(c.get("base_url") or "").strip(),
                    "currency": str(c.get("currency") or "").strip().upper(),
                    "api_key": key,
                }
            )
        return {"enabled": True, "providers": items}

    def _full_metrics(self) -> Dict[str, Any]:
        data = dict(self.monitor.latest)
        data["media"] = self._media_lite()
        data["weather"] = self.weather.latest
        data["pomodoro"] = self._pomodoro_snapshot()
        data["agents"] = self.agents.latest
        return data

    async def _handle_agents_refresh(self, request: web.Request) -> web.Response:
        loop = asyncio.get_running_loop()
        snap = await loop.run_in_executor(None, self.agents.refresh_sync)
        await self._broadcast_metrics()
        return web.json_response({"ok": True, "agents": snap})

    async def _handle_agents_demo(self, request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:
            body = {}
        action = str(body.get("action") or "tick").strip().lower()
        if action == "toggle":
            snap = self.agents.set_demo_mode(bool(body.get("enabled", True)))
        else:
            snap = self.agents.simulate_demo_tick()
        await self._broadcast_metrics()
        return web.json_response({"ok": True, "agents": snap})

    async def _handle_metrics(self, request: web.Request) -> web.Response:
        return web.json_response(self._full_metrics())

    async def _handle_pomodoro(self, request: web.Request) -> web.Response:
        body = await request.json()
        msg = self._apply_pomodoro_cmd(body.get("cmd", "toggle"))
        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
        return web.json_response({"ok": True, "message": msg, "pomodoro": self._pomodoro_snapshot()})

    async def _handle_weather_locate(self, request: web.Request) -> web.Response:
        loop = asyncio.get_running_loop()
        loc = await loop.run_in_executor(None, detect_location_sync)
        if not loc:
            return web.json_response({"ok": False, "message": "自动定位失败，请检查网络或手动输入城市名"})
        city, lat, lon = loc
        res = await loop.run_in_executor(None, fetch_weather_by_coords, lat, lon, city)
        self.weather.city = city
        if res:
            self.weather.latest = res
        self.store.data.setdefault("server", {})["weather_city"] = city
        self.store.save()
        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
        return web.json_response({"ok": True, "city": city, "weather": self.weather.latest, "message": f"已定位到「{city}」并更新天气"})

    async def _handle_weather_city(self, request: web.Request) -> web.Response:
        body = await request.json()
        city = (body.get("city") or "").strip()
        if not city:
            return web.json_response({"ok": False, "message": "请输入城市名称"})
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, fetch_weather_sync, city)
        if not res:
            return web.json_response({"ok": False, "message": f"未找到城市「{city}」，请尝试标准市名（如 上海/杭州）"})
        self.weather.city = res.get("city", city)
        self.weather.latest = res
        self.store.data.setdefault("server", {})["weather_city"] = self.weather.city
        self.store.save()
        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
        return web.json_response({"ok": True, "city": self.weather.city, "weather": res, "message": f"已切换天气城市为「{self.weather.city}」"})

    async def _handle_get_autostart(self, request: web.Request) -> web.Response:
        return web.json_response({"enabled": is_autostart_enabled()})

    async def _handle_set_autostart(self, request: web.Request) -> web.Response:
        body = await request.json()
        ok, msg = set_autostart(bool(body.get("enabled")))
        return web.json_response({"ok": ok, "enabled": is_autostart_enabled(), "message": msg})

    async def _handle_media_cover(self, request: web.Request) -> web.Response:
        import base64
        b64 = self.media.latest.get("cover_b64") or ""
        if not b64:
            return web.Response(status=404)
        return web.Response(body=base64.b64decode(b64), content_type="image/jpeg")

    async def _handle_force_lyrics(self, request: web.Request) -> web.Response:
        self.media.force_load_lyrics()
        return web.json_response({"ok": True})

    async def _handle_test_action(self, request: web.Request) -> web.Response:
        body = await request.json()
        action = body.get("action") or {}
        ok, msg = await asyncio.to_thread(execute_action, action)
        return web.json_response({"ok": ok, "message": msg})

    async def _handle_set_volume(self, request: web.Request) -> web.Response:
        body = await request.json()
        try:
            val = max(0, min(100, int(body.get("value", 50))))
        except (TypeError, ValueError):
            return web.json_response({"ok": False, "message": "无效的音量值"}, status=400)
        ok, actual = await asyncio.to_thread(set_system_volume, val)
        await asyncio.to_thread(self.monitor.sample)
        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
        return web.json_response({"ok": ok, "volume": actual})

    async def _handle_adb_devices(self, request: web.Request) -> web.Response:
        loop = asyncio.get_running_loop()
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        res = await loop.run_in_executor(None, self.scrcpy.list_devices, known_ips)
        return web.json_response(res)

    async def _handle_wifi_enable(self, request: web.Request) -> web.Response:
        body = await request.json()
        serial = str(body.get("serial", "") or "").strip()
        try:
            port = int(body.get("port", 5555))
        except (TypeError, ValueError):
            return web.json_response({"ok": False, "message": "无效的端口号"}, status=400)
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.enable_wifi_adb, serial, port)
        return web.json_response(res)

    async def _handle_wifi_connect(self, request: web.Request) -> web.Response:
        body = await request.json()
        ip = str(body.get("ip", "") or "").strip()
        try:
            port = int(body.get("port", 5555))
        except (TypeError, ValueError):
            return web.json_response({"ok": False, "message": "无效的端口号"}, status=400)
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.connect_wifi, ip, port)
        return web.json_response(res)

    async def _handle_wifi_disconnect(self, request: web.Request) -> web.Response:
        body = await request.json()
        serial = body.get("serial", "")
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.disconnect_wifi, serial)
        return web.json_response(res)

    async def _handle_usb_reverse(self, request: web.Request) -> web.Response:
        body = await request.json()
        serial = body.get("serial", "")
        pc_port = int(self.store.data.get("server", {}).get("port", 18191))
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.setup_usb_reverse, serial, pc_port)
        return web.json_response(res)

    async def _handle_install_apk(self, request: web.Request) -> web.Response:
        body = await request.json()
        serial = body.get("serial", "")
        apk_path = body.get("apk_path") or None
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.install_apk, serial, apk_path)
        return web.json_response(res)

    async def _handle_launch_app(self, request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:
            body = {}
        serial = (body or {}).get("serial", "")
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.launch_app, serial, known_ips)
        return web.json_response(res)

    async def _handle_device_apps(self, request: web.Request) -> web.Response:
        """Installed Android apps reported by the connected device(s)."""
        apps = []
        seen = set()
        for info in self.client_info.values():
            for a in info.get("apps") or []:
                key = (a.get("package"), a.get("activity"))
                if key in seen:
                    continue
                seen.add(key)
                apps.append(a)
        if not apps:
            # Fallback: ask ADB directly when the device has not reported its list.
            known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
            loop = asyncio.get_running_loop()
            res = await loop.run_in_executor(None, self.scrcpy.list_device_apps, "", known_ips)
            if res.get("ok"):
                apps = res.get("apps") or []
        apps.sort(key=lambda x: (x.get("label") or "").lower())
        return web.json_response({"ok": True, "apps": apps, "count": len(apps)})

    async def _handle_device_launch(self, request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:
            body = {}
        pkg = str((body or {}).get("package") or "").strip()
        act = str((body or {}).get("activity") or "").strip()
        serial = str((body or {}).get("serial") or "").strip()
        if not pkg:
            return web.json_response({"ok": False, "message": "缺少包名"})
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        loop = asyncio.get_running_loop()
        ok, msg = await loop.run_in_executor(None, self.scrcpy.launch_device_app, serial, pkg, act, known_ips)
        return web.json_response({"ok": ok, "message": msg})

    async def _handle_device_app_icons(self, request: web.Request) -> web.Response:
        """Pull real launcher icons from the connected device and cache them locally."""
        try:
            body = await request.json()
        except Exception:
            body = {}
        raw_packages = body.get("packages")
        packages = [str(p).strip() for p in raw_packages if isinstance(p, str) and str(p).strip()] if isinstance(raw_packages, list) else None
        force = bool(body.get("force", False))
        serial = str(body.get("serial") or "").strip()
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        meta = self.store.data.setdefault("device_app_icons", {})
        pinned = set(self.store.data.get("device_app_icons_pinned") or [])
        icons_dir = get_icons_dir()

        def _is_cached(pkg: str) -> bool:
            fname = meta.get(pkg)
            has_file = bool(fname) and (icons_dir / fname).exists()
            if pkg in pinned:
                return has_file
            return has_file

        if not packages:
            # Resolve device package list so caching still applies when `packages` is omitted
            dev_apps = []
            for info in self.client_info.values():
                for a in info.get("apps") or []:
                    if a.get("package"):
                        dev_apps.append(str(a["package"]))
            if dev_apps:
                packages = sorted(set(dev_apps))

        cached_pkgs = {}
        if packages:
            to_pull = []
            for pkg in packages:
                if not force and _is_cached(pkg):
                    cached_pkgs[pkg] = meta[pkg]
                elif pkg in pinned and meta.get(pkg) and (icons_dir / meta[pkg]).exists():
                    cached_pkgs[pkg] = meta[pkg]
                else:
                    to_pull.append(pkg)
            if not to_pull:
                return web.json_response({"ok": True, "icons": {}, "cached": cached_pkgs, "message": "图标均已缓存"})
            packages = to_pull
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.pull_app_icons, packages, serial, known_ips)
        saved = {}
        if res.get("ok"):
            for pkg, png in (res.get("icons") or {}).items():
                if pkg in pinned:
                    continue  # manual mapping (e.g. 米家 cyan glyph) wins
                fname = save_uploaded_icon(png)
                if fname:
                    meta[pkg] = fname
                    saved[pkg] = fname
            if saved:
                self.store.save()
        return web.json_response({"ok": bool(saved) or res.get("ok", False),
                                  "icons": saved,
                                  "cached": cached_pkgs,
                                  "message": res.get("message", "")})

    async def _handle_device_app_icon(self, request: web.Request) -> web.StreamResponse:
        pkg = request.match_info.get("pkg", "")
        meta = self.store.data.get("device_app_icons") or {}
        fname = meta.get(pkg)
        if fname:
            p = get_icons_dir() / fname
            if p.exists():
                return web.FileResponse(p, headers={"Cache-Control": "no-store"})
        return web.Response(status=404)

    async def _handle_get_device_home(self, request: web.Request) -> web.Response:
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.get_device_home, "", known_ips)
        return web.json_response(res)

    async def _handle_device_home(self, request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:
            body = {}
        enable = bool((body or {}).get("enabled", True))
        serial = str((body or {}).get("serial") or "").strip()
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.set_device_home, serial, enable, known_ips)
        return web.json_response(res)

    async def _handle_device_helper(self, request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:
            body = {}
        serial = str((body or {}).get("serial") or "").strip()
        known_ips = [info.get("remote", "") for info in self.client_info.values() if info.get("remote")]
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.ensure_launch_helper, serial, known_ips)
        return web.json_response(res)

    async def _handle_scrcpy_status(self, request: web.Request) -> web.Response:
        return web.json_response(self.scrcpy.status())

    async def _handle_scrcpy_start(self, request: web.Request) -> web.Response:
        body = await request.json()
        serial = body.get("serial", "")
        options = body.get("options") or {}
        loop = asyncio.get_running_loop()
        res = await loop.run_in_executor(None, self.scrcpy.start_scrcpy, serial, options)
        return web.json_response(res)

    async def _handle_scrcpy_stop(self, request: web.Request) -> web.Response:
        res = await asyncio.to_thread(self.scrcpy.stop_scrcpy)
        return web.json_response(res)

    async def _handle_ws(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=15)
        await ws.prepare(request)
        self.clients.add(ws)
        peer = request.remote or "unknown"
        self.client_info[ws] = {"remote": peer, "device": "安卓设备", "model": "", "android": "", "screen": ""}

        try:
            init_metrics = self._full_metrics()
            deck = self.store.data.get("deck", {})
            await ws.send_json(
                {
                    "type": "init",
                    "serverName": self.store.data.get("server", {}).get("device_name", "PC"),
                    "deck": deck,
                    "icons": collect_referenced_icons_b64(deck),
                    "metrics": init_metrics,
                    "kiosk": bool(self.store.data.get("server", {}).get("kiosk_mode", False)),
                    "offlineAgentSync": self._offline_agent_sync_payload(),
                }
            )
            if self.media.latest.get("cover_b64"):
                await ws.send_json(
                    {
                        "type": "media_cover",
                        "cover_id": self.media.latest.get("cover_id", ""),
                        "cover_b64": self.media.latest.get("cover_b64", ""),
                    }
                )
            # Device views (page / fullscreen media) are changed only by a real
            # mouse click on the PC, so a freshly connected device keeps whatever
            # it is currently showing and nothing is pushed here.
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        payload = json.loads(msg.data)
                    except Exception:
                        continue
                    mtype = payload.get("type")
                    if mtype == "hello":
                        info = {
                            "remote": peer,
                            "device": payload.get("device", "安卓设备"),
                            "model": payload.get("model", ""),
                            "android": payload.get("android", ""),
                            "screen": payload.get("screen", ""),
                        }
                        apps = payload.get("apps")
                        if isinstance(apps, list):
                            info["apps"] = [
                                {
                                    "package": str(a.get("package") or ""),
                                    "activity": str(a.get("activity") or ""),
                                    "label": str(a.get("label") or ""),
                                }
                                for a in apps
                                if isinstance(a, dict) and a.get("package")
                            ]
                        instance = str(payload.get("instance") or "")
                        if instance:
                            info["instance"] = instance
                            # The same app instance should only ever hold one
                            # socket: drop a stale duplicate from an older
                            # process/connection that never got closed.
                            for other, other_info in list(self.client_info.items()):
                                if other is ws or other_info.get("instance") != instance:
                                    continue
                                if other_info.get("remote") != peer:
                                    continue
                                self.clients.discard(other)
                                self.client_info.pop(other, None)
                                try:
                                    await other.close(code=4001, message=b"superseded")
                                except Exception:
                                    pass
                        self.client_info[ws] = info
                        if peer and not self._is_loopback(peer) and peer != "unknown":
                            cur_last = (self.store.data.get("scrcpy", {}).get("last_wifi_ip") or "").strip()
                            if cur_last != peer:
                                self.store.data.setdefault("scrcpy", {})["last_wifi_ip"] = peer
                                self.store.save()
                            loop = asyncio.get_running_loop()
                            loop.run_in_executor(None, self.scrcpy.auto_connect_known_ips, [peer])
                            loop.run_in_executor(None, self.scrcpy.ensure_launch_helper, "", [peer])
                    elif mtype == "launch_app":
                        pkg = str(payload.get("package") or "").strip()
                        act = str(payload.get("activity") or "").strip()
                        if not pkg:
                            await ws.send_json({"type": "ack", "ok": False, "message": "缺少包名"})
                        else:
                            try:
                                ok, msg = await asyncio.to_thread(
                                    self.scrcpy.launch_device_app, "", pkg, act, [peer]
                                )
                            except Exception as exc:
                                ok, msg = False, f"启动失败: {exc}"
                            await ws.send_json({"type": "ack", "ok": ok, "message": msg})
                    elif mtype == "trigger":
                        btn_id = payload.get("buttonId", "")
                        btn = self.store.find_button(btn_id)
                        if btn and btn.get("action"):
                            act = btn.get("action") or {}
                            akind = (act.get("kind") or "").lower()
                            if akind == "client":
                                await ws.send_json(
                                    {
                                        "type": "client_action",
                                        "value": act.get("value", ""),
                                    }
                                )
                            elif akind == "folder":
                                await ws.send_json(
                                    {
                                        "type": "open_folder",
                                        "pageId": act.get("value", ""),
                                    }
                                )
                            elif akind == "media":
                                ok, text = await self._exec_media_cmd(act.get("value", ""))
                                await ws.send_json(
                                    {
                                        "type": "ack",
                                        "buttonId": btn_id,
                                        "ok": ok,
                                        "message": text,
                                    }
                                )
                            else:
                                ok, text = execute_action(act)
                                await ws.send_json(
                                    {
                                        "type": "ack",
                                        "buttonId": btn_id,
                                        "ok": ok,
                                        "message": text,
                                    }
                                )
                    elif mtype == "media_cmd":
                        cmd = (payload.get("cmd") or "").strip()
                        if cmd in ("prev", "play_pause", "next", "mute", "stop"):
                            ok, text = await self._exec_media_cmd(cmd)
                            await ws.send_json({"type": "ack", "ok": ok, "message": text})
                        elif cmd == "seek_back":
                            ok, text = execute_action({"kind": "hotkey", "value": "left"})
                            await ws.send_json({"type": "ack", "ok": ok, "message": "快退" if ok else text})
                        elif cmd == "seek_fwd":
                            ok, text = execute_action({"kind": "hotkey", "value": "right"})
                            await ws.send_json({"type": "ack", "ok": ok, "message": "快进" if ok else text})
                        elif cmd == "toggle_fullscreen":
                            ok, text = execute_action({"kind": "hotkey", "value": "f"})
                            await ws.send_json({"type": "ack", "ok": ok, "message": "切换全屏" if ok else text})
                        elif cmd == "force_lyrics":
                            self.media.force_load_lyrics()
                    elif mtype == "set_volume":
                        try:
                            val = max(0, min(100, int(payload.get("value", 50))))
                        except (TypeError, ValueError):
                            continue
                        ok, actual = await asyncio.to_thread(set_system_volume, val)
                        if not ok and backend.capabilities().get("session") == "headless":
                            await ws.send_json({"type": "ack", "ok": False, "message": "无头模式不支持音量控制"})
                        await asyncio.to_thread(self.monitor.sample)
                        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
                    elif mtype == "pomodoro_cmd":
                        msg_txt = self._apply_pomodoro_cmd(payload.get("cmd", "toggle"))
                        await ws.send_json({"type": "ack", "ok": True, "message": msg_txt})
                        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
                    elif mtype == "move_widget":
                        page_id = payload.get("pageId", "")
                        btn_id = payload.get("buttonId", "")
                        try:
                            t_row = int(payload.get("targetRow", 0))
                            t_col = int(payload.get("targetCol", 0))
                            swap_id = payload.get("swapButtonId", "")
                            s_row = int(payload.get("swapRow", 0))
                            s_col = int(payload.get("swapCol", 0))
                        except (TypeError, ValueError):
                            continue
                        updated = False
                        deck_obj = self.store.data.get("deck", {})
                        def_rows = int(deck_obj.get("rows", 3))
                        def_cols = int(deck_obj.get("cols", 6))
                        for p in deck_obj.get("pages", []):
                            if p.get("id") == page_id:
                                p_rows = int(p.get("rows") or def_rows)
                                p_cols = int(p.get("cols") or def_cols)
                                for b in p.get("buttons", []):
                                    if b.get("id") == btn_id:
                                        rs = max(1, int(b.get("rowSpan", 1) or 1))
                                        cs = max(1, int(b.get("colSpan", 1) or 1))
                                        b["row"] = max(0, min(max(0, p_rows - rs), t_row))
                                        b["col"] = max(0, min(max(0, p_cols - cs), t_col))
                                        updated = True
                                    elif swap_id and b.get("id") == swap_id:
                                        rs = max(1, int(b.get("rowSpan", 1) or 1))
                                        cs = max(1, int(b.get("colSpan", 1) or 1))
                                        b["row"] = max(0, min(max(0, p_rows - rs), s_row))
                                        b["col"] = max(0, min(max(0, p_cols - cs), s_col))
                                break
                        if updated:
                            self.store.save()
                            deck = self.store.data.get("deck", {})
                            await self.broadcast(
                                {
                                    "type": "config",
                                    "deck": deck,
                                    "icons": collect_referenced_icons_b64(deck),
                                    "kiosk": bool(self.store.data.get("server", {}).get("kiosk_mode", False)),
                                }
                            )
                    elif mtype == "delete_widget":
                        page_id = payload.get("pageId", "")
                        btn_id = payload.get("buttonId", "")
                        removed = False
                        for p in self.store.data.get("deck", {}).get("pages", []):
                            if p.get("id") == page_id:
                                before = len(p.get("buttons", []))
                                p["buttons"] = [b for b in p.get("buttons", []) if b.get("id") != btn_id]
                                removed = len(p["buttons"]) != before
                                break
                        if removed:
                            self.store.save()
                            deck = self.store.data.get("deck", {})
                            await self.broadcast(
                                {
                                    "type": "config",
                                    "deck": deck,
                                    "icons": collect_referenced_icons_b64(deck),
                                    "kiosk": bool(self.store.data.get("server", {}).get("kiosk_mode", False)),
                                }
                            )
                    elif mtype == "ping":
                        await ws.send_json({"type": "pong"})
        finally:
            self.clients.discard(ws)
            self.client_info.pop(ws, None)
        return ws

    async def _exec_media_cmd(self, cmd: str):
        """Prefer WinRT SMTC direct session control (works inside fullscreen/admin games), fallback to SendInput/pycaw."""
        c = (cmd or "").strip().lower()
        if c in ("play_pause", "next", "prev", "stop"):
            ok, msg = await self.media.control_session(c)
            if ok:
                return True, msg
        ok, msg = await asyncio.to_thread(execute_action, {"kind": "media", "value": cmd})
        if c in ("mute", "vol_up", "vol_down"):
            # Push the new volume/muted state immediately so the device slider
            # reflects mute right away instead of waiting for the next sample.
            try:
                await asyncio.to_thread(self.monitor.sample)
                await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})
            except Exception:
                pass
        return ok, msg

    async def broadcast(self, payload: Dict[str, Any]) -> None:
        if not self.clients:
            return
        dead = []
        for ws in list(self.clients):
            try:
                await ws.send_json(payload)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.clients.discard(ws)
            self.client_info.pop(ws, None)

    async def _broadcast_metrics(self) -> None:
        if not self.clients:
            return
        await self.broadcast({"type": "metrics", "metrics": self._full_metrics()})

    async def _metrics_loop(self) -> None:
        while True:
            try:
                await asyncio.to_thread(self.monitor.sample)
                media_state = await self.media.poll()
                asyncio.create_task(self.weather.maybe_refresh())
                metrics = self._full_metrics()
                if self.clients:
                    await self.broadcast({"type": "metrics", "metrics": metrics})
                    cid = media_state.get("cover_id") or ""
                    if cid and cid != self._last_pushed_cover_id and media_state.get("cover_b64"):
                        self._last_pushed_cover_id = cid
                        await self.broadcast(
                            {
                                "type": "media_cover",
                                "cover_id": cid,
                                "cover_b64": media_state.get("cover_b64", ""),
                            }
                        )
            except Exception:
                pass
            await asyncio.sleep(1.0)

    async def _lyric_loop(self) -> None:
        while True:
            try:
                if self.clients:
                    delta = self.media.fast_tick()
                    if delta:
                        await self.broadcast(delta)
            except Exception:
                pass
            await asyncio.sleep(0.10)

    def _match_bound_page(self, app_name: str) -> str:
        pages = self.store.data.get("deck", {}).get("pages", []) or []
        for p in pages:
            binds = p.get("bind_apps") or []
            if isinstance(binds, str):
                binds = [x.strip() for x in binds.split(",") if x.strip()]
            for b in binds:
                if _app_matches(b, app_name):
                    return str(p.get("id", "") or "")
        return ""

    async def _window_loop(self) -> None:
        while True:
            try:
                app_name, win_title = get_foreground_app()
                click_seq = get_click_seq()
                # A physical mouse click is the switch signal: merely showing or
                # restoring a window on the PC must not change the device page.
                click_changed = click_seq > self._last_click_seq
                if click_seq != self._last_click_seq:
                    self._last_click_seq = click_seq
                if click_changed:
                    # Let the compositor finish handling the click (focus may move
                    # to the clicked window) before deciding which page to show.
                    await asyncio.sleep(0.12)
                    app_name, win_title = get_foreground_app()
                    # A click that lands outside the active window (taskbar, panel,
                    # desktop, another window's title bar) may change the active
                    # window as a side effect — e.g. minimizing a fullscreen
                    # browser reveals the app behind it. Such a click was not on
                    # the newly active window, so it must not switch pages.
                    if app_name and not is_click_inside_foreground_window():
                        app_name, win_title = "", ""
                if app_name:
                    self._last_fg_app = app_name
                    self._last_fg_title = win_title
                    srv_cfg = self.store.data.get("server", {})
                    auto_enabled = bool(srv_cfg.get("auto_switch_pages", True))
                    matched_id = self._match_bound_page(app_name)

                    media_apps = srv_cfg.get("media_auto_apps") or []
                    if isinstance(media_apps, str):
                        media_apps = [x.strip() for x in media_apps.split(",") if x.strip()]
                    matched_media = any(_app_matches(b, app_name) for b in media_apps)

                    # Every device view change (page switch and media overlay)
                    # is edge-triggered by clicking into a *different* app window.
                    # Repeated clicks inside the same app leave manual page/overlay
                    # changes made on the device untouched. Clicking the taskbar or
                    # desktop (app_name cleared above) does not reset _last_click_app.
                    if auto_enabled and self.clients and click_changed:
                        app_key = app_name.strip().lower()
                        if app_key != self._last_click_app:
                            self._last_click_app = app_key
                            # 1) Selected media apps -> fullscreen media overlay
                            if matched_media:
                                self._in_auto_media = True
                                await self.broadcast(
                                    {
                                        "type": "client_action",
                                        "value": "fullscreen_media",
                                        "app": app_name,
                                    }
                                )
                            elif self._in_auto_media:
                                self._in_auto_media = False
                                await self.broadcast(
                                    {
                                        "type": "client_action",
                                        "value": "exit_fullscreen",
                                    }
                                )

                            # 2) Page binding: only the newly clicked bound app's page.
                            if matched_id:
                                await self.broadcast(
                                    {
                                        "type": "switch_page",
                                        "pageId": matched_id,
                                        "app": app_name,
                                    }
                                )
            except Exception:
                pass
            await asyncio.sleep(0.45)

    async def _handle_notifications_recent(self, request: web.Request) -> web.Response:
        return web.json_response({"ok": True, "recent": self.notifications.recent})

    async def _handle_notifications_test(self, request: web.Request) -> web.Response:
        item = self.notifications.make_test_notification(self.store.data)
        if self.clients:
            await self.broadcast(item)
        return web.json_response({"ok": True, "notification": item, "recent": self.notifications.recent})

    async def _notification_loop(self) -> None:
        while True:
            try:
                fresh = await asyncio.to_thread(self.notifications.poll_new, self.store.data)
                if fresh and self.clients:
                    for item in fresh:
                        await self.broadcast(item)
            except Exception:
                pass
            await asyncio.sleep(0.9)

    async def _auto_wake_loop(self) -> None:
        """On PC startup, gently retry waking & launching DroidDeck on paired USB/Wi-Fi Android device."""
        await asyncio.sleep(2.5)
        for _ in range(10):
            try:
                if not self.store.data.get("server", {}).get("auto_wake_device", False):
                    return
                if self.clients:
                    return
                res = await asyncio.to_thread(self.scrcpy.launch_app, "")
                if res.get("ok"):
                    # Wait briefly to confirm WebSocket connects
                    await asyncio.sleep(4.5)
                    if self.clients:
                        return
            except Exception:
                pass
            await asyncio.sleep(5.0)

    async def start(self) -> web.AppRunner:
        try:
            backend.init()
        except Exception:
            pass
        srv_cfg = self.store.data.setdefault("server", {})
        if not srv_cfg.get("token"):
            srv_cfg["token"] = secrets.token_urlsafe(24)
            self.store.save()
        loop = asyncio.get_running_loop()
        disc_port = int(self.store.data.get("server", {}).get("discovery_port", 18192))
        try:
            self._discovery_transport, _ = await loop.create_datagram_endpoint(
                lambda: DiscoveryProtocol(self.store),
                local_addr=("0.0.0.0", disc_port),
            )
        except Exception:
            self._discovery_transport = None

        self._metrics_task = asyncio.create_task(self._metrics_loop())
        self._lyric_task = asyncio.create_task(self._lyric_loop())
        self._window_task = asyncio.create_task(self._window_loop())
        self._notif_task = asyncio.create_task(self._notification_loop())
        if self.store.data.get("server", {}).get("auto_wake_device", False):
            self._auto_wake_task = asyncio.create_task(self._auto_wake_loop())
        runner = web.AppRunner(self.app)
        await runner.setup()
        port = int(self.store.data.get("server", {}).get("port", 18191))
        bind_host = str(self.store.data.get("server", {}).get("bind_host", "0.0.0.0") or "0.0.0.0")
        site = web.TCPSite(runner, bind_host, port)
        await site.start()
        loop.run_in_executor(None, self.scrcpy.ensure_usb_reverse_auto, port)
        return runner

    async def stop(self, runner: web.AppRunner) -> None:
        self.scrcpy.stop_scrcpy()
        tasks = [t for t in (
            self._metrics_task,
            self._lyric_task,
            self._window_task,
            self._notif_task,
            self._auto_wake_task,
        ) if t]
        for t in tasks:
            t.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        try:
            self.notifications.stop()
        except Exception:
            pass
        if self._discovery_transport:
            self._discovery_transport.close()
        for ws in list(self.clients):
            try:
                await ws.close()
            except Exception:
                pass
        try:
            backend.shutdown()
        except Exception:
            pass
        await runner.cleanup()
