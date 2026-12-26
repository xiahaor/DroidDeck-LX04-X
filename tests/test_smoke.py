from __future__ import annotations

import ast
import asyncio
import json
import os
import py_compile
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
PC_DIR = ROOT / "pc"
if str(PC_DIR) not in sys.path:
    sys.path.insert(0, str(PC_DIR))


def _public_defs(py_path: Path) -> set[str]:
    tree = ast.parse(py_path.read_text(encoding="utf-8"))
    out: set[str] = set()
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            if not node.name.startswith("_"):
                out.add(node.name)
        elif isinstance(node, ast.Assign):
            for tgt in node.targets:
                if isinstance(tgt, ast.Name) and not tgt.id.startswith("_"):
                    out.add(tgt.id)
    return out


class TestBackendParity(unittest.TestCase):
    def test_win32_implements_all_linux_public_functions(self) -> None:
        win_defs = _public_defs(PC_DIR / "platforms" / "win32.py")
        lin_tree = ast.parse((PC_DIR / "platforms" / "linux" / "__init__.py").read_text(encoding="utf-8"))
        lin_funcs = {
            n.name
            for n in lin_tree.body
            if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)) and not n.name.startswith("_")
        }
        missing = sorted(lin_funcs - win_defs)
        self.assertEqual(missing, [], f"win32.py missing linux functions: {missing}")

    def test_all_backend_attr_calls_exist_on_both_platforms(self) -> None:
        win_defs = _public_defs(PC_DIR / "platforms" / "win32.py")
        lin_defs = _public_defs(PC_DIR / "platforms" / "linux" / "__init__.py")
        pat = re.compile(r"\bbackend\.([A-Za-z_][A-Za-z0-9_]*)")
        used: set[str] = set()
        for py in PC_DIR.glob("*.py"):
            used.update(pat.findall(py.read_text(encoding="utf-8")))
        self.assertTrue(used, "expected backend.* calls in pc/*.py")
        self.assertEqual(sorted(used - win_defs), [], "missing in win32.py")
        self.assertEqual(sorted(used - lin_defs), [], "missing in linux/__init__.py")


class TestConfigStore(unittest.TestCase):
    def test_atomic_save_permissions_and_reload(self) -> None:
        from config_store import ConfigStore

        with tempfile.TemporaryDirectory() as td:
            cfg_path = Path(td) / "config.json"
            store = ConfigStore(cfg_path)
            store.data["server"]["token"] = "tok_test_123"
            store.save()
            self.assertTrue(cfg_path.exists())
            if os.name == "posix":
                mode = stat.S_IMODE(cfg_path.stat().st_mode)
                self.assertEqual(mode, 0o600, f"expected 0600, got {oct(mode)}")
            reloaded = ConfigStore(cfg_path)
            self.assertEqual(reloaded.data["server"]["token"], "tok_test_123")

    def test_corrupt_config_is_backed_up_not_silently_wiped(self) -> None:
        from config_store import ConfigStore

        with tempfile.TemporaryDirectory() as td:
            cfg_path = Path(td) / "config.json"
            cfg_path.write_text("{broken json!!!", encoding="utf-8")
            store = ConfigStore(cfg_path)
            self.assertEqual(store.data.get("schema_version"), 2)
            backups = list(Path(td).glob("config.corrupt.*.json"))
            self.assertEqual(len(backups), 1)
            self.assertEqual(backups[0].read_text(encoding="utf-8"), "{broken json!!!")

    def test_string_media_auto_apps_does_not_split_chars(self) -> None:
        from config_store import ConfigStore

        with tempfile.TemporaryDirectory() as td:
            cfg_path = Path(td) / "config.json"
            data = {
                "schema_version": 2,
                "server": {"media_auto_apps": "spotify"},
                "deck": {"pages": [{"id": "page_bento_home", "rows": 3, "cols": 6, "buttons": []}]},
            }
            cfg_path.write_text(json.dumps(data), encoding="utf-8")
            store = ConfigStore(cfg_path)
            # Ensure migration didn't turn "spotify" into ["s", "p", ...]
            self.assertNotIsInstance(store.data["server"].get("media_auto_apps"), list)


