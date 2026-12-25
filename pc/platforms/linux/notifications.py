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
        from gi.repository import Gio, GLib

        # Use a dedicated MainContext so this listener never fights GTK/pystray
        # over the process-default GLib.MainContext (which causes 200% CPU livelock
        # and deadlocks Gtk.IconTheme calls from worker threads).
        ctx = GLib.MainContext()
        ctx.push_thread_default()
        conn = None
        glib_loop = GLib.MainLoop(ctx)
        try:
            addr = Gio.dbus_address_get_for_bus_sync(Gio.BusType.SESSION, None)
            conn = Gio.DBusConnection.new_for_address_sync(
                addr,
                Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT
                | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
                None,
                None,
            )

            def _filter(_connection, message, incoming):
                try:
                    if (
                        incoming
                        and message.get_message_type() == Gio.DBusMessageType.METHOD_CALL
                        and message.get_interface() == "org.freedesktop.Notifications"
                        and message.get_member() == "Notify"
                    ):
                        args = message.get_body().unpack() if message.get_body() is not None else ()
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
                        return None
                except Exception:
                    pass
                return message

            conn.add_filter(_filter)
            rule = (
                "type='method_call',"
                "interface='org.freedesktop.Notifications',"
                "member='Notify'"
            )
            conn.call_sync(
                "org.freedesktop.DBus",
                "/org/freedesktop/DBus",
                "org.freedesktop.DBus.Monitoring",
                "BecomeMonitor",
                GLib.Variant("(asu)", ([rule], 0)),
                None,
                Gio.DBusCallFlags.NONE,
                -1,
                None,
            )
            with self._lock:
                self._conn = conn
                self._glib_loop = glib_loop
            if not self._stop.is_set():
                glib_loop.run()
        finally:
            with self._lock:
                if self._glib_loop is glib_loop:
                    self._glib_loop = None
                if self._conn is conn:
                    self._conn = None
            if conn is not None:
                try:
                    conn.close_sync(None)
                except Exception:
                    pass
            try:
                ctx.pop_thread_default()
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
                glib_loop.quit()
            except Exception:
                pass
