"""CLI and end-to-end integration tests for the M9 root feed.

Synthetic fixtures only — every id, key, origin and payload below is
invented. No network, no real Canvas, no M8 contact, no credentials, no
environment access: the observer opener and the ingest sender are
injected fakes, and ``main()`` integrations monkeypatch the CLI's
builder hooks. Key files live in private temp directories.

Run from the repository root:

    python3 -m unittest discover -s tools/m9/feed/tests -t .
"""

import json
import os
import sys
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stderr
from io import StringIO
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[4]))

from tools.m9.feed import FeedError  # noqa: E402
from tools.m9.feed import cli  # noqa: E402

SCOPE = "99999999-9999-4999-8999-999999999999"
WORKSPACE = "/synthetic/workspace"
CREATED = "2024-01-01T00:00:00Z"
ROOT_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
ROOT_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
CHILD = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
OBSERVER_ORIGIN = "https://canvas.example.invalid"
INGEST_URL = "https://m9-ingest.example.invalid/dark-forest/ingest"
OBSERVER_KEY = "synthetic-observer-bearer"
INGEST_KEY = "synthetic-ingest-bearer"


def conversation(cid, parent=None, *, children=(), status="idle"):
    return {
        "id": cid,
        "parent_conversation_id": parent,
        "tags": {"forestroot": SCOPE},
        "workspace": {"working_dir": WORKSPACE},
        "created_at": CREATED,
        "execution_status": status,
        "sub_conversation_ids": list(children),
    }


def roots_payload(roots, pending=(), scope=SCOPE):
    return {"scope": scope, "roots": list(roots), "pending": list(pending)}


class FakeResponse:
    def __init__(self, status, body):
        self.status = status
        self._body = body

    def read(self):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class FakeOpener:
    """Scripted opener: queued (status, body) tuples or exceptions."""

    def __init__(self, script):
        self.script = list(script)
        self.requests = []

    def open(self, request, timeout=None):
        self.requests.append(request)
        if not self.script:
            raise AssertionError("unexpected extra HTTP call")
        item = self.script.pop(0)
        if isinstance(item, tuple) and len(item) == 1:
            item, = item
        if isinstance(item, Exception):
            raise item
        return FakeResponse(item[0], item[1])


def http_error(code):
    return urllib.error.HTTPError("https://synthetic.invalid", code,
                                  "synthetic", {}, None)


class KeyFixture(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="m9-cli-test-")
        self.addCleanup(self._tmp.cleanup)
        self.key_dir = os.path.join(self._tmp.name, "keys")
        os.mkdir(self.key_dir, 0o700)
        self.observer_key = self.write_key("observer", OBSERVER_KEY)
        self.ingest_key = self.write_key("ingest", INGEST_KEY)

    def write_key(self, name, content):
        path = os.path.join(self.key_dir, name)
        Path(path).write_text(content + "\n")
        os.chmod(path, 0o600)
        return path

    def store_path(self, name="m9feed.sqlite"):
        return os.path.join(self._tmp.name, name)


class OriginTests(KeyFixture):
    def test_safe_origin_https(self):
        self.assertIsNotNone(cli._safe_origin(OBSERVER_ORIGIN,
                                              allow_loopback_http=True))
        self.assertIsNotNone(cli._safe_origin(OBSERVER_ORIGIN,
                                              allow_loopback_http=False))

    def test_loopback_http_only_when_allowed(self):
        for url in ("http://localhost:18000", "http://127.0.0.1:18000"):
            self.assertIsNotNone(cli._safe_origin(url,
                                                  allow_loopback_http=True))
            with self.assertRaises(ValueError):
                cli._safe_origin(url, allow_loopback_http=False)

    def test_unsafe_origins_rejected(self):
        for bad in ("http://canvas.example.invalid", "ftp://localhost",
                    "https://user:pass@canvas.example.invalid",
                    "https://canvas.example.invalid/path",
                    "https://canvas.example.invalid?q=1",
                    "https://canvas.example.invalid#frag",
                    "https://canvas exampl.invalid", "not-a-url"):
            with self.assertRaises(ValueError, msg=bad):
                cli._safe_origin(bad, allow_loopback_http=True)


class KeyFileTests(KeyFixture):
    def test_valid_key(self):
        self.assertEqual(cli._read_key(self.observer_key), OBSERVER_KEY)

    def test_empty_and_control_chars_rejected(self):
        empty = self.write_key("empty", "   ")
        with self.assertRaises(ValueError):
            cli._read_key(empty)
        bad = os.path.join(self.key_dir, "bad")
        Path(bad).write_text("syn\x00thetic")
        with self.assertRaises(ValueError):
            cli._read_key(bad)

    def test_missing_key_file_raises_oserror(self):
        with self.assertRaises(OSError):
            cli._read_key(os.path.join(self.key_dir, "nope"))