class TestScrcpyValidation(unittest.TestCase):
    def setUp(self) -> None:
        from config_store import ConfigStore
        from scrcpy_manager import ScrcpyManager

        self._td = tempfile.TemporaryDirectory()
        self.store = ConfigStore(Path(self._td.name) / "config.json")
        self.mgr = ScrcpyManager(self.store)

    def tearDown(self) -> None:
        self._td.cleanup()

    def test_validators_block_injection_and_traversal(self) -> None:
        from scrcpy_manager import _valid_act, _valid_pkg, _valid_port, _valid_serial

        self.assertTrue(_valid_pkg("com.xiaomi.micolauncher"))
        self.assertTrue(_valid_pkg("tv.danmaku.bili"))
        for bad in ("", "com.foo;id", "../etc/passwd", "com..foo", "-n", "a b"):
            self.assertFalse(_valid_pkg(bad), f"should reject pkg={bad!r}")

        self.assertTrue(_valid_act(".MainActivity"))
        self.assertTrue(_valid_act("com.foo.Bar$Inner"))
        for bad in ("", "-f", "a;id", "a b", "a|b"):
            self.assertFalse(_valid_act(bad), f"should reject act={bad!r}")

        self.assertTrue(_valid_serial("192.168.31.53:5555"))
        self.assertTrue(_valid_serial("21065/C0VN50957"))
        for bad in ("", "-s", "abc;id", "a b"):
            self.assertFalse(_valid_serial(bad), f"should reject serial={bad!r}")

        self.assertTrue(_valid_port(18191))
        for bad in (0, -1, 65536, 99999):
            self.assertFalse(_valid_port(bad), f"should reject port={bad!r}")

    def test_methods_reject_bad_args_without_calling_adb(self) -> None:
        with mock.patch.object(self.mgr, "_run_adb") as m:
            ok, _ = self.mgr.launch_device_app("", "com.foo;id", ".Main")
            self.assertFalse(ok)
            self.assertFalse(self.mgr.enable_wifi_adb("192.168.1.2:5555", 99999)["ok"])
            self.assertFalse(self.mgr.connect_wifi("192.168.1.2", 0)["ok"])
            self.assertFalse(self.mgr.setup_usb_reverse("-bad", 18191)["ok"])
            m.assert_not_called()

    def test_helper_script_loads(self) -> None:
        script = self.mgr._load_helper_script()
        self.assertIsNotNone(script)
        self.assertIn("18199", script or "")
        self.assertNotIn('guard" = "2"', script or "")


