"""Test package bootstrap for the hyphenated agent-canvas directory.

Adds the package directory to sys.path so `import bootstrap` works when the
suite is discovered, then registers the `agent_canvas` package.
"""

from __future__ import annotations

import sys
from pathlib import Path

_PKG_DIR = Path(__file__).resolve().parents[1]
if str(_PKG_DIR) not in sys.path:
    sys.path.insert(0, str(_PKG_DIR))

import bootstrap  # noqa: E402

bootstrap.load()
