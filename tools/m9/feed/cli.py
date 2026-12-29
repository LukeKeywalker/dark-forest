"""M9 root-feed operator CLI: one authorized roots poll + one drain per
invocation.

Thin, opt-in wrapper around the ``RootFeed`` library, bound to the M9
observer/delivery contract. M9 is a SEPARATE workspace deployment: this
CLI NEVER contacts the M8 anchor, the M8 feed, the M8 queue or the
original observer.

Endpoints (all explicit; no environment discovery; no secrets in argv or
the environment — every key comes from an operator-provisioned key file):

* ``GET /api/df-m9/roots`` — the COMPLETE authorized roots list for this
  ONE workspace: exact ``{"scope": <uuid>, "roots": [uuid, ...],
  "pending": [uuid, ...]}`` (``pending`` is a subset of ``roots``). Served
  by a SEPARATE operator-provisioned scope-restricted observer Bearer —
  never a user credential. No broad listing anywhere.
* ``GET /api/df-m9/metadata/<uuid>`` — minimal Canvas metadata fields
  only (no events, no content). A VALID 404 is authoritative absence;
  any other error or partial result is INCOMPLETE — never evidence of
  disappearance, never reconciled.
* ``POST <ingest-url>`` (path pinned to ``/dark-forest/ingest``) — the
  distinct HTTPS M9 private server, requiring a DIFFERENT M9 Bearer from
  its own key file. HTTP 204 only is confirmed delivery.

Transport discipline: no redirects (``NoRedirect``), no proxies
(``ProxyHandler({})``), explicit timeouts, closed error codes only on
stderr — never payload content, ids, paths or credentials.

Run from the repository root::

    python3 -m tools.m9.feed.cli \\
        --store /private/path/m9feed.sqlite \\
        --scope <fresh-canonical-scope-uuid> --workspace /absolute/workspace \\
        --observer-origin https://canvas.example.invalid \\
        --observer-key-file /private/path/observer.key \\
        --ingest-url https://m9-ingest.example.invalid/dark-forest/ingest \\
        --ingest-key-file /private/path/ingest.key

Exit codes: 0 complete poll + delivery, 3 incomplete poll (some branch
unresolved; nothing was guessed, nothing reconciled as disappearance),
1 fail-closed refusal (a single closed code on stderr). A roots-endpoint
transport failure is a HARD failure (exit 1, ``unavailable``): no poll
runs, so nothing is reconciled and nothing is guessed.
"""

import argparse
import ipaddress
import json
import sqlite3
import sys
import urllib.error
import urllib.request
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import quote, urlsplit

from .feed import FeedError, RootFeed, canonical_conversation_id

# Exact safe paths — pinned, never configurable, never user-supplied.
ROOTS_PATH = "/api/df-m9/roots"
METADATA_PREFIX = "/api/df-m9/metadata/"
INGEST_PATH = "/dark-forest/ingest"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # Keys belong only to the configured endpoint.


class ObserverError(Exception):
    """Transport/HTTP failure on the scope-restricted observer API.

    NEVER evidence of disappearance: the library's fetch discipline turns
    it into an incomplete branch (no archive, no reconciliation)."""


def _loopback(hostname):
    try:
        return hostname == "localhost" \
            or ipaddress.ip_address(hostname or "").is_loopback
    except ValueError:
        return False


def _safe_origin(url, *, allow_loopback_http):
    """CanvasAPI origin discipline: HTTPS (or loopback HTTP when allowed),
    bare origin only — no path, userinfo, query, fragment or whitespace."""
    parsed = urlsplit(url)
    if (not parsed.hostname
            or not (parsed.scheme == "https"
                    or (allow_loopback_http and parsed.scheme == "http"
                        and _loopback(parsed.hostname)))
            or parsed.path not in {"", "/"}
            or parsed.username is not None or parsed.password is not None
            or parsed.query or parsed.fragment
            or any(char.isspace() for char in url)):
        raise ValueError("unsafe origin")
    return parsed


def _read_key(key_file):
    """Operator-provisioned key file ONLY (never env/argv): nonempty,
    printable ASCII, no whitespace inside."""
    key = Path(key_file).expanduser().read_text(encoding="utf-8").strip()
    if not key or any(not 33 <= ord(ch) <= 126 for ch in key):
        raise ValueError("malformed key file")
    return key