class TestAuthMiddleware(unittest.TestCase):
    def setUp(self) -> None:
        from aiohttp.test_utils import make_mocked_request
        from config_store import ConfigStore
        from server import DeckServer

        self._td = tempfile.TemporaryDirectory()
        self.store = ConfigStore(Path(self._td.name) / "config.json")
        self.store.data["server"]["token"] = "secret123"
        self.store.data["server"]["require_token"] = True
        self.store.data["server"]["trust_lan"] = True
        self.server = DeckServer(self.store)
        self.make_req = make_mocked_request

    def tearDown(self) -> None:
        self._td.cleanup()

    def test_ip_helpers(self) -> None:
        s = self.server
        self.assertTrue(s._is_loopback("127.0.0.1"))
        self.assertTrue(s._is_loopback("::1"))
        self.assertTrue(s._is_loopback("::ffff:127.0.0.1"))
        self.assertFalse(s._is_loopback("192.168.31.53"))
        self.assertTrue(s._is_lan("192.168.31.53"))
        self.assertTrue(s._is_lan("::ffff:192.168.31.53"))
        self.assertFalse(s._is_lan("8.8.8.8"))

    def test_origin_allowed(self) -> None:
        s = self.server
        self.assertTrue(s._origin_allowed(self.make_req("GET", "/api/info", headers={"Host": "127.0.0.1:18191", "Origin": "http://127.0.0.1:18191"})))
        self.assertFalse(s._origin_allowed(self.make_req("GET", "/api/info", headers={"Host": "127.0.0.1:18191", "Origin": "https://evil.example"})))
        self.assertFalse(s._origin_allowed(self.make_req("GET", "/api/info", headers={"Host": "127.0.0.1:18191", "Origin": "http://127.0.0.1:9999"})))
        self.assertFalse(s._origin_allowed(self.make_req("GET", "/api/info", headers={"Host": "rebind.evil.com:18191", "Origin": "http://rebind.evil.com:18191"})))

    def test_edge_triggered_auto_switch_skips_repeat_same_app_clicks(self) -> None:
        import server as srv_mod

        s = self.server
        s.store.data["server"]["auto_switch_pages"] = True
        s.store.data["server"]["media_auto_apps"] = ["folia"]
        s.store.data["deck"]["pages"] = [
            {"id": "p_home", "bind_apps": [], "buttons": []},
            {"id": "p_folia", "bind_apps": ["folia"], "buttons": []},
        ]
        s.clients.add(object())
        events = []

        async def _capture(payload):
            events.append(payload)

        async def _step(seq, app, inside=True):
            with mock.patch.object(srv_mod, "get_foreground_app", return_value=(app, "t")), \
                 mock.patch.object(srv_mod, "get_click_seq", return_value=seq), \
                 mock.patch.object(srv_mod, "is_click_inside_foreground_window", return_value=inside), \
                 mock.patch.object(s, "broadcast", side_effect=_capture), \
                 mock.patch.object(srv_mod.asyncio, "sleep", side_effect=asyncio.CancelledError):
                # First sleep (0.12s) shouldn't abort click handling; only abort loop end sleep (0.45s)
                async def _smart_sleep(dt):
                    if dt >= 0.4:
                        raise asyncio.CancelledError
                with mock.patch.object(srv_mod.asyncio, "sleep", side_effect=_smart_sleep):
                    try:
                        await s._window_loop()
                    except asyncio.CancelledError:
                        pass

        async def _run():
            # 1) Click into bound app Folia -> enter fullscreen + switch page
            await _step(1, "Folia")
            self.assertEqual([e["type"] for e in events], ["client_action", "switch_page"])
            self.assertEqual(events[0]["value"], "fullscreen_media")
            self.assertEqual(events[1]["pageId"], "p_folia")
            events.clear()
            # 2) Repeat click inside Folia -> no re-switch / no re-fullscreen
            await _step(2, "Folia")
            self.assertEqual(events, [])
            # 3) Click taskbar/desktop (outside window) -> no reset
            await _step(3, "Folia", inside=False)
            self.assertEqual(events, [])
            await _step(4, "Folia")
            self.assertEqual(events, [])
            # 4) Click into unbound app Chromium -> exit auto fullscreen, record Chromium
            await _step(5, "Chromium")
            self.assertEqual([e["value"] for e in events], ["exit_fullscreen"])
            events.clear()
            # 5) Click back into Folia -> new edge triggers switch again
            await _step(6, "Folia")
            self.assertEqual([e["type"] for e in events], ["client_action", "switch_page"])

        asyncio.run(_run())

    def test_middleware_statuses(self) -> None:
        from aiohttp import web

        async def _ok_handler(_req):
            return web.json_response({"ok": True})

        def _req(method, path, remote="192.168.31.53", headers=None):
            t = mock.Mock()
            t.get_extra_info = mock.Mock(return_value=(remote, 12345))
            return self.make_req(method, path, headers=headers or {}, transport=t)

        async def _run():
            # LAN allowed when trust_lan=True
            r1 = await self.server._auth_middleware(_req("GET", "/api/info"), _ok_handler)
            self.assertEqual(r1.status, 200)
            # LAN rejected when trust_lan=False and no token
            self.store.data["server"]["trust_lan"] = False
            r2 = await self.server._auth_middleware(_req("GET", "/api/info"), _ok_handler)
            self.assertEqual(r2.status, 401)
            # Valid token header or query succeeds
            r3 = await self.server._auth_middleware(_req("GET", "/api/info", headers={"X-DroidDeck-Token": "secret123"}), _ok_handler)
            self.assertEqual(r3.status, 200)
            r4 = await self.server._auth_middleware(_req("GET", "/api/info?token=secret123"), _ok_handler)
            self.assertEqual(r4.status, 200)
            # Evil origin rejected
            r5 = await self.server._auth_middleware(
                _req("GET", "/api/info", remote="127.0.0.1", headers={"Host": "127.0.0.1:18191", "Origin": "https://evil.example"}),
                _ok_handler,
            )
            self.assertEqual(r5.status, 403)
            # Bad Content-Type rejected
            r6 = await self.server._auth_middleware(
                _req("POST", "/api/volume", remote="127.0.0.1", headers={"Content-Type": "text/plain"}),
                _ok_handler,
            )
            self.assertEqual(r6.status, 415)
            # Missing Content-Type with body rejected
            r7 = await self.server._auth_middleware(
                _req("POST", "/api/volume", remote="127.0.0.1", headers={"Content-Length": "7"}),
                _ok_handler,
            )
            self.assertEqual(r7.status, 415)

        asyncio.run(_run())


