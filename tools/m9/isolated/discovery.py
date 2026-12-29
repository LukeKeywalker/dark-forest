"""Isolated two-user acceptance: the REAL M9 feed library against the
REAL pinned loopback HTTPS origins.

This module owns ONE function::

    reconcile(directory, scope, workspace, canvas_origin, forest_origin,
              observer_token, ingest_token, ca_path, expected_id)

ALL POSITIONAL STRINGS (no defaults, no keyword-only):

* ``directory``     — ABSOLUTE private scratch directory for the durable
  private cursor (the feed's own SQLite store). The feed library's
  storage guards enforce privacy (directory exists, no symlinked
  ancestors, mode 0700, uid-owned; file 0600, no sidecars) — a
  non-private directory fails closed as ``not_private``.
* ``scope``         — the FRESH canonical UUID forestroot scope marker
  shared by this workspace's roots (NOT an M8 conversation; ``RootFeed``
  validates it — ``invalid_scope``).
* ``workspace``     — the exact absolute working directory string
  (``invalid_workspace`` on shape violation; never stat'ed).
* ``canvas_origin`` — bare HTTPS origin of the scope-restricted observer
  API (``/api/df-m9/roots`` + ``/api/df-m9/metadata/<uuid>``). Validated
  with the CLI's origin discipline (``_safe_origin``); the operator
  Bearer is ``observer_token`` — separate from the ingest token.
* ``forest_origin`` — bare HTTPS origin of the distinct M9 private
  server; the ingestion path is the PINNED constant
  ``/dark-forest/ingest`` (``cli.INGEST_PATH``), never configurable.
* ``observer_token`` / ``ingest_token`` — the two DISTINCT Bearer
  secrets. Held in memory ONLY: they travel in HTTP headers, are never
  written to disk, never appear in any exception, and must be nonempty
  printable ASCII (header-injection safe; ``configuration`` otherwise).
* ``ca_path``       — path to the CA certificate verifying the pinned
  loopback HTTPS origins (``ssl.create_default_context(cafile=...)``).
* ``expected_id``   — the bare canonical UUID of the ONE root this
  acceptance run expects (``bad_metadata`` if not canonical).

What one call proves (acceptance assertions — every violation raises a
CLOSED code, nothing is guessed):

1. The roots response lists ``expected_id`` as CONFIRMED (in ``roots``,
   NOT in ``pending``) and NO other root (every listed id canonicalizes
   to ``expected_id``).
2. REAL metadata: the scoped metadata GET returns in-scope metadata
   (``tags.forestroot`` == scope + exact workspace) — an incomplete
   fetch is ``unavailable``, never disappearance; a complete poll that
   fails to create the root is ``bad_metadata``.
3. FIRST-POLL CREATION: on an empty store the first poll emits the root
   creation (``created >= 1``).
4. DUPLICATE/POLL IDEMPOTENCE: re-polling the same roots emits NO new
   events (``created == 0``, ``archived == 0``, ``duplicate_roots == 1``).
5. 204-ONLY DELIVERY: the library deletes queued events only on HTTP
   204; any other status fails closed (``delivery_unconfirmed``) and the
   remainder stays pending for retry.
6. RESTART DEDUP: the cursor persists in ``directory``; after close +
   reopen (and a fresh real roots GET), the same root is deduplicated
   (``duplicate_roots == 1``, ``created == 0``), never re-created.

A REPEAT call on the same directory takes the dedup branch honestly:
the root is already mirrored, so ``created == 0`` and
``duplicate_roots >= 1`` — creation is never re-claimed.

Return value: a COUNTS-ONLY dict (integer values, no ids, no strings,
no secrets)::

    {"created": int, "updated": int, "archived": int,
     "delivered": int, "duplicates": int, "pending": int}

``duplicates`` sums the dedup counters of the three polls; ``pending``
is the post-restart queue depth (asserted 0 — everything delivered).

Error discipline — CLOSED CODES ONLY, values never echoed:

* Library-domain failures propagate ``tools.m9.feed.FeedError`` with its
  closed vocabulary (``invalid_scope``, ``invalid_workspace``,
  ``not_private``, ``unrelated_schema``, ``storage``, ``config_mismatch``,
  ``scope_mismatch``, ``bad_metadata``, ``edge_mismatch``, ``cycle``,
  ``depth``, ``overflow``, ``root_overlap``, ``delivery_unconfirmed``,
  ``bad_send_result``, ``closed``).
* Setup/transport failures raise ``ClosedCodeError`` carrying the
  CLI-level closed codes from contract.md — ``configuration`` (bad
  argument shapes, missing/insecure CA file) or ``unavailable``
  (observer/ingest transport failure, incomplete metadata). These are
  the two documented codes that sit outside FeedError's library
  vocabulary; they never carry payload, id, path or credential content.
* Acceptance-report violations map: incomplete fetch / non-complete
  poll -> ``unavailable``; wrong report shape (root not created, not
  deduplicated, archived, out of scope) -> ``bad_metadata``; delivery
  shortfall -> ``delivery_unconfirmed``.

A restart after genuine commands can change the root's execution status.
Only the first poll of the reopened cursor may emit that update, never
another creation. Consecutive polls must then be stable.

Transport discipline (CLI parity): no redirects (``NoRedirect``), no
proxies (``ProxyHandler({})``), explicit timeouts, GET-only observer
access, POST-only ingest, HTTPS via the provided CA path. No output:
nothing is printed or logged. No external dependencies: stdlib only.

Import with the repository root on ``sys.path`` (the established pattern
of ``tools/m8/feed/tests`` and ``tools/m9/isolated/pg_provider.py``);
this module imports ``tools.m9.feed`` / ``tools.m9.feed.cli`` — it never
imports, edits, runs or redirects M8 code, and never contacts M8.

STATIC-ONLY delivery in this lane: the coordinator runs the module under
guard; nothing here was executed, built or verified in-lane.
"""

