"""Load the web service settings with an isolated key and Canvas origin for tests."""

import os
import tempfile
from pathlib import Path
from unittest.mock import patch

_credentials = tempfile.TemporaryDirectory()
KEY = Path(_credentials.name) / "ingest.key"
KEY.write_text("test" * 10)
with patch.dict(os.environ, DARKFOREST_KEY_FILE=str(KEY), CANVAS_ORIGIN="https://canvas.test"):
    from darkforest.web import settings as settings