class ObserverClientTests(KeyFixture):
    def build(self, script):
        opener = FakeOpener(script)
        observer = cli.build_observer(OBSERVER_ORIGIN, self.observer_key,
                                      opener=opener)
        return observer, opener

    def test_roots_success_with_bearer_and_exact_path(self):
        payload = roots_payload([ROOT_A])
        observer, opener = self.build([(200, json.dumps(payload).encode())])
        self.assertEqual(observer.roots(), payload)
        request = opener.requests[0]
        self.assertEqual(request.full_url, OBSERVER_ORIGIN + cli.ROOTS_PATH)
        self.assertEqual(request.get_method(), "GET")
        self.assertEqual(request.headers["Authorization"],
                         "Bearer " + OBSERVER_KEY)

    def test_roots_errors_are_observer_errors(self):
        for script in ([(500, None)], [(http_error(404),)],
                       [(200, b"not json")], [(200, b"[1,2]")],
                       [(OSError("synthetic"),)]):
            observer, _ = self.build(script)
            with self.assertRaises(cli.ObserverError):
                observer.roots()

    def test_metadata_success_and_404(self):
        info = conversation(ROOT_A)
        observer, opener = self.build([(200, json.dumps(info).encode()),
                                       (404, None)])
        self.assertEqual(observer.metadata(ROOT_A), info)
        self.assertIsNone(observer.metadata(ROOT_B))  # valid 404 = missing
        request = opener.requests[1]
        self.assertEqual(request.full_url,
                         OBSERVER_ORIGIN + cli.METADATA_PREFIX + ROOT_B)
        self.assertEqual(request.headers["Authorization"],
                         "Bearer " + OBSERVER_KEY)

    def test_metadata_errors_are_never_missing(self):
        # Errors/partial results raise — they are NOT evidence of
        # disappearance (the library turns them into incomplete branches).
        for script in ([(500, None)], [(http_error(403),)],
                       [(200, b"truncated")], [(200, b"[1]")],
                       [(OSError("synthetic"),)]):
            observer, _ = self.build(script)
            with self.assertRaises(cli.ObserverError):
                observer.metadata(ROOT_A)

    def test_metadata_rejects_noncanonical_id_without_http(self):
        observer, opener = self.build([])
        with self.assertRaises(cli.ObserverError):
            observer.metadata(ROOT_A.upper())
        self.assertEqual(opener.requests, [])

    def test_observer_rejects_unsafe_origin_or_key(self):
        with self.assertRaises(ValueError):
            cli.build_observer("http://canvas.example.invalid",
                               self.observer_key)
        with self.assertRaises(OSError):
            cli.build_observer(OBSERVER_ORIGIN,
                               os.path.join(self.key_dir, "nope"))


class SendClientTests(KeyFixture):
    def test_https_and_pinned_path_required(self):
        for bad in ("http://m9.example.invalid/dark-forest/ingest",
                    "https://m9.example.invalid/other",
                    "https://m9.example.invalid",
                    "https://user:pass@m9.example.invalid/dark-forest/ingest",
                    "https://m9.example.invalid/dark-forest/ingest?q=1",
                    "https://m9.example.invalid/dark-forest/ingest#f"):
            with self.assertRaises(FeedError, msg=bad) as caught:
                cli.build_send(bad, self.ingest_key)
            self.assertEqual(caught.exception.code, "invalid_ingest_url")

    def test_send_posts_json_array_with_m9_bearer(self):
        opener = FakeOpener([(204, b"")])
        send = cli.build_send(INGEST_URL, self.ingest_key, opener=opener)
        batch = [{"id": "x", "node": "canvas:" + ROOT_A, "t": 1.0,
                  "kind": "create", "data": {}}]
        self.assertEqual(send(batch), 204)
        request = opener.requests[0]
        self.assertEqual(request.full_url, INGEST_URL)
        self.assertEqual(request.get_method(), "POST")
        self.assertEqual(request.headers["Authorization"],
                         "Bearer " + INGEST_KEY)
        self.assertEqual(json.loads(request.data), batch)

    def test_send_surfaces_http_status(self):
        opener = FakeOpener([(http_error(500),)])
        send = cli.build_send(INGEST_URL, self.ingest_key, opener=opener)
        self.assertEqual(send([{}]), 500)

    def test_send_rejects_missing_key(self):
        with self.assertRaises(OSError):
            cli.build_send(INGEST_URL, os.path.join(self.key_dir, "nope"))