def build_observer(origin, key_file, opener=None):
    """Scope-restricted observer client: GET ONLY, Bearer auth, no
    redirects, no proxies. The observer Bearer is SEPARATE from the user
    credential and from the ingest key."""
    _safe_origin(origin, allow_loopback_http=True)
    key = _read_key(key_file)
    opener = opener if opener is not None else urllib.request.build_opener(
        NoRedirect, urllib.request.ProxyHandler({}))

    def get(path):
        request = urllib.request.Request(
            origin + path,
            headers={"Authorization": "Bearer " + key,
                     "Accept": "application/json"},
            method="GET")
        try:
            with opener.open(request, timeout=15) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as exc:
            return exc.code, None
        except (OSError, urllib.error.URLError) as exc:
            raise ObserverError("observer transport failure") from exc

    def roots():
        status, data = get(ROOTS_PATH)
        if not 200 <= status < 300:
            raise ObserverError("observer roots unavailable")
        try:
            payload = json.loads(data)
        except ValueError:
            raise ObserverError("observer roots malformed") from None
        if not isinstance(payload, dict):
            raise ObserverError("observer roots malformed")
        return payload

    def metadata(cid):
        if canonical_conversation_id(cid) is None:
            raise ObserverError("non-canonical metadata id")
        status, data = get(METADATA_PREFIX + quote(cid, safe=""))
        if status == 404:
            return None  # a VALID 404 is authoritative absence
        if not 200 <= status < 300:
            # Errors/partial results are NOT evidence of disappearance.
            raise ObserverError("observer metadata unavailable")
        try:
            info = json.loads(data)
        except ValueError:
            raise ObserverError("observer metadata malformed") from None
        if not isinstance(info, dict):
            raise ObserverError("observer metadata malformed")
        return info

    return SimpleNamespace(roots=roots, metadata=metadata)


def build_send(url, key_file, opener=None):
    """Direct HTTPS POST sender to the distinct M9 private server: no
    redirects, no proxies, status-code return. The M9 ingest Bearer comes
    from its OWN operator-provisioned file — distinct from the observer
    key, never env/argv. HTTPS only; path pinned to /dark-forest/ingest."""
    parsed = urlsplit(url)
    if (parsed.scheme != "https" or not parsed.hostname
            or parsed.path != INGEST_PATH
            or parsed.username is not None or parsed.password is not None
            or parsed.query or parsed.fragment
            or any(char.isspace() for char in url)):
        raise FeedError("invalid_ingest_url")  # closed code; value never echoed
    key = _read_key(key_file)
    opener = opener if opener is not None else urllib.request.build_opener(
        NoRedirect, urllib.request.ProxyHandler({}))

    def send(batch):
        request = urllib.request.Request(
            url,
            data=("[" + ",".join(json.dumps(payload, sort_keys=True)
                                 for payload in batch) + "]").encode(),
            headers={
                "Authorization": "Bearer " + key,
                "Content-Type": "application/json",
            },
            method="POST")
        try:
            with opener.open(request, timeout=15) as response:
                return response.status
        except urllib.error.HTTPError as exc:
            return exc.code

    return send


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--store", required=True,
                        help="absolute private SQLite file path "
                             "(the ':memory:' audit mode is library-only)")
    parser.add_argument("--scope", required=True,
                        help="M9 forestroot scope marker UUID (fresh "
                             "canonical UUID shared by this workspace's "
                             "roots; NOT an M8 conversation)")
    parser.add_argument("--workspace", required=True,
                        help="exact absolute working directory")
    parser.add_argument("--observer-origin", required=True,
                        help="HTTPS origin (or loopback HTTP) of the "
                             "/api/df-m9 observer API")
    parser.add_argument("--observer-key-file", required=True,
                        help="scope-restricted observer Bearer key file")
    parser.add_argument("--ingest-url", required=True,
                        help="HTTPS M9 ingest URL (path pinned to "
                             "/dark-forest/ingest)")
    parser.add_argument("--ingest-key-file", required=True,
                        help="M9 ingest Bearer key file (distinct from "
                             "the observer key)")
    args = parser.parse_args(argv)

    # Pre-I/O validation: closed codes only, values never echoed.
    scope_cid = canonical_conversation_id(args.scope)
    if scope_cid is None:
        print("invalid_scope", file=sys.stderr)
        return 1
    if not args.workspace.startswith("/") or "\x00" in args.workspace:
        print("invalid_workspace", file=sys.stderr)
        return 1
    if args.store == ":memory:" or not args.store.startswith("/"):
        # The CLI always persists to a private file; ':memory:' is an
        # audit-library mode only.
        print("not_private", file=sys.stderr)
        return 1

    try:
        observer = build_observer(args.observer_origin,
                                  args.observer_key_file)
        send = build_send(args.ingest_url, args.ingest_key_file)
    except FeedError as exc:
        print(exc.code, file=sys.stderr)
        return 1
    except (ObserverError, ValueError, OSError):
        print("configuration", file=sys.stderr)
        return 1

    try:
        payload = observer.roots()
    except (ObserverError, OSError, ValueError):
        # A roots-endpoint failure is a HARD failure: no poll runs, so
        # nothing is reconciled and nothing is guessed as disappearance.
        print("unavailable", file=sys.stderr)
        return 1

    feed = None
    try:
        feed = RootFeed(args.store, scope_cid, args.workspace)
        report = feed.poll_roots(payload, observer.metadata)
        feed.drain(send)
    except FeedError as exc:
        print(exc.code, file=sys.stderr)
        return 1
    except (ObserverError, OSError, ValueError, sqlite3.Error):
        # Closed codes only: never exception text (it can carry paths or
        # driver internals), never payloads, never credentials.
        print("unavailable", file=sys.stderr)
        return 1
    finally:
        if feed is not None:
            feed.close()
    return 0 if report["complete"] else 3


if __name__ == "__main__":
    raise SystemExit(main())
