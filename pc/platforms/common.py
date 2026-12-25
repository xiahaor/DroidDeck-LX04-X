from __future__ import annotations

import base64
import io
import subprocess
from pathlib import Path
from typing import List, Tuple

from PIL import Image


def extract_cover_and_color(raw_bytes: bytes) -> Tuple[str, str, bool]:
    """Resize album/video thumbnail (up to 240px) and extract a dark ambient tint."""
    img = Image.open(io.BytesIO(raw_bytes)).convert("RGB")
    w, h = img.size
    is_wide = bool(h > 0 and (w / float(h)) >= 1.32)
    img_small = img.copy()
    img_small.thumbnail((240, 240), Image.Resampling.LANCZOS)
    buf = io.BytesIO()
    img_small.save(buf, format="JPEG", quality=80, optimize=True)
    b64 = base64.b64encode(buf.getvalue()).decode("ascii")

    tiny = img_small.resize((8, 8), Image.Resampling.BILINEAR)
    pixels = list(tiny.getdata())
    r = sum(p[0] for p in pixels) / len(pixels)
    g = sum(p[1] for p in pixels) / len(pixels)
    b = sum(p[2] for p in pixels) / len(pixels)
    scale = 0.42
    r_d = max(24, min(115, int(r * scale)))
    g_d = max(24, min(115, int(g * scale)))
    b_d = max(30, min(125, int(b * scale)))
    color_hex = f"#{r_d:02X}{g_d:02X}{b_d:02X}"
    return b64, color_hex, is_wide


def icons_dir() -> Path:
    from config_store import get_app_base_dir

    d = get_app_base_dir() / "icons"
    d.mkdir(parents=True, exist_ok=True)
    return d


def run(cmd: List[str], timeout: float = 4.0) -> Tuple[int, str]:
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return p.returncode, (p.stdout or "").strip()
    except Exception:
        return -1, ""
