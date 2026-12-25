from __future__ import annotations

import threading
import time
from collections import deque
from datetime import datetime
from typing import Any, Deque, Dict

import psutil

from actions import get_system_volume
from platforms import backend

CN_WEEKDAYS = ["星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"]


def _fmt_speed(bytes_per_sec: float) -> str:
    if bytes_per_sec >= 1024 * 1024:
        return f"{bytes_per_sec / (1024 * 1024):.1f} MB/s"
    if bytes_per_sec >= 1024:
        return f"{bytes_per_sec / 1024:.0f} KB/s"
    return f"{bytes_per_sec:.0f} B/s"


class SystemMonitor:
    def __init__(self) -> None:
        psutil.cpu_percent(interval=None)
        self._last_net = psutil.net_io_counters()
        self._last_time = time.monotonic()
        self._cpu_hist: Deque[int] = deque([18] * 24, maxlen=24)
        self._mem_hist: Deque[int] = deque([40] * 24, maxlen=24)
        self._gpu_percent: float = 0.0
        threading.Thread(target=self._gpu_loop, daemon=True).start()
        self.latest: Dict[str, Any] = self.sample()

    def _gpu_loop(self) -> None:
        while True:
            try:
                self._gpu_percent = float(backend.gpu_percent())
            except Exception:
                pass
            time.sleep(1.5)

    def sample(self) -> Dict[str, Any]:
        now = time.monotonic()
        dt = max(now - self._last_time, 0.2)
        cur_net = psutil.net_io_counters()

        down_bps = max(0.0, (cur_net.bytes_recv - self._last_net.bytes_recv) / dt)
        up_bps = max(0.0, (cur_net.bytes_sent - self._last_net.bytes_sent) / dt)

        self._last_net = cur_net
        self._last_time = now

        cpu = psutil.cpu_percent(interval=None)
        vm = psutil.virtual_memory()
        try:
            disk = psutil.disk_usage(backend.disk_root()).percent
        except Exception:
            disk = 0.0

        self._cpu_hist.append(int(round(cpu)))
        self._mem_hist.append(int(round(vm.percent)))

        vol, muted = get_system_volume()
        bat_pct = -1
        bat_charging = False
        try:
            bat = psutil.sensors_battery()
            if bat is not None and bat.percent is not None:
                bat_pct = max(0, min(100, int(round(bat.percent))))
                bat_charging = bool(bat.power_plugged)
        except Exception:
            pass
        now_dt = datetime.now()
        date_cn = f"{now_dt.month}月{now_dt.day}日{CN_WEEKDAYS[now_dt.weekday()]}"

        self.latest = {
            "cpu_percent": round(cpu, 1),
            "mem_percent": round(vm.percent, 1),
            "gpu_percent": round(self._gpu_percent, 1),
            "battery_percent": bat_pct,
            "battery_charging": bat_charging,
            "mem_used_gb": round(vm.used / (1024 ** 3), 1),
            "mem_total_gb": round(vm.total / (1024 ** 3), 1),
            "disk_percent": round(disk, 1),
            "net_down_bps": round(down_bps),
            "net_up_bps": round(up_bps),
            "net_down_text": _fmt_speed(down_bps),
            "net_up_text": _fmt_speed(up_bps),
            "volume": vol,
            "muted": muted,
            "cpu_history": list(self._cpu_hist),
            "mem_history": list(self._mem_hist),
            "time_str": now_dt.strftime("%H:%M"),
            "sec_str": now_dt.strftime("%H:%M:%S"),
            "date_str": date_cn,
        }
        return self.latest
