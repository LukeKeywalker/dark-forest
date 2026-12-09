import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from darkforest.web import settings
from darkforest.web.server import Handler


class PortableServiceTests(unittest.TestCase):
    def test_ingest_key_is_private_stable_and_created_in_configured_directory(self):
        with TemporaryDirectory() as tmp:
            key = Path(tmp) / "new" / "ingest.key"
            token = settings.ingest_token(key)
            self.assertGreaterEqual(len(token), 32)
            self.assertEqual(key.stat().st_mode & 0o777, 0o600)
            self.assertEqual(settings.ingest_token(key), token)
            key.write_text("invalid")
            with self.assertRaises(ValueError):
                settings.ingest_token(key)

    def test_optional_features_require_explicit_configuration(self):
        with patch.object(settings, "MANAGE_SOCKET", ""), patch.object(settings, "ORIGIN", ""), \
                patch.object(settings, "ENABLE_PLANT", False), patch.object(settings, "ENABLE_EXPLANATIONS", False):
            self.assertEqual(settings.capabilities(), {"plant": False, "explanations": False, "management": False})
            with patch.object(settings, "MANAGE_SOCKET", "/test/management.sock"):
                self.assertEqual(settings.capabilities(), {"plant": False, "explanations": False, "management": True})

    def test_plant_only_forwards_an_enabled_same_origin_browser_request(self):
        handler = Handler.__new__(Handler)
        action = {"action": "choices"}
        body = json.dumps(action).encode()
        response = {"workspaces": [], "profiles": []}
        handler.client_address = ("127.0.0.1", 42)
        handler.path = "/dark-forest/plant"
        handler.headers = {"Origin": "http://forest.example", "Host": "localhost:8765",
                           "Content-Type": "application/json", "Content-Length": str(len(body))}
        handler.rfile = io.BytesIO(body)
        handler.send_error = lambda status: status
        handler.send = lambda status, data, mime: (status, json.loads(data))
        with patch.object(settings, "ORIGIN", "https://canvas.example"), \
                patch.object(settings, "MANAGE_SOCKET", "/test/management.sock"), \
                patch.object(settings, "ENABLE_PLANT", False), \
                patch("darkforest.web.server.explanations.exchange",
                      return_value={"ok": True, "result": response}) as exchange:
            self.assertEqual(handler.do_POST(), 404)
            with patch.object(settings, "ENABLE_PLANT", True):
                self.assertEqual(handler.do_POST(), 403)
                exchange.assert_not_called()
                handler.headers["Origin"] = "http://localhost:8765"
                self.assertEqual(handler.do_POST(), (200, response))
                exchange.assert_called_once_with(settings.MANAGE_SOCKET, {"action": "plant", "request": action})