import json
import os
import sqlite3
import ssl
import urllib.error
import urllib.request
from urllib.parse import quote, urlsplit

from tools.m9.feed import FeedError, RootFeed, canonical_conversation_id
from tools.m9.feed import cli as feed_cli

# CLI parity: explicit bounded timeout for every HTTP call.
TIMEOUT = 15
# Deterministic private cursor name inside the scratch directory.
STORE_NAME = "m9feed-isolated.sqlite"


class ClosedCodeError(Exception):
    """Setup/transport failure carrying a CLI-level closed code from
    contract.md (``configuration`` / ``unavailable``) — the two closed
    codes that sit OUTSIDE FeedError's library vocabulary. The code is
    the ONLY content; it never carries payload, id, path or credential
    material. Unknown codes normalize to ``unavailable``."""

    CLOSED_CODES = frozenset({"configuration", "unavailable"})

    def __init__(self, code):
        if code not in ClosedCodeError.CLOSED_CODES:
            code = "unavailable"
        super().__init__(code)
        self.code = code


def _require(condition, code):
    """Acceptance assertion: fail closed with a library closed code."""
    if not condition:
        raise FeedError(code)


def _require_available(condition):
    """Acceptance assertion: fail closed with the transport closed code."""
    if not condition:
        raise ClosedCodeError("unavailable")


def _check_token(token):
    """Bearer secrets are in-memory only: nonempty, printable ASCII, no
    whitespace/control characters (header-injection safe). Mirrors the
    key-file discipline of ``cli._read_key`` without ever touching disk.
    """
    if (not isinstance(token, str) or not token
            or any(not 33 <= ord(ch) <= 126 for ch in token)):
        raise ClosedCodeError("configuration")


def _check_directory(directory):
    """Absolute, nonempty, NUL-free path shape (CLI store precedent:
    path-shape violations are ``not_private``). Existence, privacy and
    ownership are enforced by the feed library's storage guards when the
    store opens — never relaxed here."""
    if (not isinstance(directory, str) or not directory
            or not directory.startswith("/") or "\x00" in directory):
        raise FeedError("not_private")


def _build_opener(ca_path):
    """HTTPS opener pinned to the provided CA file: no redirects, no
    proxies. A missing/unreadable/non-PEM CA path is a setup failure."""
    if not isinstance(ca_path, str) or not ca_path or "\x00" in ca_path:
        raise ClosedCodeError("configuration")
    try:
        context = ssl.create_default_context(cafile=ca_path)
    except (OSError, ValueError, ssl.SSLError):
        raise ClosedCodeError("configuration") from None
    return urllib.request.build_opener(
        urllib.request.HTTPSHandler(context=context),
        feed_cli.NoRedirect,
        urllib.request.ProxyHandler({}))


