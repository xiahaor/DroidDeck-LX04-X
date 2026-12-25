"""Cross-platform backend selection.

Business modules import ``backend`` from this package and call a small set of
platform-neutral functions.  All OS-specific code lives under ``platforms/win32``
or ``platforms/linux``.
"""
from __future__ import annotations

import sys

IS_WIN = sys.platform == "win32"
IS_LINUX = sys.platform.startswith("linux")

if IS_WIN:
    from . import win32 as backend
elif IS_LINUX:
    from . import linux as backend
else:
    raise RuntimeError(f"Unsupported platform: {sys.platform}")

__all__ = ["backend", "IS_WIN", "IS_LINUX"]
