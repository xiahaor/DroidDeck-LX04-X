from __future__ import annotations

import io
import os
import shutil
import subprocess
import threading
from pathlib import Path
from typing import List, Optional

from PIL import Image

from platforms.common import icons_dir


def _gtk_theme_lookup(icon_name: str, size: int = 96) -> Optional[str]:
    # Gtk.IconTheme touches GTK/display globals and must not run from worker threads
    # when GTK/pystray owns the main thread.
    if threading.current_thread() is not threading.main_thread():
        return None
    try:
        import gi
        gi.require_version("Gtk", "3.0")
        from gi.repository import Gtk

        theme = Gtk.IconTheme.get_default()
        if not theme:
            return None
        info = theme.lookup_icon(icon_name, size, 0)
        if info:
            return info.get_filename()
    except Exception:
        pass
    return None


def _preferred_theme_names() -> List[str]:
    names: List[str] = []
    home = Path(os.path.expanduser("~"))
    # Respect active GTK3 / KDE icon theme without touching GTK runtime
    for cfg_path, prefix in (
        (home / ".config" / "gtk-3.0" / "settings.ini", "gtk-icon-theme-name="),
        (home / ".config" / "kdeglobals", "Theme="),
    ):
        try:
            if not cfg_path.is_file():
                continue
            for line in cfg_path.read_text(encoding="utf-8", errors="ignore").splitlines():
                s = line.strip()
                if s.startswith(prefix):
                    val = s.split("=", 1)[1].strip()
                    if val and val not in names:
                        names.append(val)
        except Exception:
            pass
    for fb in ("hicolor", "breeze", "Adwaita", "Papirus"):
        if fb not in names:
            names.append(fb)
    return names


def _load_icon_file(path: str) -> Optional[Image.Image]:
    try:
        if path.lower().endswith(".svg"):
            import gi
            gi.require_version("GdkPixbuf", "2.0")
            from gi.repository import GdkPixbuf

            pb = GdkPixbuf.Pixbuf.new_from_file_at_size(path, 96, 96)
            if pb is None:
                return None
            res = pb.save_to_bufferv("png", [], [])
            if isinstance(res, tuple):
                ok, data = res[0], res[1]
                if not ok:
                    return None
            else:
                data = res
            return Image.open(io.BytesIO(bytes(data))).copy()
        return Image.open(path).copy()
    except Exception:
        return None