def _build_observer(opener, origin, token):
    """Scope-restricted observer client (CLI parity): GET ONLY, Bearer
    auth. A VALID 404 on metadata is authoritative absence; every other
    error/partial result is INCOMPLETE — never evidence of disappearance
    (the library turns it into an unresolved branch)."""
    feed_cli._safe_origin(origin, allow_loopback_http=False)

    def get(path):
        request = urllib.request.Request(
            origin + path,
            headers={"Authorization": "Bearer " + token,
                     "Accept": "application/json"},
            method="GET")
        try:
            with opener.open(request, timeout=TIMEOUT) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as exc:
            return exc.code, None
        except (OSError, urllib.error.URLError):
            raise feed_cli.ObserverError("observer transport failure") from None

    def roots():
        status, data = get(feed_cli.ROOTS_PATH)
        if not 200 <= status < 300:
            raise feed_cli.ObserverError("observer roots unavailable")
        try:
            payload = json.loads(data)
        except ValueError:
            raise feed_cli.ObserverError("observer roots malformed") from None
        if not isinstance(payload, dict):
            raise feed_cli.ObserverError("observer roots malformed")
        return payload

    def metadata(cid):
        if canonical_conversation_id(cid) is None:
            raise feed_cli.ObserverError("non-canonical metadata id")
        status, data = get(feed_cli.METADATA_PREFIX + quote(cid, safe=""))
        if status == 404:
            return None  # a VALID 404 is authoritative absence
        if not 200 <= status < 300:
            raise feed_cli.ObserverError("observer metadata unavailable")
        try:
            info = json.loads(data)
        except ValueError:
            raise feed_cli.ObserverError("observer metadata malformed") \
                from None
        if not isinstance(info, dict):
            raise feed_cli.ObserverError("observer metadata malformed")
        return info

    return roots, metadata


def _build_send(opener, origin, token):
    """Direct POST sender to the distinct M9 private server: path pinned
    to the CLI constant, Bearer auth, status-code return. The M9 ingest
    Bearer is DISTINCT from the observer token. Transport failures
    propagate (the library keeps rows pending for retry)."""
    feed_cli._safe_origin(origin, allow_loopback_http=False)
    url = origin + feed_cli.INGEST_PATH

    def send(batch):
        request = urllib.request.Request(
            url,
            data=("[" + ",".join(json.dumps(payload, sort_keys=True)
                                 for payload in batch) + "]").encode(),
            headers={"Authorization": "Bearer " + token,
                     "Content-Type": "application/json"},
            method="POST")
        try:
            with opener.open(request, timeout=TIMEOUT) as response:
                return response.status
        except urllib.error.HTTPError as exc:
            return exc.code

    return send


def _check_confirmed_single_root(payload, expected_id):
    """Acceptance check 1: the expected root is listed as CONFIRMED (in
    ``roots``, not ``pending``) and NO other root is listed. Exact key
    set and scope equality are re-validated by ``poll_roots`` itself."""
    roots_raw = payload.get("roots")
    pending_raw = payload.get("pending")
    _require(isinstance(roots_raw, list) and isinstance(pending_raw, list)
             and roots_raw, "bad_metadata")
    _require(all(canonical_conversation_id(item) == expected_id
                 for item in roots_raw), "bad_metadata")
    _require(not any(canonical_conversation_id(item) == expected_id
                     for item in pending_raw), "bad_metadata")


def _check_complete(report):
    """Acceptance check: the poll resolved completely — every metadata
    fetch answered. Incomplete is ``unavailable``, NEVER disappearance;
    nothing may be reconciled from an incomplete poll."""
    _require_available(report["complete"]
                       and report["incomplete_fetches"] == 0)
    _require(report["out_of_scope"] == 0, "bad_metadata")


