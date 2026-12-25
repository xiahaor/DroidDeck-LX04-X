from __future__ import annotations

import atexit
import glob
import json
import os
import re
import shutil
import subprocess
import threading
import time
from typing import Dict, List, Optional, Tuple


def _read_text(path: str) -> str:
    try:
        with open(path) as f:
            return f.read().strip()
    except Exception:
        return ""

# ---------------------------------------------------------------------------
# DRM fdinfo engine utilisation (works for xe / i915 / amdgpu without tools)
# ---------------------------------------------------------------------------
_FDINFO_STATE = {"snap": None, "time": 0.0}
_FDINFO_LOCK = threading.Lock()

_CYCLE_RE = re.compile(r"drm-cycles-([A-Za-z0-9_]+):\s*(\d+)")
_TOTAL_RE = re.compile(r"drm-total-cycles-([A-Za-z0-9_]+):\s*(\d+)")
_ENGINE_RE = re.compile(r"drm-engine-([A-Za-z0-9_]+):\s*(\d+)")
_CLIENT_RE = re.compile(r"drm-client-id:\s*(\d+)")


def _fdinfo_snapshot() -> Dict[str, Dict[str, Tuple[int, int]]]:
    """Return {client_id: {engine: (busy_cycles, total_cycles)}}.

    Multiple file descriptors of the same DRM client report the same counters;
    keep the largest sample per (client, engine) to avoid double counting.
    """
    clients: Dict[str, Dict[str, Tuple[int, int]]] = {}
    for path in glob.glob("/proc/*/fdinfo/*"):
        try:
            with open(path, "r", errors="ignore") as f:
                text = f.read(4096)
        except Exception:
            continue
        if "drm-cycles-" not in text and "drm-engine-" not in text:
            continue
        cid_m = _CLIENT_RE.search(text)
        if not cid_m:
            continue
        cid = cid_m.group(1)
        busy: Dict[str, int] = {}
        total: Dict[str, int] = {}
        for m in _CYCLE_RE.finditer(text):
            busy[m.group(1)] = int(m.group(2))
        for m in _TOTAL_RE.finditer(text):
            total[m.group(1)] = int(m.group(2))
        for m in _ENGINE_RE.finditer(text):
            if m.group(1) not in busy:
                busy[m.group(1)] = int(m.group(2))
        if not busy:
            continue
        prev = clients.get(cid)
        if prev is None:
            clients[cid] = {k: (v, total.get(k, 0)) for k, v in busy.items()}
        else:
            for k, v in busy.items():
                pv = prev.get(k)
                if pv is None or v > pv[0]:
                    prev[k] = (v, total.get(k, pv[1] if pv else 0))
    return clients


def _fdinfo_percent() -> Optional[float]:
    """Sample DRM engine busy ratios via /proc fdinfo cycle counters.

    Keeps the previous snapshot in module state, so successive calls (>=0.2s
    apart) measure delta busy / delta total cycles summed over all clients.
    """
    now_t = time.monotonic()
    snap = _fdinfo_snapshot()
    with _FDINFO_LOCK:
        prev_snap = _FDINFO_STATE["snap"]
        prev_t = _FDINFO_STATE["time"]
        if not snap:
            return None
        if prev_snap is None:
            _FDINFO_STATE["snap"] = snap
            _FDINFO_STATE["time"] = now_t
            return 0.0
        if now_t - prev_t < 0.2:
            return None
        _FDINFO_STATE["snap"] = snap
        _FDINFO_STATE["time"] = now_t
    # Each client shares the same engine clock, so its busy share is
    # delta_busy / delta_total; sum the shares across clients to get the
    # fraction of time the engine was busy (like a GPU-utilization meter).
    shares: Dict[str, float] = {}
    for cid, engines in snap.items():
        prev_engines = prev_snap.get(cid) or {}
        for eng, (busy2, total2) in engines.items():
            pv = prev_engines.get(eng)
            if not pv:
                continue
            busy1, total1 = pv
            dtotal = total2 - total1
            if dtotal <= 0:
                continue
            dbusy = max(0, busy2 - busy1)
            shares[eng] = shares.get(eng, 0.0) + dbusy / dtotal
    if not shares:
        return 0.0
    return min(100.0, max(shares.values()) * 100.0)


