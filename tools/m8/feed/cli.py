"""M8 lane-A operator CLI: one authorized Mirror poll per invocation.

Thin, opt-in wrapper around the ``Mirror`` library:

* Canvas reads go through ``darkforest.host.canvas.CanvasAPI`` GET ONLY
  (the class itself pins https-or-loopback origins and a key file).
* Delivery is a direct HTTPS POST to the explicitly configured mirror
  ingest URL — no redirects, no proxies, no shared state, no payload
  printing. The success signal is the HTTP status alone.
* Every input is an explicit command-line argument; nothing is discovered
  from the environment, and no directory outside the explicitly named
  private mirror file is created or read. The `:memory:` audit mode is
  LIBRARY-ONLY: the CLI refuses it (a persisted private file is
  mandatory for an operator run).

Run from the repository root::

    python3 -m tools.m8.feed.cli \\
        --mirror /private/path/feed.sqlite \\
        --root <conversation-uuid> --workspace /absolute/workspace \\
        --canvas-origin https://canvas.example.invalid \\
        --canvas-key-file /private/path/canvas.key \\
        --ingest-url https://mirror.example.invalid/ingest \\
        --ingest-key-file /private/path/ingest.key

Exit codes: 0 complete poll + delivery, 3 incomplete poll (some branch
unresolved; nothing was guessed), 1 fail-closed refusal (only a closed
error code reaches stderr — never event content, ids or credentials).
"""

import argparse
import json
import sqlite3
import sys
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import quote, urlsplit

from darkforest.host.canvas import CanvasAPI, CanvasError

from .mirror import Mirror, MirrorError, canonical_conversation_id


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # The ingest key belongs only to the configured endpoint.


def _https_only(url):
    parsed = urlsplit(url)
    return (parsed.scheme == "https" and parsed.hostname
            and parsed.username is None and parsed.password is None
            and not parsed.query and not parsed.fragment
            and not any(char.isspace() for char in url))


def build_send(url, key_file):
    """Direct POST sender: no redirects, no proxies, status-code return."""
    if not _https_only(url):
        raise MirrorError("invalid_ingest_url")  # closed code; value never echoed
    key = Path(key_file).read_text(encoding="utf-8").strip()
    if not key or any(not 33 <= ord(char) <= 126 for char in key):
        raise ValueError("malformed key file")
    opener = urllib.request.build_opener(
        NoRedirect, urllib.request.ProxyHandler({})
    )

    def send(batch):
        request = urllib.request.Request(
            url,
            data=("[" + ",".join(json.dumps(payload, sort_keys=True)
                                 for payload in batch) + "]").encode(),
            headers={
                "Authorization": "Bearer " + key,
                "Content-Type": "application/json",
            },
            method="POST",
        )
        try:
            with opener.open(request, timeout=15) as response:
                return response.status
        except urllib.error.HTTPError as exc:
            return exc.code

    return send


def build_fetch(api):
    """GET-only conversation metadata fetch (missing_ok -> None is an
    authoritative absence; transport errors propagate as incomplete)."""

    def fetch(cid):
        return api.request(
            "GET", "/api/conversations/" + quote(cid, safe=""), missing_ok=True
        )

    return fetch


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--mirror", required=True,
                        help="absolute private SQLite file path (the ':memory:' audit mode is library-only)")
    parser.add_argument("--root", required=True, help="rewrite root conversation UUID")
    parser.add_argument("--workspace", required=True, help="exact absolute working directory")
    parser.add_argument("--canvas-origin", required=True, help="Canvas API origin")
    parser.add_argument("--canvas-key-file", required=True, help="Canvas API key file")
    parser.add_argument("--ingest-url", required=True, help="HTTPS mirror ingest URL")
    parser.add_argument("--ingest-key-file", required=True, help="ingest key file")
    args = parser.parse_args(argv)

    root_cid = canonical_conversation_id(args.root)
    if root_cid is None:
        print("invalid_root_id", file=sys.stderr)
        return 1
    if not args.workspace.startswith("/") or "\x00" in args.workspace:
        print("invalid_workspace", file=sys.stderr)
        return 1
    if args.mirror == ":memory:" or not args.mirror.startswith("/"):
        # The CLI always persists to a private file; ':memory:' is an
        # audit-library mode only. Closed code; the value is never echoed.
        print("not_private", file=sys.stderr)
        return 1

    try:
        api = CanvasAPI(args.canvas_origin, args.canvas_key_file)
        send = build_send(args.ingest_url, args.ingest_key_file)
    except CanvasError:
        print("configuration", file=sys.stderr)
        return 1
    except MirrorError as exc:
        print(exc.code, file=sys.stderr)
        return 1
    except (ValueError, OSError):
        print("configuration", file=sys.stderr)
        return 1

    mirror = None
    try:
        mirror = Mirror(args.mirror, root_cid, args.workspace)
        report = mirror.poll(build_fetch(api))
        mirror.drain(send)
    except MirrorError as exc:
        print(exc.code, file=sys.stderr)
        return 1
    except (CanvasError, OSError, ValueError, sqlite3.Error):
        # Closed codes only: never exception text (it can carry paths or
        # driver internals), never payloads, never credentials.
        print("unavailable", file=sys.stderr)
        return 1
    finally:
        if mirror is not None:
            mirror.close()
    return 0 if report["complete"] else 3


if __name__ == "__main__":
    raise SystemExit(main())