def reconcile(directory, scope, workspace, canvas_origin, forest_origin,
              observer_token, ingest_token, ca_path, expected_id):
    """Run ONE isolated acceptance reconciliation (see module docstring).

    Every argument is a positional string; every failure raises ONLY a
    closed code (``FeedError`` vocabulary or ``ClosedCodeError``); the
    success value is a counts-only dict. Nothing is printed, nothing is
    logged, no secret is ever written to disk.
    """
    # ---- Pre-I/O validation: closed codes only, values never echoed.
    _check_directory(directory)
    _check_token(observer_token)
    _check_token(ingest_token)
    if observer_token == ingest_token or forest_origin == canvas_origin:
        raise ClosedCodeError('configuration')
    if canonical_conversation_id(expected_id) is None:
        raise FeedError("bad_metadata")
    try:
        # Both origins: bare HTTPS origins, CLI origin discipline (the
        # loopback pinning is the fixture's concern; the feed only ever
        # talks to THESE origins — nothing else is reachable).
        for origin in (canvas_origin, forest_origin):
            feed_cli._safe_origin(origin, allow_loopback_http=False)
            if urlsplit(origin).hostname != '127.0.0.1' or not urlsplit(origin).port:
                raise ClosedCodeError('configuration')
    except ValueError:
        raise ClosedCodeError("configuration") from None
    opener = _build_opener(ca_path)
    roots, metadata = _build_observer(opener, canvas_origin, observer_token)
    send = _build_send(opener, forest_origin, ingest_token)
    store = os.path.join(directory, STORE_NAME)

    statuses = []

    def recording_send(batch):
        status = send(batch)
        statuses.append(status)
        return status

    try:
        # ---- First feed instance: validates the private store guard and
        # binds the durable cursor (config: version/scope/workspace).
        feed = RootFeed(store, scope, workspace)
        try:
            payload = roots()  # real network: scoped roots GET
            _check_confirmed_single_root(payload, expected_id)
            report1 = feed.poll_roots(payload, metadata)
            _check_complete(report1)

            # Creation vs dedup, decided by the REPORT (state-agnostic):
            # a fresh store proves creation; an existing store proves the
            # same root deduplicates, never re-creates.
            if report1["duplicate_roots"] == 1:
                _require(report1["created"] == 0
                         and report1["updated"] in (0, 1)
                         and report1["archived"] == 0, "bad_metadata")
            else:
                _require(report1["created"] >= 1
                         and report1["duplicate_roots"] == 0
                         and report1["updated"] == 0
                         and report1["archived"] == 0, "bad_metadata")

            # 204-only delivery: the library deletes queued events ONLY
            # on HTTP 204; anything else raises delivery_unconfirmed and
            # the rows stay pending for the next call.
            pending_before = feed.pending_count()
            delivered1 = feed.drain(recording_send)
            _require(delivered1 == pending_before, "delivery_unconfirmed")
            _require(all(status == 204 for status in statuses),
                     "delivery_unconfirmed")

            # Duplicate/poll idempotence: the SAME roots list again.
            report2 = feed.poll_roots(payload, metadata)
            _check_complete(report2)
            _require(report2["created"] == 0
                     and report2["updated"] == 0
                     and report2["archived"] == 0
                     and report2["duplicate_roots"] == 1, "bad_metadata")
            _require(feed.pending_count() == 0, "delivery_unconfirmed")
        finally:
            feed.close()

        # ---- Restart: reopen the SAME private cursor (config must
        # match, else config_mismatch) and re-fetch roots over the real
        # network. The same root must deduplicate, never re-create.
        feed2 = RootFeed(store, scope, workspace)
        try:
            payload2 = roots()
            _check_confirmed_single_root(payload2, expected_id)
            report3 = feed2.poll_roots(payload2, metadata)
            _check_complete(report3)
            _require(report3["created"] == 0
                     and report3["updated"] == 0
                     and report3["archived"] == 0
                     and report3["duplicate_roots"] == 1, "bad_metadata")
            delivered2 = feed2.drain(recording_send)
            _require(delivered2 == 0, "delivery_unconfirmed")
            _require(all(status == 204 for status in statuses),
                     "delivery_unconfirmed")
            _require(feed2.pending_count() == 0, "delivery_unconfirmed")
        finally:
            feed2.close()
    except FeedError:
        raise  # library closed codes pass through untouched
    except ClosedCodeError:
        raise
    except (feed_cli.ObserverError, OSError, ValueError, sqlite3.Error):
        # Closed codes only: never exception text (it can carry URLs,
        # paths or driver internals), never payloads, never credentials.
        raise ClosedCodeError("unavailable") from None

    # ---- Counts-only result: integers only, no ids, no strings.
    return {
        "created": report1["created"],
        "updated": report1["updated"],
        "archived": report1["archived"],
        "delivered": delivered1 + delivered2,
        "duplicates": (report1["duplicate_roots"]
                       + report2["duplicate_roots"]
                       + report3["duplicate_roots"]),
        "pending": 0,
    }
