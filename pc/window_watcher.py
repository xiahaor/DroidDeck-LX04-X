from __future__ import annotations

from platforms import backend

get_foreground_app = backend.get_foreground_app
get_click_seq = getattr(backend, "get_click_seq", lambda: 0)
has_click_device = getattr(backend, "has_click_device", lambda: False)
is_click_inside_foreground_window = getattr(backend, "is_click_inside_foreground_window", lambda: True)
list_running_gui_apps = backend.list_running_gui_apps
list_installed_apps = backend.list_installed_apps
