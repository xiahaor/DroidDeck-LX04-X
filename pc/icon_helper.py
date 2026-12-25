from __future__ import annotations

import base64
import hashlib
import io
import os
from typing import Dict, Optional

from PIL import Image

from platforms import backend
from platforms.common import icons_dir

# Platform-specific
extract_icon_from_path = backend.extract_icon_from_path
pick_exe_via_dialog = backend.pick_file_dialog


def get_icons_dir():
    return icons_dir()


def save_uploaded_icon(raw_bytes: bytes) -> Optional[str]:
    """Normalize uploaded PNG/JPG/ICO image into 96x96 transparent PNG and save to icons/."""
    try:
        img = Image.open(io.BytesIO(raw_bytes)).convert("RGBA")
        img.thumbnail((96, 96), Image.Resampling.LANCZOS)
        canvas = Image.new("RGBA", (96, 96), (0, 0, 0, 0))
        canvas.paste(img, ((96 - img.width) // 2, (96 - img.height) // 2), img)
        buf = io.BytesIO()
        canvas.save(buf, format="PNG", optimize=True)
        data = buf.getvalue()
        fname = "usr_" + hashlib.md5(data).hexdigest()[:10] + ".png"
        (icons_dir() / fname).write_bytes(data)
        return fname
    except Exception:
        return None


def collect_referenced_icons_b64(deck_config: dict) -> Dict[str, str]:
    out: Dict[str, str] = {}
    d = icons_dir()
    for page in deck_config.get("pages", []):
        for btn in page.get("buttons", []):
            fname = (btn.get("icon_image") or "").strip()
            if fname and fname not in out:
                p = d / os.path.basename(fname)
                if p.exists():
                    try:
                        out[fname] = base64.b64encode(p.read_bytes()).decode("ascii")
                    except Exception:
                        pass
    return out
