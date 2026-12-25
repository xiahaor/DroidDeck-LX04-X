from __future__ import annotations

import os
import tempfile


def acquire_single_instance():
    """Return a lock handle if this is the only instance, else None."""
    try:
        import fcntl

        path = os.path.join(tempfile.gettempdir(), f"droiddeck-{os.getuid()}.lock")
        f = open(path, "w")
        try:
            fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            f.close()
            return None
        f.write(str(os.getpid()))
        f.flush()
        return f
    except Exception:
        return object()
