"""KDE Plasma (KWin) Wayland bridge for active-window and window-list access.

KWin exposes scripting through D-Bus.  We load a tiny persistent KWin script
that pushes window snapshots to our D-Bus service.  Window activation is done
by loading a short-lived KWin script that sets ``workspace.activeWindow``.
"""
from __future__ import annotations

import json
import os
import subprocess
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import psutil

_LOCK = threading.Lock()
_STATE: Dict[str, Any] = {
    "available": False,
    "active": None,
    "windows": [],
    "cursor": None,
    "updated": 0.0,
}
_STARTED = False
_AVAILABLE_CACHE = None
_LOOP = None
_LOOP_THREAD = None
_SERVICE_NAME = "org.droiddeck.LX04"
_SCRIPT_PLUGIN = "droiddeck_bridge"
_SCRIPT_PATH: Optional[str] = None
_SERVICE_REFS = None

_SCRIPT_BODY = r"""
(function () {
    var lastCursorSend = 0;
    function winObj(w) {
        var g = w.frameGeometry;
        return {
            pid: w.pid || 0,
            caption: w.caption || "",
            cls: w.resourceClass || "",
            id: String(w.internalId || ""),
            x: g ? g.x : 0,
            y: g ? g.y : 0,
            w: g ? g.width : 0,
            h: g ? g.height : 0
        };
    }
    function send() {
        var ws = workspace.windowList ? workspace.windowList() : workspace.clientList();
        var arr = [];
        for (var i = 0; i < ws.length; i++) {
            if (ws[i]) arr.push(winObj(ws[i]));
        }
        var a = workspace.activeWindow;
        var c = workspace.cursorPos;
        var payload = {active: a ? winObj(a) : null, windows: arr,
                       cursor: c ? {x: c.x, y: c.y} : null};
        callDBus("org.droiddeck.LX04", "/WindowBridge",
                 "org.droiddeck.LX04.WindowBridge", "Update", JSON.stringify(payload));
    }
    function sendCursor() {
        var now = Date.now();
        if (now - lastCursorSend < 80) return;
        lastCursorSend = now;
        var c = workspace.cursorPos;
        if (!c) return;
        callDBus("org.droiddeck.LX04", "/WindowBridge",
                 "org.droiddeck.LX04.WindowBridge", "UpdateCursor",
                 JSON.stringify({x: c.x, y: c.y}));
    }
    send();
    workspace.windowActivated.connect(send);
    workspace.windowAdded.connect(send);
    workspace.windowRemoved.connect(send);
    if (workspace.cursorPosChanged) {
        workspace.cursorPosChanged.connect(sendCursor);
    }
})();
"""


def _qdbus(method: str, *args: str) -> Optional[str]:
    """Call a method on org.kde.KWin /Scripting; returns stdout or None."""
    exe = "qdbus6" if _which("qdbus6") else ("qdbus" if _which("qdbus") else None)
    if not exe:
        return None
    try:
        p = subprocess.run(
            [exe, "org.kde.KWin", "/Scripting", method, *args],
            capture_output=True, text=True, timeout=5,
        )
        if p.returncode == 0:
            return p.stdout.strip()
    except Exception:
        pass
    return None


def _which(name: str) -> Optional[str]:
    for p in os.environ.get("PATH", "").split(os.pathsep):
        c = os.path.join(p, name)
        if os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    return None


class _BridgeObject:
    pass


def _start_service():
    """Start a Gio D-Bus service on its own GLib.MainContext thread."""
    global _LOOP, _LOOP_THREAD, _SERVICE_REFS
    from gi.repository import Gio, GLib

    introspection = Gio.DBusNodeInfo.new_for_xml(
        f"""
        <node>
          <interface name="org.droiddeck.LX04.WindowBridge">
            <method name="UpdateCursor"><arg name="payload" type="s" direction="in"/></method>
            <method name="Update"><arg name="payload" type="s" direction="in"/></method>
          </interface>
        </node>
        """
    )
    iface_info = introspection.lookup_interface("org.droiddeck.LX04.WindowBridge")

    def _on_method(_conn, _sender, _obj_path, _iface, method_name, params, invocation):
        try:
            payload = params.unpack()[0]
            data = json.loads(str(payload))
            if method_name == "UpdateCursor":
                with _LOCK:
                    _STATE["cursor"] = data
            elif method_name == "Update":
                with _LOCK:
                    _STATE["active"] = data.get("active")
                    _STATE["windows"] = data.get("windows") or []
                    cursor = data.get("cursor")
                    if cursor:
                        _STATE["cursor"] = cursor
                    _STATE["updated"] = time.monotonic()
        except Exception:
            pass
        invocation.return_value(None)

    ctx = GLib.MainContext()
    loop = GLib.MainLoop(ctx)
    _LOOP = loop
    ready = threading.Event()
    holder = {}

    def run():
        ctx.push_thread_default()
        owner_id = 0
        reg_id = 0
        conn = None
        try:
            conn = Gio.bus_get_sync(Gio.BusType.SESSION, None)
            reg_id = conn.register_object("/WindowBridge", iface_info, _on_method, None, None)
            owner_id = Gio.bus_own_name_on_connection(
                conn, _SERVICE_NAME, Gio.BusNameOwnerFlags.NONE, None, None
            )
            holder["conn"] = conn
            holder["reg_id"] = reg_id
            holder["owner_id"] = owner_id
            ready.set()
            loop.run()
        except Exception:
            ready.set()
        finally:
            if owner_id:
                try:
                    Gio.bus_unown_name(owner_id)
                except Exception:
                    pass
            if conn is not None and reg_id:
                try:
                    conn.unregister_object(reg_id)
                except Exception:
                    pass
            try:
                ctx.pop_thread_default()
            except Exception:
                pass

    t = threading.Thread(target=run, daemon=True, name="LX04KWinBridge")
    _LOOP_THREAD = t
    t.start()
    ready.wait(timeout=2.0)
    _SERVICE_REFS = (holder, loop)
    return _SERVICE_REFS