class TestLinuxHelpers(unittest.TestCase):
    def test_nvtop_percent_handles_array_and_percent_sign(self) -> None:
        from platforms.linux import monitor as lm

        fake = mock.Mock(stdout=json.dumps([{"vendor": "intel", "gpu_util": "37%"}]))
        with mock.patch.object(lm.shutil, "which", return_value="/usr/bin/nvtop"), \
             mock.patch.object(lm.subprocess, "run", return_value=fake):
            self.assertEqual(lm._nvtop_percent("intel"), 37.0)

    def test_desktop_entry_filters_hidden_and_nodisplay(self) -> None:
        from platforms.linux import desktop as ld

        with tempfile.TemporaryDirectory() as td:
            p1 = Path(td) / "hidden.desktop"
            p1.write_text("[Desktop Entry]\nType=Application\nName=Hid\nExec=foo\nNoDisplay=true\n", encoding="utf-8")
            self.assertIsNone(ld._desktop_entry_info(p1))

            p2 = Path(td) / "link.desktop"
            p2.write_text("[Desktop Entry]\nType=Link\nName=Web\nExec=foo\n", encoding="utf-8")
            self.assertIsNone(ld._desktop_entry_info(p2))

            p3 = Path(td) / "ok.desktop"
            p3.write_text("[Desktop Entry]\nType=Application\nName=App\nExec=app %U\n", encoding="utf-8")
            info = ld._desktop_entry_info(p3)
            self.assertIsNotNone(info)
            self.assertEqual(info["display"], "App")


class TestStaticAndScripts(unittest.TestCase):
    def test_all_python_files_compile(self) -> None:
        for py in sorted(PC_DIR.rglob("*.py")):
            if ".venv" in py.parts or "__pycache__" in py.parts or "build" in py.parts:
                continue
            py_compile.compile(str(py), doraise=True)

    def test_setup_and_helper_shell_syntax(self) -> None:
        if os.name != "posix":
            self.skipTest("POSIX shell syntax check runs on Linux/macOS (Windows bash.exe may be WSL stub)")
        if shutil.which("bash"):
            r = subprocess.run(["bash", "-n", str(ROOT / "setup.sh")], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
        if shutil.which("sh"):
            r = subprocess.run(["sh", "-n", str(ROOT / "android" / "droiddeck_helper.sh")], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)

    def test_setup_uses_current_distro_package_names(self) -> None:
        txt = (ROOT / "setup.sh").read_text(encoding="utf-8")
        # Removed/renamed on modern Arch and Debian/Ubuntu
        self.assertNotIn("libappindicator-gtk3", txt.split("*fedora*")[0])
        self.assertNotIn("gir1.2-appindicator3-0.1", txt)
        self.assertIn("gir1.2-ayatanaappindicator3-0.1", txt)
        self.assertIn("libappindicator", txt)
        self.assertIn("uid=0", txt)
        self.assertIn("ro.build.type", txt)

    def test_helper_protocol_rejects_bad_payloads(self) -> None:
        if not shutil.which("sh") or not shutil.which("cut"):
            self.skipTest("sh/cut not available")
        helper = (ROOT / "android" / "droiddeck_helper.sh").read_text(encoding="utf-8")
        m = re.search(r"toybox nc -s 127\.0\.0\.1 -p 18199 -[lL] /system/bin/sh -c '\n(.*?)\n  ' &", helper, re.S)
        self.assertIsNotNone(m, "could not extract helper nc handler block")
        handler = m.group(1)
        cases = [
            ("bad_no_delim\n", "ERR bad format"),
            ("com.foo;id|.Bar\n", "ERR bad pkg"),
            ("com.foo|-n\n", "ERR bad act"),
            ("com.foo|.Bar|baz\n", "ERR bad format"),
            ("__shell__|id\n", "ERR not allowed"),
            ("__shell__|micoinfo|bad;id\n", "__END__"),
        ]
        for payload, expected in cases:
            r = subprocess.run(["sh", "-c", handler], input=payload, capture_output=True, text=True)
            self.assertEqual(r.stdout.strip(), expected, f"payload={payload!r} stdout={r.stdout!r} stderr={r.stderr!r}")

    def test_webui_js_syntax_and_escape_html(self) -> None:
        html = (PC_DIR / "static" / "index.html").read_text(encoding="utf-8")
        self.assertIn('replace(/\'/g, "&#39;")', html)
        if not shutil.which("node"):
            self.skipTest("node not installed")
        blocks = re.findall(r"<script(?:\s[^>]*)?>([\s\S]*?)</script>", html)
        self.assertTrue(blocks)
        with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as tf:
            tf.write("\n".join(blocks))
            tmp_js = tf.name
        try:
            r = subprocess.run(["node", "--check", tmp_js], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
        finally:
            os.unlink(tmp_js)

    def test_gnome_extension_valid(self) -> None:
        ext_dir = PC_DIR / "platforms" / "linux" / "gnome_extension" / "droiddeck-window-bridge@droiddeck.local"
        meta = json.loads((ext_dir / "metadata.json").read_text(encoding="utf-8"))
        self.assertEqual(meta.get("uuid"), "droiddeck-window-bridge@droiddeck.local")
        if shutil.which("node"):
            js = (ext_dir / "extension.js").read_text(encoding="utf-8")
            r = subprocess.run(["node", "--input-type=module", "--check"], input=js, capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)


if __name__ == "__main__":
    unittest.main()
