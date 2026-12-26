"""Bootstrap loader for the hyphenated `agent-canvas` directory.

The package directory is `integrations/agent-canvas/` (hyphen required by the
N-workstream ownership path). Python cannot import hyphenated directory names
directly, so this module registers the directory as the module `agent_canvas`
via importlib, using the directory itself as the submodule search location.
No symlinks are created and nothing is installed.

Usage (tests / future integration slots):

    import sys
    sys.path.insert(0, "<repo>/integrations/agent-canvas")
    import bootstrap
    agent_canvas = bootstrap.load()
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

PACKAGE_NAME = "agent_canvas"


def load(force: bool = False):
    """Register and return the `agent_canvas` package from this directory."""
    if not force and PACKAGE_NAME in sys.modules:
        return sys.modules[PACKAGE_NAME]
    pkg_dir = Path(__file__).resolve().parent
    spec = importlib.util.spec_from_file_location(
        PACKAGE_NAME,
        pkg_dir / "__init__.py",
        submodule_search_locations=[str(pkg_dir)],
    )
    if spec is None or spec.loader is None:  # pragma: no cover
        raise ImportError(f"cannot load package from {pkg_dir}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[PACKAGE_NAME] = module
    try:
        spec.loader.exec_module(module)
    except BaseException:
        sys.modules.pop(PACKAGE_NAME, None)
        raise
    return module