def _save_png(img: Image.Image, key: str) -> str:
    import hashlib

    img = img.convert("RGBA")
    img.thumbnail((96, 96), Image.Resampling.LANCZOS)
    canvas = Image.new("RGBA", (96, 96), (0, 0, 0, 0))
    canvas.paste(img, ((96 - img.width) // 2, (96 - img.height) // 2), img)
    buf = io.BytesIO()
    canvas.save(buf, format="PNG", optimize=True)
    raw = buf.getvalue()
    fname = "app_" + hashlib.md5((key + str(len(raw))).encode()).hexdigest()[:10] + ".png"
    (icons_dir() / fname).write_bytes(raw)
    return fname


def _read_desktop_icon(path: str) -> str:
    try:
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                if line.startswith("Icon="):
                    return line.split("=", 1)[1].strip()
    except Exception:
        pass
    return ""


def _theme_search_dirs() -> List[Path]:
    home = Path(os.path.expanduser("~"))
    return [
        home / ".local" / "share" / "icons",
        home / ".icons",
        Path("/usr/share/icons"),
        Path("/usr/local/share/icons"),
    ]


def _find_icon_by_name(name: str) -> Optional[str]:
    if not name:
        return None
    p = Path(name)
    if p.is_absolute() and p.exists():
        return str(p)
    if "/" in name and p.exists():
        return str(p)
    hit = _gtk_theme_lookup(name)
    if hit:
        return hit
    exts = (".svg", ".png", ".xpm")
    pref_themes = _preferred_theme_names()
    pref_sizes = ("scalable", "256x256", "128x128", "96x96", "64x64", "48x48")

    def _search_theme_dir(sub: Path) -> Optional[str]:
        try:
            all_sizes = [d for d in sub.iterdir() if d.is_dir()]
        except Exception:
            return None
        ordered = sorted(
            all_sizes,
            key=lambda d: (pref_sizes.index(d.name) if d.name in pref_sizes else len(pref_sizes), d.name),
        )
        for size_dir in ordered:
            for ctx in ("apps", "places", "devices", "mimetypes"):
                d = size_dir / ctx
                if not d.is_dir():
                    continue
                for ext in exts:
                    cand = d / (name + ext)
                    if cand.exists():
                        return str(cand)
        return None

    bases = [b for b in _theme_search_dirs() if b.exists() and b.is_dir()]
    # 1) Active user themes first (matches desktop look without calling GTK)
    for tname in pref_themes:
        for base in bases:
            sub = base / tname
            if sub.is_dir():
                hit = _search_theme_dir(sub)
                if hit:
                    return hit
    # 2) Any other installed theme directory
    for base in bases:
        try:
            subs = [d for d in base.iterdir() if d.is_dir()]
        except Exception:
            continue
        for sub in subs:
            if sub.name in pref_themes:
                continue
            hit = _search_theme_dir(sub)
            if hit:
                return hit
    pixmaps = Path("/usr/share/pixmaps")
    if pixmaps.is_dir():
        for ext in exts:
            cand = pixmaps / (name + ext)
            if cand.exists():
                return str(cand)
    return None


def extract_icon_from_path(file_path: str) -> Optional[str]:
    if not file_path or not os.path.exists(file_path):
        return None
    icon_name = ""
    if file_path.lower().endswith(".desktop"):
        icon_name = _read_desktop_icon(file_path)
    if not icon_name:
        exe_base = os.path.basename(file_path).lower()
        dirs = [
            Path("/usr/share/applications"),
            Path(os.path.expanduser("~")) / ".local" / "share" / "applications",
            Path("/var/lib/flatpak/exports/share/applications"),
        ]
        for d in dirs:
            if not d.exists():
                continue
            try:
                for df in d.glob("*.desktop"):
                    try:
                        text = df.read_text(encoding="utf-8", errors="ignore")
                    except Exception:
                        continue
                    for line in text.splitlines():
                        if line.startswith("Exec="):
                            from .desktop import desktop_exec_tokens
                            tokens = desktop_exec_tokens(line.split("=", 1)[1].strip())
                            if tokens:
                                exe = os.path.basename(tokens[0]).lower()
                                if exe == exe_base:
                                    icon_name = _read_desktop_icon(str(df))
                                    break
                    if icon_name:
                        break
            except Exception:
                continue
            if icon_name:
                break
    if not icon_name:
        icon_name = os.path.splitext(os.path.basename(file_path))[0]
    icon_path = _find_icon_by_name(icon_name)
    if not icon_path:
        return None
    img = _load_icon_file(icon_path)
    if img is None:
        return None
    return _save_png(img, file_path.lower())


def pick_file_dialog() -> Optional[str]:
    title = "选择要快速启动的软件"
    patterns = "*.desktop *.sh *.AppImage *.py *.bin"
    for tool, args in (
        ("zenity", ["zenity", "--file-selection", f"--title={title}",
                    f"--file-filter=应用程序与快捷方式 | {patterns}"]),
        ("kdialog", ["kdialog", "--getopenfilename", os.path.expanduser("~"),
                     f"{patterns}|应用程序与快捷方式"]),
        ("yad", ["yad", "--file-selection", f"--title={title}",
                 f"--file-filter={patterns}"]),
    ):
        if shutil.which(tool):
            try:
                p = subprocess.run(args, capture_output=True, text=True, timeout=300)
                out = (p.stdout or "").strip()
                if p.returncode == 0 and out:
                    return out
            except Exception:
                continue
    return None