# ---------------------------------------------------------------------------
# Intel GPU PMU via KDE's privileged helper (xe / i915 engine active ticks)
#
# fdinfo only sees DRM clients whose /proc fdinfo we may read; the compositor
# (kwin_wayland) is non-dumpable, so fdinfo under-reports by its share.  KDE's
# ksystemstats_xe_helper runs with CAP_PERFMON and reports whole-GPU engine
# busy ticks, matching what the desktop's System Monitor displays.
# ---------------------------------------------------------------------------
_PMU_STATE: Dict[str, object] = {
    "value": None,
    "updated": 0.0,
    "proc": None,
    "thread": None,
    "lock": threading.Lock(),
}
_PMU_HELPER_PATHS = (
    "/usr/lib/ksystemstats_xe_helper",
    "/usr/libexec/ksystemstats_xe_helper",
    "/usr/lib/ksystemstats_intel_helper",
    "/usr/libexec/ksystemstats_intel_helper",
)


def _intel_pci_address() -> str:
    for vendor in glob.glob("/sys/class/drm/card*/device/vendor"):
        if _read_text(vendor).lower().startswith("0x8086"):
            return os.path.basename(os.path.realpath(os.path.dirname(vendor)))
    return ""


def _pmu_helper_spec() -> Optional[List[str]]:
    pci = _intel_pci_address()
    if not pci:
        return None
    xe_present = bool(glob.glob(f"/sys/bus/event_source/devices/xe_{pci.replace(':', '_')}"))
    for path in _PMU_HELPER_PATHS:
        if not os.path.exists(path) or not os.access(path, os.X_OK):
            continue
        if "xe_helper" in path:
            if xe_present:
                return [path, pci]
        elif "intel_helper" in path and not xe_present:
            # Older i915 helper takes no PCI argument; it reads the global PMU.
            return [path]
    return None


def _pmu_reader_loop() -> None:
    while True:
        spec = _pmu_helper_spec()
        if not spec:
            time.sleep(10)
            continue
        proc = None
        try:
            proc = subprocess.Popen(
                spec,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                bufsize=1,
            )
            with _PMU_STATE["lock"]:
                _PMU_STATE["proc"] = proc
            for line in proc.stdout or []:
                m = re.search(r"Render\|(\d+)", line)
                if m:
                    with _PMU_STATE["lock"]:
                        _PMU_STATE["value"] = float(m.group(1))
                        _PMU_STATE["updated"] = time.monotonic()
        except Exception:
            pass
        finally:
            if proc is not None:
                try:
                    if proc.poll() is None:
                        proc.terminate()
                        proc.wait(timeout=1)
                except Exception:
                    try:
                        proc.kill()
                    except Exception:
                        pass
            with _PMU_STATE["lock"]:
                _PMU_STATE["proc"] = None
        time.sleep(2)


def _stop_pmu_helper() -> None:
    with _PMU_STATE["lock"]:
        proc = _PMU_STATE.get("proc")
    if proc is not None:
        try:
            proc.terminate()
        except Exception:
            pass


atexit.register(_stop_pmu_helper)


def _ensure_pmu_thread() -> None:
    with _PMU_STATE["lock"]:
        t = _PMU_STATE.get("thread")
        if isinstance(t, threading.Thread) and t.is_alive():
            return
        t = threading.Thread(target=_pmu_reader_loop, daemon=True, name="DroidDeckIntelPMU")
        _PMU_STATE["thread"] = t
        t.start()


def _intel_pmu_percent() -> Optional[float]:
    """Whole-GPU Intel render utilisation from KDE's CAP_PERFMON helper."""
    if not _intel_pci_address():
        return None
    _ensure_pmu_thread()
    with _PMU_STATE["lock"]:
        value = _PMU_STATE.get("value")
        updated = float(_PMU_STATE.get("updated") or 0.0)
    if value is None or time.monotonic() - updated > 4.0:
        return None
    return max(0.0, min(100.0, float(value)))