def query_wayland_available() -> bool:
    """KWin must own org.kde.KWin on the session bus."""
    global _AVAILABLE_CACHE
    if _AVAILABLE_CACHE is not None:
        return _AVAILABLE_CACHE
    try:
        p = subprocess.run(
            ["gdbus", "call", "--session", "--dest", "org.freedesktop.DBus",
             "--object-path", "/org/freedesktop/DBus", "--method",
             "org.freedesktop.DBus.NameHasOwner", "org.kde.KWin"],
            capture_output=True, text=True, timeout=2,
        )
        _AVAILABLE_CACHE = "(true,)" in (p.stdout or "")
        return _AVAILABLE_CACHE
    except Exception:
        _AVAILABLE_CACHE = False
        return False


def start() -> bool:
    global _STARTED, _SCRIPT_PATH
    if _STARTED:
        return bool(_STATE["available"])
    with _LOCK:
        if _STARTED:
            return bool(_STATE["available"])
        _STARTED = True
    if not query_wayland_available():
        return False
    try:
        _start_service()
        cache = Path(os.path.expanduser("~")) / ".cache" / "droiddeck"
        cache.mkdir(parents=True, exist_ok=True)
        script = cache / "kwin_bridge.js"
        script.write_text(_SCRIPT_BODY, encoding="utf-8")
        _SCRIPT_PATH = str(script)
        # Unload a stale copy from an earlier crashed run, then load fresh.
        _qdbus("unloadScript", _SCRIPT_PLUGIN)
        _qdbus("loadScript", _SCRIPT_PATH, _SCRIPT_PLUGIN)
        _qdbus("start")
        # Give KWin a moment to send the initial snapshot.
        deadline = time.time() + 2.0
        while time.time() < deadline:
            with _LOCK:
                if _STATE["updated"] > 0:
                    _STATE["available"] = True
                    return True
            time.sleep(0.05)
        with _LOCK:
            _STATE["available"] = True
        return True
    except Exception:
        with _LOCK:
            _STARTED = False
            _STATE["available"] = False
        return False


def stop() -> None:
    global _STARTED, _LOOP, _LOOP_THREAD, _SERVICE_REFS
    _qdbus("unloadScript", _SCRIPT_PLUGIN)
    loop = _LOOP
    thread = _LOOP_THREAD
    if loop is not None:
        try:
            loop.quit()
        except Exception:
            pass
    if thread is not None and thread is not threading.current_thread():
        try:
            thread.join(timeout=2.0)
        except Exception:
            pass
    _LOOP = None
    _LOOP_THREAD = None
    _SERVICE_REFS = None
    _STARTED = False


def _is_available() -> bool:
    if not _STARTED:
        return start()
    return bool(_STATE["available"])


def _proc_name(pid: int) -> str:
    try:
        return psutil.Process(pid).name() or ""
    except Exception:
        return ""


def _cls_to_name(cls: str) -> str:
    return (cls or "").split(".")[-1]


def get_foreground_app() -> Tuple[str, str]:
    if not _is_available():
        return "", ""
    with _LOCK:
        active = dict(_STATE["active"]) if _STATE["active"] else None
    if not active:
        return "", ""
    pid = int(active.get("pid") or 0)
    name = _proc_name(pid) if pid else ""
    if not name:
        name = _cls_to_name(active.get("cls", ""))
    return name, active.get("caption", "")