class CliMainValidationTests(KeyFixture):
    def base_argv(self, **overrides):
        argv = ["--store", self.store_path(), "--scope", SCOPE,
                "--workspace", WORKSPACE,
                "--observer-origin", OBSERVER_ORIGIN,
                "--observer-key-file", self.observer_key,
                "--ingest-url", INGEST_URL,
                "--ingest-key-file", self.ingest_key]
        argv[1] = overrides.pop("store", argv[1])
        argv[3] = overrides.pop("scope", argv[3])
        argv[5] = overrides.pop("workspace", argv[5])
        argv[7] = overrides.pop("observer_origin", argv[7])
        argv[9] = overrides.pop("observer_key", argv[9])
        argv[11] = overrides.pop("ingest_url", argv[11])
        argv[13] = overrides.pop("ingest_key", argv[13])
        return argv

    def run_main(self, argv):
        stderr = StringIO()
        with redirect_stderr(stderr):
            code = cli.main(argv)
        return code, stderr.getvalue().strip()

    def test_all_arguments_required(self):
        with self.assertRaises(SystemExit) as caught:
            cli.main([])
        self.assertEqual(caught.exception.code, 2)

    def test_bad_scope_before_any_io(self):
        code, text = self.run_main(
            self.base_argv(scope="not-a-uuid"))
        self.assertEqual((code, text), (1, "invalid_scope"))
        self.assertFalse(os.path.exists(self.store_path()))

    def test_bad_workspace(self):
        code, text = self.run_main(self.base_argv(workspace="relative"))
        self.assertEqual((code, text), (1, "invalid_workspace"))

    def test_memory_store_refused(self):
        code, text = self.run_main(self.base_argv(store=":memory:"))
        self.assertEqual((code, text), (1, "not_private"))

    def test_relative_store_refused(self):
        code, text = self.run_main(self.base_argv(store="rel.sqlite"))
        self.assertEqual((code, text), (1, "not_private"))
        self.assertFalse(Path("rel.sqlite").exists())

    def test_bad_observer_origin_is_configuration(self):
        code, text = self.run_main(
            self.base_argv(observer_origin="http://canvas.example.invalid"))
        self.assertEqual((code, text), (1, "configuration"))

    def test_missing_observer_key_is_configuration(self):
        code, text = self.run_main(
            self.base_argv(observer_key=os.path.join(self.key_dir, "nope")))
        self.assertEqual((code, text), (1, "configuration"))

    def test_http_ingest_is_invalid_ingest_url(self):
        code, text = self.run_main(
            self.base_argv(ingest_url="http://m9.example.invalid"
                                      "/dark-forest/ingest"))
        self.assertEqual((code, text), (1, "invalid_ingest_url"))

    def test_wrong_ingest_path_is_invalid_ingest_url(self):
        code, text = self.run_main(
            self.base_argv(ingest_url="https://m9.example.invalid/other"))
        self.assertEqual((code, text), (1, "invalid_ingest_url"))


class FakeObserver:
    """Injected observer for main() integration: scripted roots + tree."""

    def __init__(self, payload, tree, roots_error=None):
        self.payload = payload
        self.tree = dict(tree)
        self.roots_error = roots_error
        self.calls = []

    def roots(self):
        self.calls.append("roots")
        if self.roots_error is not None:
            raise self.roots_error
        return self.payload

    def metadata(self, cid):
        self.calls.append(cid)
        if cid not in self.tree:
            raise AssertionError("unauthorized metadata fetch: " + cid)
        value = self.tree[cid]
        if value == "raise":
            raise cli.ObserverError("synthetic observer failure")
        return value


