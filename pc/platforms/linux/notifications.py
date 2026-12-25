from __future__ import annotations

import queue
import threading
from typing import Any, Dict, List, Optional


class NotificationSource:
    """Receive org.freedesktop.Notifications.Notify calls via D-Bus Monitoring.

    Uses a private session-bus connection in monitor mode
    (org.freedesktop.DBus.Monitoring.BecomeMonitor).  Arguments are read as
    structured D-Bus values instead of parsing dbus-monitor's text output.
    """

    def __init__(self):
        self._queue: "queue.Queue[Dict[str, Any]]" = queue.Queue()
        self._stop = threading.Event()
        self._conn = None
        self._glib_loop = None
        self._lock = threading.Lock()
        from .session import session_type
        if session_type() != "headless":
            threading.Thread(target=self._loop, daemon=True, name="LX04NotifDBus").start()

    def _loop(self) -> None:
        while not self._stop.is_set():
            try:
                self._run_monitor()
            except Exception:
                pass
            self._stop.wait(2.0)

    def _run_monitor(self) -> None:
        import dbus
        import dbus.lowlevel
        from dbus.mainloop.glib import DBusGMainLoop
        from gi.repository import GLib

        mainloop = DBusGMainLoop(set_as_default=False)
        conn = dbus.SessionBus(private=True, mainloop=mainloop)

        def _filter(connection, message):
            try:
                if (message.get_interface() == "org.freedesktop.Notifications"
                        and message.get_member() == "Notify"):
                    args = message.get_args_list()
                    if len(args) >= 5:
                        app_raw = str(args[0] or "")
                        title = str(args[3] or "")
                        body = str(args[4] or "")
                        if title or body:
                            self._queue.put({
                                "primary_id": "",
                                "display_name": app_raw,
                                "title": title[:80],
                                "body": body[:200],
                            })
            except Exception:
                pass
            return dbus.lowlevel.HANDLER_RESULT_HANDLED

        conn.add_message_filter(_filter)
        # Subscribe to method calls to the notification daemon.
        rule = (
            "type='method_call',"
            "interface='org.freedesktop.Notifications',"
            "member='Notify'"
        )
        msg = dbus.lowlevel.MethodCallMessage(
            "org.freedesktop.DBus", "/org/freedesktop/DBus",
            "org.freedesktop.DBus.Monitoring", "BecomeMonitor",
        )
        msg.append(dbus.Array([rule], signature="s"), signature="as")
        msg.append(dbus.UInt32(0), signature="u")
        try:
            conn.send_message_with_reply_and_block(msg, -1)
        except Exception:
            try:
                conn.close()
            except Exception:
                pass
            raise

        glib_loop = GLib.MainLoop()
        with self._lock:
            self._conn = conn
            self._glib_loop = glib_loop
        try:
            glib_loop.run()
        finally:
            with self._lock:
                if self._glib_loop is glib_loop:
                    self._glib_loop = None
                if self._conn is conn:
                    self._conn = None
            try:
                conn.close()
            except Exception:
                pass

    def poll_new(self) -> List[Dict[str, Any]]:
        out: List[Dict[str, Any]] = []
        while True:
            try:
                out.append(self._queue.get_nowait())
            except queue.Empty:
                break
        return out

    def stop(self) -> None:
        self._stop.set()
        with self._lock:
            glib_loop = self._glib_loop
        if glib_loop is not None:
            try:
                from gi.repository import GLib
                GLib.idle_add(glib_loop.quit)
            except Exception:
                try:
                    glib_loop.quit()
                except Exception:
                    pass