def _nvidia_smi_percent() -> Optional[float]:
    if not shutil.which("nvidia-smi"):
        return None
    try:
        p = subprocess.run(
            ["nvidia-smi", "--query-gpu=utilization.gpu", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=3,
        )
        line = (p.stdout or "").strip().splitlines()[0].strip()
        return max(0.0, min(100.0, float(line)))
    except Exception:
        return None


def _amdgpu_sysfs_percent() -> Optional[float]:
    for card in sorted(glob.glob("/sys/class/drm/card*/device/gpu_busy_percent")):
        txt = _read_text(card)
        if txt:
            try:
                return max(0.0, min(100.0, float(txt)))
            except Exception:
                continue
    return None


def _has_intel_gpu() -> bool:
    for path in glob.glob("/sys/class/drm/card*/device/vendor"):
        if _read_text(path).lower().startswith("0x8086"):
            return True
    return False


def _nvtop_percent(vendor: Optional[str] = None) -> Optional[float]:
    """Read a JSON snapshot from nvtop (supports Intel/AMD/NVIDIA)."""
    if not shutil.which("nvtop"):
        return None
    try:
        p = subprocess.run(["nvtop", "-s"], capture_output=True, text=True, timeout=4)
        data = json.loads(p.stdout)
        devices = data if isinstance(data, list) else (data.get("devices") or [])
        vals: List[float] = []
        for dev in devices:
            if not isinstance(dev, dict):
                continue
            if vendor and str(dev.get("vendor", "")).lower() != vendor.lower():
                continue
            u = dev.get("gpu_util")
            if u is not None:
                s = str(u).strip().rstrip("%").strip()
                if s and s.lower() != "n/a":
                    vals.append(float(s))
        if vals:
            return max(0.0, min(100.0, max(vals)))
    except Exception:
        pass
    return None


def _intel_gpu_top_percent() -> Optional[float]:
    if not shutil.which("intel_gpu_top"):
        return None
    proc = None
    try:
        proc = subprocess.Popen(
            ["intel_gpu_top", "-J", "-s", "500"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
        )
        buf = ""
        dec = json.JSONDecoder()
        deadline = time.monotonic() + 2.0
        assert proc.stdout is not None
        while time.monotonic() < deadline:
            line = proc.stdout.readline()
            if not line:
                break
            buf += line
            idx = buf.find("{")
            if idx >= 0:
                try:
                    obj, _ = dec.raw_decode(buf[idx:])
                    engines = obj.get("engines") or {}
                    busy = [float(v.get("busy", 0.0)) for v in engines.values() if isinstance(v, dict)]
                    if busy:
                        return max(0.0, min(100.0, max(busy)))
                    break
                except json.JSONDecodeError:
                    continue
    except Exception:
        pass
    finally:
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=1.5)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=1.0)
                except Exception:
                    pass
    return None


def _intel_freq_estimate() -> Optional[float]:
    """Approximate Intel GPU load from active/max frequency when no counter is available."""
    vals: List[float] = []
    for act in glob.glob("/sys/class/drm/card*/device/tile*/gt*/freq*/act_freq"):
        maxf = os.path.join(os.path.dirname(act), "max_freq")
        a, m = _read_text(act), _read_text(maxf)
        try:
            if float(m) > 0:
                vals.append(min(100.0, float(a) / float(m) * 100.0))
        except Exception:
            continue
    for act in glob.glob("/sys/class/drm/card*/device/gt/gt*/rps_act_freq_mhz"):
        maxf = act.replace("rps_act_freq_mhz", "rps_max_freq_mhz")
        a, m = _read_text(act), _read_text(maxf)
        try:
            if float(m) > 0:
                vals.append(min(100.0, float(a) / float(m) * 100.0))
        except Exception:
            continue
    for act in glob.glob("/sys/class/drm/card*/gt_cur_freq_mhz"):
        maxf = act.replace("gt_cur_freq_mhz", "gt_max_freq_mhz")
        a, m = _read_text(act), _read_text(maxf)
        try:
            if float(m) > 0:
                vals.append(min(100.0, float(a) / float(m) * 100.0))
        except Exception:
            continue
    return max(vals) if vals else None


def gpu_percent() -> float:
    values: List[float] = []
    v = _nvidia_smi_percent()
    if v is not None:
        values.append(v)
    v = _amdgpu_sysfs_percent()
    if v is not None:
        values.append(v)
    if _has_intel_gpu() or not values:
        v = _intel_pmu_percent()
        if v is None:
            v = _fdinfo_percent()
        if v is None:
            v = _nvtop_percent("Intel" if _has_intel_gpu() else None)
        if v is None and _has_intel_gpu():
            v = _intel_gpu_top_percent()
        if v is None and _has_intel_gpu():
            v = _intel_freq_estimate()
        if v is not None:
            values.append(v)
    return max(values) if values else 0.0


def disk_root() -> str:
    return "/"