def is_click_inside_foreground_window() -> bool:
    """True when the pointer is inside the active window's frame.

    The KWin bridge reports the pointer position together with the window
    snapshot, so this is evaluated against the state at the moment the click
    changed the focus. A click on a taskbar / panel / minimize button changes
    the active window as a side effect (minimizing a fullscreen browser reveals
    the app behind it); such a click did not land on the newly active window
    and must not count as clicking that app.
    """
    if not _is_available():
        return True
    with _LOCK:
        active = dict(_STATE["active"]) if _STATE["active"] else None
        cursor = dict(_STATE["cursor"]) if _STATE.get("cursor") else None
    if not active or not cursor:
        return True
    try:
        x = int(cursor.get("x"))
        y = int(cursor.get("y"))
        rx = int(active.get("x") or 0)
        ry = int(active.get("y") or 0)
        rw = int(active.get("w") or 0)
        rh = int(active.get("h") or 0)
    except Exception:
        return True
    if rw <= 0 or rh <= 0:
        return True
    return rx <= x < rx + rw and ry <= y < ry + rh


_SKIP_PROC = {
    "droiddeck", "lx04deck", "plex", "qs", "plasmashell", "quickshell", "kwin_wayland",
    "ksmserver", "kded6", "kglobalaccel6", "kactivitymanagerd", "kaccess",
    "polkit-kde-authentication-agent-1", "xwayland", "systemd",
}


def list_running_gui_apps() -> List[Dict[str, str]]:
    if not _is_available():
        return []
    with _LOCK:
        windows = list(_STATE["windows"])
    seen = set()
    results: List[Dict[str, str]] = []
    for w in windows:
        try:
            pid = int(w.get("pid") or 0)
            if not pid:
                continue
            proc = psutil.Process(pid)
            name = proc.name() or ""
            exe = proc.exe() or ""
            low = name.lower()
            if not name or not exe or low in seen or low in _SKIP_PROC:
                continue
            seen.add(low)
            results.append({"name": name, "display": name, "exe": exe})
        except Exception:
            continue
    results.sort(key=lambda x: x["display"].lower())
    return results[:60]


def _run_script_text(js_body: str) -> None:
    """Load a short-lived KWin script, start it, then unload."""
    global _STARTED
    cache = Path(os.path.expanduser("~")) / ".cache" / "droiddeck"
    cache.mkdir(parents=True, exist_ok=True)
    name = f"droiddeck_act_{os.getpid()}_{int(time.time() * 1000)}"
    path = cache / f"{name}.js"
    path.write_text(js_body, encoding="utf-8")
    _qdbus("loadScript", str(path), name)
    _qdbus("start")
    time.sleep(0.12)
    _qdbus("unloadScript", name)
    try:
        path.unlink()
    except Exception:
        pass


def focus_running_app(path_or_cmd: str) -> Tuple[bool, str]:
    if not _is_available():
        return False, ""
    from .desktop import desktop_exec_name

    exe_name = ""
    if path_or_cmd.lower().endswith(".desktop"):
        exe_name = desktop_exec_name(path_or_cmd)
    if not exe_name:
        exe_name = os.path.basename(path_or_cmd)
    if not exe_name:
        return False, ""
    stem = os.path.splitext(exe_name)[0].lower()

    pids = set()
    for proc in psutil.process_iter(["pid", "name"]):
        try:
            pname = (proc.info.get("name") or "").lower()
            if pname == exe_name.lower() or os.path.splitext(pname)[0] == stem:
                pids.add(int(proc.info["pid"]))
        except Exception:
            continue

    with _LOCK:
        windows = list(_STATE["windows"])
    target = None
    for w in windows:
        try:
            pid = int(w.get("pid") or 0)
            cls = (w.get("cls") or "").lower()
            if pid in pids or (stem and stem in cls):
                target = w
                break
        except Exception:
            continue
    if not target:
        return False, ""

    target_id = json.dumps(target.get("id", ""))
    target_pid = int(target.get("pid") or 0)
    target_cls = json.dumps(target.get("cls", ""))
    js = f"""
(function () {{
    var targetId = {target_id};
    var targetPid = {target_pid};
    var targetCls = {target_cls};
    var ws = workspace.windowList ? workspace.windowList() : workspace.clientList();
    for (var i = 0; i < ws.length; i++) {{
        var w = ws[i];
        if (!w) continue;
        if (String(w.internalId || "") === targetId ||
            (targetPid && w.pid === targetPid) ||
            (targetCls && (w.resourceClass || "") === targetCls)) {{
            workspace.activeWindow = w;
            break;
        }}
    }}
}})();
"""
    try:
        _run_script_text(js)
        return True, f"已呼出窗口: {os.path.splitext(os.path.basename(path_or_cmd))[0]}"
    except Exception:
        return False, ""
