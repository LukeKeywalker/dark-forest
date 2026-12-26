"""Process isolation, frozen clock and deterministic identities for the M5-A fixture.

Everything in here is synthetic. `isolate()` must run BEFORE any `darkforest`
import: the legacy settings module reads its environment at import time, so the
isolation variables (state dir, database, key file, badge budgets) have to be
pinned first. No network, no sockets and no Canvas service are ever touched;
`DARKFOREST_MANAGE_SOCKET` is explicitly removed so the legacy capability
flags stay false and no management dispatch can happen.
"""

import os
import sys
import time
import uuid
from contextlib import contextmanager
from pathlib import Path

# tools/migration/legacy/env.py -> repository root
REPO_ROOT = Path(__file__).resolve().parents[3]

NOW = 1767225600.0  # 2026-01-01T00:00:00Z; the one frozen clock of the fixture
STALE = 60.0
STALL = 300.0


def isolate(run_dir: Path) -> Path:
    """Point every legacy settings path inside RUN_DIR; must precede darkforest imports."""
    state = run_dir / "state"
    state.mkdir(parents=True, exist_ok=True)
    os.environ["DARKFOREST_STATE_DIR"] = str(state)
    os.environ["DARKFOREST_DB"] = str(state / "dashboard.sqlite")
    os.environ["DARKFOREST_KEY_FILE"] = str(state / "ingest.key")
    os.environ["STALE_SECONDS"] = str(int(STALE))
    os.environ["STALL_SECONDS"] = str(int(STALL))
    os.environ.pop("CANVAS_ORIGIN", None)
    os.environ.pop("DARKFOREST_MANAGE_SOCKET", None)
    os.environ.pop("DARKFOREST_ENABLE_PLANT", None)
    os.environ.pop("DARKFOREST_ENABLE_EXPLANATIONS", None)
    # Defensive: remove any real service/endpoint env before the legacy
    # settings module is imported (the run itself uses `env -i`).
    for name in ("DARKFOREST_HOST", "DARKFOREST_PORT", "DARKFOREST_READ_CLIENTS",
                 "DARKFOREST_PUBLIC_ORIGIN", "XDG_STATE_HOME"):
        os.environ.pop(name, None)
    root = str(REPO_ROOT)
    if root not in sys.path:
        sys.path.insert(0, root)
    return state


@contextmanager
def frozen_time(now: float):
    """Freeze time.time in this process only (legacy snapshot/jobs read the clock)."""
    real = time.time
    time.time = lambda: now
    try:
        yield
    finally:
        time.time = real


class DeterministicUuid4:
    """Replaceable uuid4 stand-in: uuid.UUID(int=n) for n = 1, 2, 3, ...

    The legacy explanation jobs mint run UUIDs with uuid4; the fixture replaces
    `darkforest.web.history_explanations.uuid4` with this factory so backup and
    oracle files are byte-reproducible across runs.
    """

    def __init__(self):
        self.next_value = 1

    def __call__(self) -> uuid.UUID:
        value = self.next_value
        self.next_value += 1
        return uuid.UUID(int=value)
