"""Integration check with a live HTTP server, offline outbox, replay, and accelerated timers."""

import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from urllib.request import Request, urlopen
from urllib.parse import urljoin
from darkforest.observers.reporter import Reporter


class DeliveryTest(unittest.TestCase):
    def test_delivery_and_health(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            key = root / "key"
            key.write_text("test" * 12)
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                port = sock.getsockname()[1]
            url = f"http://127.0.0.1:{port}"
            env = {
                **os.environ,
                "CANVAS_ORIGIN": "http://canvas.invalid",
                "DARKFOREST_DB": str(root / "state"),
                "DARKFOREST_KEY_FILE": str(key),
                "DARKFOREST_PORT": str(port),
                "STALL_SECONDS": "2",
                "STALE_SECONDS": "1",
            }
            rep = Reporter(root / "queue", url + "/ingest", key)
            t = time.time()
            node = "session:diagnostic"
            with rep.db:
                rep.emit(node, t, "turn", "a", state="running", progress=t)
            original = rep.db.execute("SELECT payload FROM queue").fetchone()[0]
            rep.db.close()
            rep = Reporter(root / "queue", url + "/ingest", key)
            # Launch a separate producer process on the offline queue.
            proc = subprocess.Popen(
                [
                    sys.executable,
                    "-c",
                    "from darkforest.observers.reporter import Reporter;import sys;Reporter(*sys.argv[1:]).delivery()",
                    str(root / "queue"),
                    url + "/ingest",
                    str(key),
                ],
                cwd=Path(__file__).resolve().parents[2],
            )

            def server():
                return subprocess.Popen(
                    [sys.executable, "-m", "darkforest.web"],
                    cwd=Path(__file__).resolve().parents[2],
                    env=env,
                )

            backend = None
            try:
                time.sleep(0.25)
                backend = server()

                def snap():
                    return json.load(urlopen(url + "/snapshot", timeout=1))

                def wait(f):
                    stop = time.monotonic() + 7
                    while time.monotonic() < stop:
                        try:
                            result = f()
                            if result:
                                return result
                        except (OSError, IndexError):
                            pass
                        time.sleep(0.05)
                    self.fail("Timed out waiting for observation")

                def emit(kind, **data):
                    stamp = time.time()
                    with rep.db:
                        rep.emit(node, stamp, kind, str(stamp), **data)

                wait(lambda: snap()["nodes"][0]["badge"] == "stale")
                for mount in ("/", "/dark-forest/"):
                    with urlopen(url + mount) as page:
                        scripts = re.findall(r'<script\b[^>]*\bsrc="([^"]+)"', page.read().decode())
                    self.assertIn("./app.js", scripts)
                    for script in scripts:
                        with self.subTest(mount=mount, script=script), urlopen(urljoin(url + mount, script)) as asset:
                            self.assertEqual(asset.headers.get_content_type(), "text/javascript")
                            self.assertTrue(asset.read())
                self.assertEqual(snap()["nodes"][0]["progress"], t)
                while time.time() - t < 2.1:
                    time.sleep(0.05)
                emit("heartbeat", contact=time.time())
                wait(lambda: snap()["nodes"][0]["badge"] == "possibly hung")
                emit("heartbeat", contact=time.time())
                emit(
                    "activity",
                    state="waiting",
                    activity="waiting",
                    progress=time.time(),
                )
                wait(lambda: snap()["nodes"][0]["state"] == "waiting")
                self.assertEqual(snap()["nodes"][0]["badge"], "")
                emit("outcome", state="failed", activity="idle", progress=time.time())
                wait(lambda: snap()["nodes"][0]["badge"] == "confirmed error")
                version = snap()["version"]
                backend.terminate()
                backend.wait()
                backend = server()
                wait(lambda: snap()["version"] == version)
                request = Request(
                    url + "/ingest",
                    data=("[" + original + "]").encode(),
                    headers={"Authorization": "Bearer " + key.read_text()},
                )
                self.assertEqual(urlopen(request).status, 204)
                self.assertEqual(snap()["version"], version)
                self.assertEqual(snap()["nodes"][0]["badge"], "confirmed error")
            finally:
                proc.terminate()
                proc.wait()
                if backend:
                    backend.terminate()
                    backend.wait()
                rep.db.close()


if __name__ == "__main__":
    unittest.main()