class CliIntegrationTests(KeyFixture):
    """End-to-end main() runs with injected observer/sender fakes."""

    def setUp(self):
        super().setUp()
        self.store = self.store_path()
        self.tree = {ROOT_A: conversation(ROOT_A, children=[CHILD]),
                     CHILD: conversation(CHILD, parent=ROOT_A)}
        self.payload = roots_payload([ROOT_A])

    def patch(self, observer, send):
        # Guarded: only the FIRST patch captures the true originals, so a
        # second patch within one test can never clobber the restore.
        if not hasattr(self, "_orig_observer"):
            self._orig_observer = cli.build_observer
            self._orig_send = cli.build_send
        cli.build_observer = lambda origin, key_file: observer
        cli.build_send = lambda url, key_file: send
        self.addCleanup(self._restore)

    def _restore(self):
        if hasattr(self, "_orig_observer"):
            cli.build_observer = self._orig_observer
            cli.build_send = self._orig_send
            del self._orig_observer
            del self._orig_send

    def base_argv(self):
        return ["--store", self.store, "--scope", SCOPE,
                "--workspace", WORKSPACE,
                "--observer-origin", OBSERVER_ORIGIN,
                "--observer-key-file", self.observer_key,
                "--ingest-url", INGEST_URL,
                "--ingest-key-file", self.ingest_key]

    def run_main(self):
        stderr = StringIO()
        with redirect_stderr(stderr):
            code = cli.main(self.base_argv())
        return code, stderr.getvalue().strip()

    def test_complete_loop_drains_to_204(self):
        sent = []

        def send(batch):
            sent.extend(batch)
            return 204

        observer = FakeObserver(self.payload, self.tree)
        self.patch(observer, send)
        code, text = self.run_main()
        self.assertEqual((code, text), (0, ""))
        # ROOT_A + CHILD: create + workspace each; idle emits no state.
        self.assertEqual(len(sent), 4)
        self.assertTrue(all(p["kind"] in {"create", "metadata"} for p in sent))
        self.assertFalse(os.path.exists(self.store) and
                         _pending(self.store) > 0)

    def test_incomplete_branch_exits_3_without_reconciling(self):
        def send(batch):
            return 204

        tree = dict(self.tree)
        tree[ROOT_A] = "raise"  # observer error: NOT disappearance
        observer = FakeObserver(self.payload, tree)
        self.patch(observer, send)
        code, text = self.run_main()
        self.assertEqual((code, text), (3, ""))
        # The incomplete poll commits its (empty) traversal but emits no
        # archive: no root snapshot, no delivered events, nothing guessed.
        self.assertIsNone(_snapshot(self.store, ROOT_A))
        self.assertEqual(_events(self.store), [])

    def test_roots_transport_failure_is_hard_no_poll(self):
        observer = FakeObserver(self.payload, self.tree,
                                roots_error=cli.ObserverError("down"))
        self.patch(observer, lambda batch: 204)
        code, text = self.run_main()
        self.assertEqual((code, text), (1, "unavailable"))
        # No poll ran: the store was never even created.
        self.assertFalse(os.path.exists(self.store))

    def test_scope_mismatch_exits_1(self):
        observer = FakeObserver(roots_payload([ROOT_A], scope=ROOT_B),
                                self.tree)
        self.patch(observer, lambda batch: 204)
        code, text = self.run_main()
        self.assertEqual((code, text), (1, "scope_mismatch"))

    def test_delivery_failure_keeps_rows_for_retry(self):
        attempts = {"n": 0}
        batches = []

        def send(batch):
            batches.append(batch)
            attempts["n"] += 1
            return 500 if attempts["n"] == 1 else 204

        observer = FakeObserver(self.payload, self.tree)
        self.patch(observer, send)
        code, text = self.run_main()
        self.assertEqual((code, text), (1, "delivery_unconfirmed"))
        self.assertEqual(_pending(self.store), 4)
        # Second invocation: the same roots state adds nothing; the
        # pending rows replay and the retry confirms.
        code, text = self.run_main()
        self.assertEqual((code, text), (0, ""))
        self.assertEqual(_pending(self.store), 0)
        self.assertEqual(len(batches), 2)
        self.assertEqual(len(batches[1]), 4)

    def test_pending_root_absent_is_honest_not_guessed(self):
        observer = FakeObserver(
            roots_payload([ROOT_A], pending=[ROOT_A]),
            {ROOT_A: None})
        sent = []
        self.patch(observer, lambda batch: (sent.extend(batch), 204)[1])
        code, text = self.run_main()
        self.assertEqual((code, text), (0, ""))
        self.assertEqual(sent, [])  # pending: never confirmed, never archived


def _pending(store_path):
    import sqlite3
    probe = sqlite3.connect(store_path)
    try:
        return probe.execute("SELECT COUNT(*) FROM events").fetchone()[0]
    finally:
        probe.close()


def _events(store_path):
    import sqlite3
    probe = sqlite3.connect(store_path)
    try:
        return [json.loads(row[0]) for row in
                probe.execute("SELECT payload FROM events ORDER BY rowid")]
    finally:
        probe.close()


def _snapshot(store_path, cid):
    import sqlite3
    probe = sqlite3.connect(store_path)
    try:
        row = probe.execute("SELECT snapshot FROM nodes WHERE cid=?",
                            (cid,)).fetchone()
        return json.loads(row[0]) if row else None
    finally:
        probe.close()


if __name__ == "__main__":
    unittest.main()
