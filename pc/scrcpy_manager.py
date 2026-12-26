import hashlib
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from config_store import ConfigStore, get_app_base_dir, get_resource_dir

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
ISOLATED_ADB_PORT = "15037"
IS_WIN = sys.platform == "win32"
ADB_BIN = "adb.exe" if IS_WIN else "adb"
SCRCPY_BIN = "scrcpy.exe" if IS_WIN else "scrcpy"

_PKG_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)*$")
_ACT_RE = re.compile(r"^[A-Za-z0-9_.$]+$")
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:/-]+$")


def _valid_pkg(pkg: str) -> bool:
    return bool(pkg) and bool(_PKG_RE.match(pkg)) and ".." not in pkg


def _valid_act(act: str) -> bool:
    return bool(act) and not act.startswith("-") and bool(_ACT_RE.match(act))


def _valid_serial(serial: str) -> bool:
    return bool(serial) and not serial.startswith("-") and bool(_SERIAL_RE.match(serial))


def _valid_port(port: int) -> bool:
    return isinstance(port, int) and 1 <= port <= 65535


class ScrcpyManager:
    def __init__(self, store: ConfigStore):
        self.store = store
        self._scrcpy_proc: Optional[subprocess.Popen] = None
        self._active_serial: Optional[str] = None
        self._active_mode: Optional[str] = None
        self._proc_lock = threading.Lock()
        self._reverse_lock = threading.Lock()

    def _adb_env(self, extra_path_dir: Optional[Path] = None) -> Dict[str, str]:
        env = os.environ.copy()
        # Use a dedicated ADB server port so third-party tools on 5037 can never kill or hijack our connections
        env["ANDROID_ADB_SERVER_PORT"] = ISOLATED_ADB_PORT
        if extra_path_dir is not None:
            env["PATH"] = str(extra_path_dir) + os.pathsep + env.get("PATH", "")
        return env

    def _candidate_dirs(self) -> List[Path]:
        dirs: List[Path] = []
        custom = (self.store.data.get("scrcpy", {}).get("custom_dir") or "").strip()
        if custom:
            dirs.append(Path(custom))
        base = get_app_base_dir()
        dirs.append(base / "tools" / "scrcpy")
        dirs.append(base / "scrcpy")
        return dirs

    def find_binary(self, name: str) -> Optional[Path]:
        for d in self._candidate_dirs():
            p = d / name
            if p.exists():
                return p
            if d.exists() and d.is_dir():
                for child in d.rglob(name):
                    return child
        # Fall back to PATH (Linux distro packages / manual installs)
        found = shutil.which(name)
        return Path(found) if found else None

    def get_adb_path(self) -> Optional[Path]:
        return self.find_binary(ADB_BIN)

    def get_scrcpy_path(self) -> Optional[Path]:
        return self.find_binary(SCRCPY_BIN)

    def _run_adb(self, args: List[str], timeout: int = 12) -> Tuple[int, str, str]:
        adb = self.get_adb_path()
        if not adb:
            return -1, "", "未找到 " + ADB_BIN + "，请检查 tools/scrcpy 目录、自定义路径或 PATH"
        try:
            proc = subprocess.run(
                [str(adb), *args],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout,
                env=self._adb_env(adb.parent),
                creationflags=CREATE_NO_WINDOW,
            )
            return proc.returncode, proc.stdout.strip(), proc.stderr.strip()
        except subprocess.TimeoutExpired:
            return -2, "", "ADB 命令超时"
        except Exception as e:
            return -3, "", str(e)

    def _parse_devices(self, out: str) -> List[Dict[str, Any]]:
        devices: List[Dict[str, Any]] = []
        for line in out.splitlines()[1:]:
            line = line.strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) < 2:
                continue
            serial = parts[0]
            state = parts[1]
            model_match = re.search(r"model:(\S+)", line)
            model = model_match.group(1) if model_match else "Android 设备"
            is_wifi = ":" in serial
            devices.append(
                {
                    "serial": serial,
                    "state": state,
                    "model": model,
                    "transport": "wifi" if is_wifi else "usb",
                }
            )
        return devices

    def auto_connect_known_ips(self, extra_ips: Optional[List[str]] = None) -> None:
        port = int(self.store.data.get("scrcpy", {}).get("wifi_port", 5555))
        candidates: List[str] = []
        for ip in (extra_ips or []):
            ip = (ip or "").strip()
            if ip and not ip.startswith(("127.", "::1", "0.")) and ip not in candidates:
                candidates.append(ip)
        last_ip = (self.store.data.get("scrcpy", {}).get("last_wifi_ip") or "").strip()
        if last_ip and not last_ip.startswith(("127.", "::1", "0.")) and last_ip not in candidates:
            candidates.append(last_ip)
        for ip in candidates:
            target = ip if ":" in ip else f"{ip}:{port}"
            self._run_adb(["connect", target], timeout=3)

    def list_devices(self, known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        adb = self.get_adb_path()
        scrcpy = self.get_scrcpy_path()
        if not adb:
            return {
                "ok": False,
                "adb_found": False,
                "scrcpy_found": bool(scrcpy),
                "devices": [],
                "error": f"未找到 {ADB_BIN}",
            }
        code, out, err = self._run_adb(["devices", "-l"])
        if code != 0:
            return {
                "ok": False,
                "adb_found": True,
                "scrcpy_found": bool(scrcpy),
                "devices": [],
                "error": err or out,
            }

        devices = self._parse_devices(out)

        # Clean up offline wifi zombies and auto-reconnect known LX04 IPs when no active device is present
        need_refresh = False
        for d in devices:
            if d["transport"] == "wifi" and d["state"] == "offline":
                self._run_adb(["disconnect", d["serial"]], timeout=3)
                need_refresh = True

        active_devices = [d for d in devices if d["state"] == "device"]
        if not active_devices:
            self.auto_connect_known_ips(known_ips)
            need_refresh = True

        if need_refresh:
            c2, o2, _ = self._run_adb(["devices", "-l"])
            if c2 == 0:
                devices = self._parse_devices(o2)

        return {
            "ok": True,
            "adb_found": True,
            "scrcpy_found": bool(scrcpy),
            "adb_port": ISOLATED_ADB_PORT,
            "adb_path": str(adb),
            "scrcpy_path": str(scrcpy) if scrcpy else "",
            "devices": devices,
        }

    def get_device_ip(self, serial: str) -> Optional[str]:
        code, out, _ = self._run_adb(["-s", serial, "shell", "ip", "route"])
        if code == 0 and out:
            m = re.search(r"src\s+(\d+\.\d+\.\d+\.\d+)", out)
            if m:
                return m.group(1)
        code, out, _ = self._run_adb(["-s", serial, "shell", "ifconfig", "wlan0"])
        if code == 0 and out:
            m = re.search(r"inet addr:(\d+\.\d+\.\d+\.\d+)", out)
            if m:
                return m.group(1)
        return None

    def enable_wifi_adb(self, serial: str, port: int = 5555) -> Dict[str, Any]:
        if not _valid_serial(serial):
            return {"ok": False, "message": "无效的设备序列号"}
        if not _valid_port(port):
            return {"ok": False, "message": "端口必须在 1-65535 之间"}
        ip = self.get_device_ip(serial)
        code, out, err = self._run_adb(["-s", serial, "tcpip", str(port)])
        if code != 0:
            return {"ok": False, "message": f"开启 tcpip 失败: {err or out}"}

        result: Dict[str, Any] = {
            "ok": True,
            "ip": ip or "",
            "port": port,
            "message": f"已在设备 {serial} 开启无线调试端口 {port}",
        }
        if ip:
            self.store.data.setdefault("scrcpy", {})["last_wifi_ip"] = ip
            self.store.data["scrcpy"]["wifi_port"] = port
            self.store.save()
            c2, o2, e2 = self._run_adb(["connect", f"{ip}:{port}"])
            result["connect_output"] = o2 or e2
            if c2 == 0 and "connected" in (o2 or "").lower():
                result["message"] = f"无线 ADB 已开启并连接成功 ({ip}:{port})，现在可以拔掉数据线！"
        return result

    def connect_wifi(self, ip: str, port: int = 5555) -> Dict[str, Any]:
        ip = ip.strip()
        if not ip:
            return {"ok": False, "message": "请输入音箱 IP 地址"}
        if not _valid_port(port):
            return {"ok": False, "message": "端口必须在 1-65535 之间"}
        target = ip if ":" in ip else f"{ip}:{port}"
        if not _valid_serial(target):
            return {"ok": False, "message": "无效的 IP 地址或端口"}
        code, out, err = self._run_adb(["connect", target])
        ok = code == 0 and ("connected" in out.lower() or "already connected" in out.lower())
        if ok:
            self.store.data.setdefault("scrcpy", {})["last_wifi_ip"] = target.split(":")[0]
            self.store.save()
        return {"ok": ok, "message": out or err or "连接失败", "serial": target}

    def disconnect_wifi(self, serial: str) -> Dict[str, Any]:
        code, out, err = self._run_adb(["disconnect", serial])
        return {"ok": code == 0, "message": out or err}

    def setup_usb_reverse(self, serial: str, pc_port: int) -> Dict[str, Any]:
        if not _valid_serial(serial):
            return {"ok": False, "message": "无效的设备序列号"}
        if not _valid_port(pc_port):
            return {"ok": False, "message": "端口必须在 1-65535 之间"}
        with self._reverse_lock:
            code, out, err = self._run_adb(
                ["-s", serial, "reverse", f"tcp:{pc_port}", f"tcp:{pc_port}"]
            )
            # adb 37 / Android 8.1 adbd bug: `adb -s <usb> reverse` fails with
            # "more than one device/emulator" when a Wi-Fi ADB transport is also attached.
            # Temporarily disconnect Wi-Fi ADB transports, create the reverse rule, then reconnect.
            if code != 0 and "more than one device" in (err or out or "").lower():
                wifi_serials: List[str] = []
                try:
                    dc0, out0, _ = self._run_adb(["devices", "-l"], timeout=6)
                    if dc0 == 0:
                        for d in self._parse_devices(out0):
                            s = d.get("serial", "")
                            if s and s != serial and d.get("state") == "device" and d.get("transport") == "wifi":
                                wifi_serials.append(s)
                except Exception:
                    pass
                attempted: List[str] = []
                try:
                    for ws in wifi_serials:
                        attempted.append(ws)
                        self._run_adb(["disconnect", ws], timeout=6)
                    code, out, err = self._run_adb(
                        ["-s", serial, "reverse", f"tcp:{pc_port}", f"tcp:{pc_port}"]
                    )
                finally:
                    for ws in attempted:
                        self._run_adb(["connect", ws], timeout=6)
            if code == 0:
                return {
                    "ok": True,
                    "message": f"已建立 USB 有线通道 (127.0.0.1:{pc_port})，音箱端可直接点击「USB 有线直连」",
                }
            return {"ok": False, "message": f"建立有线通道失败: {err or out}"}

    def ensure_usb_reverse_auto(self, pc_port: int) -> None:
        """Best-effort: on startup, establish adb reverse for any attached USB device."""
        try:
            dev_res = self.list_devices()
            for d in dev_res.get("devices", []):
                if d.get("state") == "device" and d.get("transport") == "usb":
                    self.setup_usb_reverse(d["serial"], pc_port)
                    break
        except Exception:
            pass

    def launch_app(self, serial: str = "", known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        target = serial.strip()
        if not target:
            dev_res = self.list_devices(known_ips=known_ips)
            online = [d for d in dev_res.get("devices", []) if d.get("state") == "device"]
            if not online:
                return {"ok": False, "message": "未检测到在线的安卓设备"}
            target = online[0]["serial"]

        # Wake screen if asleep, dismiss keyguard, and launch DroidDeck to foreground
        self._run_adb(["-s", target, "shell", "input", "keyevent", "KEYCODE_WAKEUP"], timeout=5)
        self._run_adb(["-s", target, "shell", "wm", "dismiss-keyguard"], timeout=4)
        code, out, err = self._run_adb(
            ["-s", target, "shell", "am", "start", "-n", "com.lx04deck.app/.MainActivity"],
            timeout=10,
        )
        ok = code == 0 and "error" not in (out + err).lower()
        return {
            "ok": ok,
            "serial": target,
            "message": f"已唤醒并在设备 ({target}) 启动 DroidDeck！" if ok else f"启动失败: {out} {err}".strip(),
        }

    def pull_app_icons(self, packages: Optional[List[str]] = None, serial: str = "",
                       known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        """Pull installed apps' APKs from the device and extract launcher icons.

        Returns {package: png_bytes}. Icons come from the APK's largest density
        launcher icon (highest-density PNG/WebP inside the APK).
        """
        target = self._first_online_serial(serial, known_ips)
        if not target:
            return {"ok": False, "icons": {}, "message": "未检测到在线的安卓设备"}
        if not packages:
            res = self.list_device_apps(target, known_ips)
            packages = sorted({a["package"] for a in res.get("apps", [])})
        icons: Dict[str, bytes] = {}
        with tempfile.TemporaryDirectory(prefix="dd_icons_") as td:
            td_resolved = Path(td).resolve()
            for pkg in packages:
                if not _valid_pkg(str(pkg)):
                    continue
                code, out, _ = self._run_adb(["-s", target, "shell", f"pm path {shlex.quote(pkg)}"], timeout=8)
                apk_path = next((ln.strip()[len("package:"):] for ln in out.splitlines()
                                 if ln.strip().startswith("package:")), "")
                if not apk_path:
                    continue
                local = (td_resolved / (pkg + ".apk")).resolve()
                if td_resolved not in local.parents:
                    continue
                c2, _, _ = self._run_adb(["-s", target, "pull", apk_path, str(local)], timeout=30)
                if c2 != 0 or not local.exists():
                    continue
                png = self._extract_apk_icon(local)
                if png:
                    icons[pkg] = png
        return {"ok": True, "icons": icons, "count": len(icons)}

    def _extract_apk_icon(self, apk: Path) -> Optional[bytes]:
        try:
            import zipfile
            with zipfile.ZipFile(apk) as z:
                names = [n for n in z.namelist()
                         if n.lower().endswith((".png", ".webp"))
                         and "notification" not in n.lower()
                         and ("ic_launcher" in n.lower() or "app_launcher" in n.lower()
                              or ("/mipmap" in n.lower() and "ic_launcher" in n.lower()))]
                if not names:
                    names = [n for n in z.namelist()
                             if n.lower().endswith((".png", ".webp"))
                             and "/mipmap" in n.lower()]

                def icon_score(n: str) -> int:
                    n2 = n.lower()
                    sc = 0
                    if "ic_launcher" in n2 or "app_launcher" in n2:
                        sc += 100
                    for d, dv in [("xxxhdpi", 50), ("xxhdpi", 40), ("xhdpi", 30),
                                  ("hdpi", 20), ("mdpi", 10)]:
                        if d in n2:
                            sc += dv
                            break
                    return sc

                names.sort(key=icon_score, reverse=True)
                for n in names[:3]:
                    raw = z.read(n)
                    if raw[:8] == b"\x89PNG\r\n\x1a\n":
                        return raw
                    try:
                        from PIL import Image
                        import io as _io
                        img = Image.open(_io.BytesIO(raw)).convert("RGBA")
                        img.thumbnail((96, 96), Image.Resampling.LANCZOS)
                        buf = _io.BytesIO()
                        img.save(buf, format="PNG", optimize=True)
                        return buf.getvalue()
                    except Exception:
                        continue
        except Exception:
            pass
        return None

    def _first_online_serial(self, serial: str, known_ips: Optional[List[str]] = None) -> str:
        target = (serial or "").strip()
        if target:
            return target
        res = self.list_devices(known_ips=known_ips)
        online = [d for d in res.get("devices", []) if d.get("state") == "device"]
        return online[0]["serial"] if online else ""

    def launch_device_app(self, serial: str, package: str, activity: str = "",
                          known_ips: Optional[List[str]] = None) -> Tuple[bool, str]:
        """Launch an installed Android app by package (with optional activity)."""
        pkg = (package or "").strip()
        act = (activity or "").strip()
        if not pkg:
            return False, "缺少包名"
        if not _valid_pkg(pkg):
            return False, "无效的包名"
        if act and not _valid_act(act):
            return False, "无效的 Activity 名称"
        target = self._first_online_serial(serial, known_ips)
        if not target:
            return False, "未检测到在线的安卓设备"
        self._run_adb(["-s", target, "shell", "input", "keyevent", "KEYCODE_WAKEUP"], timeout=5)
        if act:
            comp = f"{pkg}/{act}" if act.startswith(".") or act.startswith(pkg) else f"{pkg}/{pkg}.{act}"
            args = ["-s", target, "shell", f"am start -n {shlex.quote(comp)}"]
        else:
            args = ["-s", target, "shell",
                    f"monkey -p {shlex.quote(pkg)} -c android.intent.category.LAUNCHER 1"]
        code, out, err = self._run_adb(args, timeout=10)
        text = (out + " " + err).lower()
        ok = code == 0 and "error" not in text and "no activities found" not in text
        return ok, (f"已启动 {pkg}" if ok else f"启动失败: {(out or err).strip()}")

    def get_device_home(self, serial: str = "", known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        """Query which activity is currently the default Home app."""
        target = self._first_online_serial(serial, known_ips)
        if not target:
            return {"ok": False, "message": "未检测到在线的安卓设备"}
        code, out, _ = self._run_adb(
            ["-s", target, "shell", "cmd", "package", "resolve-activity", "--brief",
             "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"], timeout=8)
        comp = next((ln.strip() for ln in (out or "").splitlines()
                     if "/" in ln and not ln.startswith("priority")), "")
        if not comp:
            return {"ok": False, "message": f"查询失败: {(out or '').strip()}"}
        return {"ok": True, "home": comp, "is_droiddeck": comp.startswith("com.lx04deck.app")}

    def set_device_home(self, serial: str, enable: bool = True,
                        known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        """Make DroidDeck the device's default Home app (or restore the system launcher)."""
        target = self._first_online_serial(serial, known_ips)
        if not target:
            return {"ok": False, "message": "未检测到在线的安卓设备"}
        if enable:
            comp = "com.lx04deck.app/.MainActivity"
        else:
            # Enumerate ALL home-capable activities (resolve-activity only returns the
            # current preferred one, which is us when restoring).
            code, out, _ = self._run_adb(
                ["-s", target, "shell", "cmd", "package", "query-activities", "--brief",
                 "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"], timeout=10)
            lines = [ln.strip() for ln in (out or "").splitlines()
                     if "/" in ln and not ln.startswith("priority")
                     and not ln.startswith("com.lx04deck.app")]
            if not lines:
                return {"ok": False, "message": "找不到可恢复的系统桌面"}
            # Prefer the device's own launcher (MicoLauncher on LX04)
            comp = next((ln for ln in lines if "micolauncher" in ln.lower()), lines[-1])
        code, out, err = self._run_adb(
            ["-s", target, "shell", "cmd", "package", "set-home-activity", comp], timeout=8)
        ok = code == 0 and "error" not in (out + err).lower()
        return {
            "ok": ok,
            "component": comp,
            "message": ("DroidDeck 已设为系统桌面" if ok else f"设置失败: {out} {err}".strip()) if enable
                       else ("已恢复系统桌面" if ok else f"恢复失败: {out} {err}".strip()),
        }

    def _load_helper_script(self) -> Optional[str]:
        candidates = [
            get_resource_dir() / "android" / "droiddeck_helper.sh",
            get_app_base_dir() / "android" / "droiddeck_helper.sh",
            get_app_base_dir() / "droiddeck_helper.sh",
            Path(__file__).resolve().parent.parent / "android" / "droiddeck_helper.sh",
        ]
        for p in candidates:
            try:
                if p.is_file():
                    return p.read_text(encoding="utf-8")
            except OSError:
                continue
        return None

    def ensure_launch_helper(self, serial: str = "", known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        """Ensure the root launch-helper daemon runs on the device and matches the local script hash
        (userdebug firmware: adbd is root, so the helper can `am start` non-exported system activities)."""
        target = self._first_online_serial(serial, known_ips)
        if not target:
            return {"ok": False, "message": "未检测到在线的安卓设备"}
        script = self._load_helper_script()
        if not script:
            return {"ok": False, "message": "未找到 android/droiddeck_helper.sh"}
        local_bytes = script.replace("\r\n", "\n").encode("utf-8")
        local_md5 = hashlib.md5(local_bytes).hexdigest()
        _, out, _ = self._run_adb(
            ["-s", target, "shell",
             "netstat -tln 2>/dev/null; echo __MD5__; md5sum /data/local/tmp/droiddeck_helper.sh 2>/dev/null || true"],
            timeout=8,
        )
        parts = (out or "").split("__MD5__", 1)
        netstat_out = parts[0] if parts else ""
        md5_out = parts[1].strip() if len(parts) > 1 else ""
        remote_md5 = md5_out.split()[0].lower() if md5_out else ""
        is_running = bool(re.search(r":18199\b", netstat_out))
        if is_running and remote_md5 == local_md5:
            return {"ok": True, "updated": False, "message": "helper 已在运行（版本一致）"}
        was_outdated = is_running and remote_md5 != local_md5
        # push + clean restart
        tmp = ""
        try:
            with tempfile.NamedTemporaryFile("wb", suffix=".sh", delete=False) as tf:
                tf.write(local_bytes)
                tmp = tf.name
            c1, _, e1 = self._run_adb(["-s", target, "push", tmp, "/data/local/tmp/droiddeck_helper.sh"], timeout=15)
            if c1 != 0:
                return {"ok": False, "message": f"helper 推送失败: {e1}"}
            c2, _, e2 = self._run_adb(["-s", target, "shell", "chmod 755 /data/local/tmp/droiddeck_helper.sh"], timeout=6)
            if c2 != 0:
                return {"ok": False, "message": f"helper chmod 失败: {e2}"}
            self._run_adb(["-s", target, "shell", "echo 1 > /data/local/tmp/droiddeck_guard"], timeout=5)
            # Stop all stale droiddeck_helper instances (TERM first so trap cleanup reaps subshells/logcat)
            # and clear any orphan 18199/18200 listeners before starting fresh.
            self._run_adb(
                ["-s", target, "shell",
                 'OLD=$(cat /data/local/tmp/droiddeck_helper.pid 2>/dev/null); '
                 'if [ -n "$OLD" ]; then kill -TERM "$OLD" 2>/dev/null || true; sleep 0.25; fi; '
                 'for p in $(ps -ef 2>/dev/null | grep droiddeck_helper | grep -v grep | sed -n "s/^[^ ]* *\\([0-9][0-9]*\\).*/\\1/p"); do kill -9 "$p" 2>/dev/null || true; done; '
                 'for p in $(ps -ef 2>/dev/null | grep "logcat -T 1 -v brief -s ActivityManager:I" | grep -v grep | sed -n "s/^[^ ]* *\\([0-9][0-9]*\\).*/\\1/p"); do kill -9 "$p" 2>/dev/null || true; done; '
                 'for p in $(netstat -tlnp 2>/dev/null | grep -E ":(18199|18200) " | grep -oE "[0-9]+/toybox" | cut -d/ -f1); do kill -9 "$p" 2>/dev/null || true; done; '
                 'rm -f /data/local/tmp/droiddeck_helper.pid /data/local/tmp/droiddeck_last_reclaim; sleep 0.3'],
                timeout=8,
            )
            c3, _, e3 = self._run_adb(
                ["-s", target, "shell", "(setsid /data/local/tmp/droiddeck_helper.sh </dev/null >/dev/null 2>&1 &); sleep 0.4"],
                timeout=8,
            )
            time.sleep(0.8)
            _, out4, _ = self._run_adb(["-s", target, "shell", "netstat -tln 2>/dev/null"], timeout=8)
            ok = bool(re.search(r":18199\b", out4 or ""))
            if ok:
                msg = "helper 已自动更新并重启" if was_outdated else "helper 已启动"
            else:
                msg = f"helper 启动失败: {e3 or out4}"
            return {"ok": ok, "updated": was_outdated, "message": msg}
        finally:
            if tmp:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass

    def list_device_apps(self, serial: str = "", known_ips: Optional[List[str]] = None) -> Dict[str, Any]:
        """Launcher activities installed on the device (fallback when no WS app list)."""
        target = self._first_online_serial(serial, known_ips)
        if not target:
            return {"ok": False, "apps": [], "message": "未检测到在线的安卓设备"}
        code, out, err = self._run_adb(
            ["-s", target, "shell", "cmd", "package", "query-activities", "--brief",
             "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER"], timeout=10)
        if code != 0:
            return {"ok": False, "apps": [], "message": f"查询失败: {out} {err}".strip()}
        apps = []
        for line in (out or "").splitlines():
            ln = line.strip()
            if "/" not in ln or ln.startswith(("Activity", "priority", "packageName")):
                continue
            pkg, _, act = ln.partition("/")
            if not pkg or not act:
                continue
            apps.append({"package": pkg, "activity": act, "label": pkg})
        return {"ok": True, "apps": apps, "count": len(apps)}

    def install_apk(self, serial: str, apk_path: Optional[str] = None) -> Dict[str, Any]:
        target = self._first_online_serial(serial)
        if not target:
            return {"ok": False, "message": "未检测到在线的安卓设备"}
        path = Path(apk_path) if apk_path else self.find_bundled_apk()
        if not path or not path.exists():
            return {"ok": False, "message": "未找到 DroidDeck.apk 文件"}
        was_home = False
        try:
            was_home = bool(self.get_device_home(target).get("is_droiddeck"))
        except Exception:
            pass
        code, out, err = self._run_adb(["-s", target, "install", "-r", str(path)], timeout=60)
        ok = code == 0 and "success" in (out + err).lower()
        if ok:
            self._run_adb(
                ["-s", target, "shell", "pm", "grant", "com.lx04deck.app", "android.permission.READ_EXTERNAL_STORAGE"],
                timeout=10,
            )
            home_note = ""
            if was_home:
                restored = False
                for _ in range(2):
                    try:
                        res_home = self.set_device_home(target, True)
                        if res_home.get("ok"):
                            restored = True
                            break
                    except Exception:
                        pass
                    time.sleep(0.4)
                if not restored:
                    home_note = "（默认桌面未自动恢复，请在控制台重新设置）"
            self.launch_app(target)
            return {"ok": True, "message": f"APK 安装成功，已自动在设备端启动 DroidDeck！{home_note}"}
        return {
            "ok": False,
            "message": f"安装失败: {out} {err}".strip(),
        }

    def find_bundled_apk(self) -> Optional[Path]:
        base = get_app_base_dir()
        for candidate in [
            base / "DroidDeck.apk",
            base / "apk" / "DroidDeck.apk",
            base.parent / "dist" / "DroidDeck.apk",
            base / "LX04Deck.apk",
            base.parent / "dist" / "LX04Deck.apk",
        ]:
            if candidate.exists():
                return candidate
        return None

    def is_running(self) -> bool:
        if self._scrcpy_proc is None:
            return False
        if self._scrcpy_proc.poll() is not None:
            self._scrcpy_proc = None
            self._active_serial = None
            self._active_mode = None
            return False
        return True

    def status(self) -> Dict[str, Any]:
        running = self.is_running()
        return {
            "running": running,
            "serial": self._active_serial if running else None,
            "mode": self._active_mode if running else None,
            "bundled_apk": str(self.find_bundled_apk() or ""),
        }

    def get_device_sdk(self, serial: str) -> int:
        code, out, _ = self._run_adb(["-s", serial, "shell", "getprop", "ro.build.version.sdk"])
        if code == 0 and out.strip().isdigit():
            return int(out.strip())
        return 0

    def start_scrcpy(self, serial: str, overrides: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        scrcpy = self.get_scrcpy_path()
        if not scrcpy:
            return {"ok": False, "message": "未找到 " + SCRCPY_BIN + "，请检查 tools/scrcpy 目录或 PATH"}

        if self.is_running():
            self.stop_scrcpy()

        cfg = dict(self.store.data.get("scrcpy", {}))
        if overrides:
            cfg.update(overrides)

        display_mode = cfg.get("display_mode", "mirror")
        resolution = (cfg.get("resolution") or "1920x1080/240").strip()
        mode_label = "高码率镜像"
        fallback_note = ""

        if display_mode == "virtual" and resolution and resolution != "native":
            sdk = self.get_device_sdk(serial)
            if sdk > 0 and sdk < 29:
                # Android 8.1/9 does not support --new-display; auto-fallback to mirror so window always opens
                display_mode = "mirror"
                fallback_note = "（LX04 为 Android 8.1，不支持虚拟高分屏，已自动切换为高码率原生镜像）"

        cmd = [
            str(scrcpy),
            "-s",
            serial,
            "--max-fps",
            str(cfg.get("max_fps", 30)),
            "--video-bit-rate",
            str(cfg.get("video_bit_rate", "16M")),
        ]

        if display_mode == "virtual" and resolution and resolution != "native":
            cmd.append(f"--new-display={resolution}")
            mode_label = f"虚拟高分屏 {resolution.split('/')[0]}"

        cmd.extend(["--window-title", f"LX04 投屏 · {mode_label} ({serial})"])

        if cfg.get("no_audio", True):
            cmd.append("--no-audio")
        if cfg.get("always_on_top", False):
            cmd.append("--always-on-top")
        if cfg.get("stay_awake", True):
            cmd.append("--stay-awake")

        try:
            env = self._adb_env(scrcpy.parent)
            log_path = get_app_base_dir() / "scrcpy_last.log"
            with self._proc_lock:
                with log_path.open("w", encoding="utf-8", errors="replace") as log_file:
                    proc = subprocess.Popen(
                        cmd,
                        cwd=str(scrcpy.parent),
                        env=env,
                        stdout=log_file,
                        stderr=subprocess.STDOUT,
                        creationflags=CREATE_NO_WINDOW,
                    )
                self._scrcpy_proc = proc
                self._active_serial = serial
                self._active_mode = mode_label

            # Wait slightly longer so scrcpy-server push + handshake completes
            time.sleep(1.8)
            with self._proc_lock:
                if self._scrcpy_proc is not proc:
                    return {"ok": True, "message": "投屏已被新操作替换或停止"}
                if proc.poll() is not None:
                    err_out = ""
                    try:
                        err_out = log_path.read_text(encoding="utf-8", errors="replace").strip()
                    except Exception:
                        pass
                    self._scrcpy_proc = None
                    self._active_serial = None
                    self._active_mode = None
                    last_lines = " | ".join([l.strip() for l in err_out.splitlines()[-3:] if l.strip()])
                    return {"ok": False, "message": f"投屏启动退出: {last_lines or '未知错误'}"}

            return {"ok": True, "message": f"已启动投屏：{mode_label} ({serial}){fallback_note}"}
        except Exception as e:
            return {"ok": False, "message": f"启动 scrcpy 失败: {e}"}

    def stop_scrcpy(self) -> Dict[str, Any]:
        with self._proc_lock:
            proc = self._scrcpy_proc
            self._scrcpy_proc = None
            self._active_serial = None
            self._active_mode = None
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=2)
                except Exception:
                    pass
            return {"ok": True, "message": "已停止投屏"}
        return {"ok": True, "message": "当前没有运行中的投屏"}
