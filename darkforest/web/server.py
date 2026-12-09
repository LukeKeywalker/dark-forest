"""HTTP endpoints and public assets for the DarkForest dashboard."""

import hmac
import ipaddress
import json
import sqlite3
import time
from contextlib import closing
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from . import history_explanations as explanations
from . import settings
from .history import history
from .ingestion import NODE_ID, ingest
from .management import manage, visible_owner
from .snapshot import snapshot

STATIC_DIR = Path(__file__).with_name("static")
ASSETS = {
    "index.html": "text/html; charset=utf-8",
    "app.js": "text/javascript",
    "js/state.js": "text/javascript",
    "js/preferences.js": "text/javascript",
    "js/history-events.js": "text/javascript",
    "js/inspector.js": "text/javascript",
    "js/forest.js": "text/javascript",
    "js/filters.js": "text/javascript",
    "js/history.js": "text/javascript",
    "js/explanations.js": "text/javascript",
    "js/management.js": "text/javascript",
    "style.css": "text/css",
    "manifest.webmanifest": "application/manifest+json",
    "forest-192.png": "image/png",
    "forest-512.png": "image/png",
}
for theme in ("forest", "gruv-light", "gruv-dark", "paper", "ink", "crt"):
    ASSETS[f"logos/darkforest/{theme}.png"] = "image/png"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send(self, status, data, mime):
        self.send_response(status)
        self.send_header("Content-Type", mime)
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def route(self):
        path = urlsplit(self.path).path
        if path == "/dark-forest":
            return ""
        return path.removeprefix("/dark-forest/") if path.startswith("/dark-forest/") else path.lstrip("/")

    def reader_origin(self):
        peer = ipaddress.ip_address(self.client_address[0])
        if not peer.is_loopback and not any(peer in net for net in settings.READ_CLIENTS):
            return None
        # A browser must use a loopback address or the origin explicitly configured for readers.
        host = self.headers.get("Host", "")
        if not host or "/" in host:
            return None
        try:
            if settings.PUBLIC_ORIGIN:
                scheme = urlsplit(settings.PUBLIC_ORIGIN).scheme
                if settings.origin(scheme + "://" + host) == settings.PUBLIC_ORIGIN:
                    return settings.PUBLIC_ORIGIN
            local = settings.origin("http://" + host)
        except ValueError:
            return None
        if urlsplit(local).hostname not in {"127.0.0.1", "::1", "localhost"}:
            return None
        if any(self.headers.get(h) for h in
               ("Forwarded", "X-Forwarded-Host", "X-Forwarded-For", "X-Forwarded-Proto")):
            return None
        return local

    def read_json(self, limit):
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 < size <= limit:
            raise OverflowError()
        return json.loads(self.rfile.read(size))

    def do_POST(self):
        route = self.route()
        if route == "ingest":
            expected = ("Bearer " + self.server.ingest_token).encode("ascii")
            if not hmac.compare_digest(self.headers.get("Authorization", "").encode("latin-1"), expected):
                return self.send_error(401)
            try:
                events = self.read_json(1048576)
                if not isinstance(events, list) or not 1 <= len(events) <= 500:
                    raise ValueError()
                ingest(events)
            except OverflowError:
                return self.send_error(413)
            except (TypeError, KeyError, ValueError, RecursionError):
                return self.send_error(400)
            return self.send(204, b"", "text/plain")

        capabilities = {"plant": "plant", "manage": "management", "explanation": "explanations",
                        "explanation-command": "explanations"}
        if route not in capabilities or not settings.capabilities()[capabilities[route]]:
            return self.send_error(404)
        origin = self.reader_origin()
        if not origin or self.headers.get("Origin") != origin:
            return self.send_error(403)
        if self.headers.get("Content-Type", "").partition(";")[0].lower() != "application/json":
            return self.send_error(415)
        try:
            payload = self.read_json(65536 if route == "manage" else 8192)
            if not isinstance(payload, dict):
                raise ValueError()
            if route == "plant":
                return self.plant(payload)
            if route == "manage":
                return self.send(200, json.dumps(manage(payload)).encode(), "application/json")
            if payload.keys() - {"node", "event", "retry"}:
                raise ValueError()
            if route == "explanation-command":
                return self.explanation_command(payload["node"], payload["event"])
            return self.explanation(payload["node"], payload["event"], True, payload.get("retry") is True)
        except OverflowError:
            return self.send_error(413)
        except (ValueError, RecursionError, KeyError, TypeError):
            return self.send_error(400)

    def plant(self, payload):
        if payload.get("action") not in {"choices", "create_workspace", "create_conversation"}:
            return self.send_error(400)
        try:
            reply = explanations.exchange(settings.MANAGE_SOCKET, {"action": "plant", "request": payload})
        except (OSError, ValueError):
            return self.send_error(503)
        if not isinstance(reply, dict):
            return self.send_error(502)
        if reply.get("ok") is not True or not isinstance(reply.get("result"), dict):
            status = reply.get("status")
            return self.send_error(status if status in (400, 403, 404, 409, 422, 503) else 502)
        return self.send(200, json.dumps(reply["result"]).encode(), "application/json")

    def explanation_command(self, node, event):
        if not isinstance(node, str) or not NODE_ID.fullmatch(node) or not isinstance(event, str) or not 1 <= len(event) <= 256:
            return self.send_error(400)
        with closing(sqlite3.connect(settings.DB)) as db:
            request = explanations.quote_request(db, node, event, visible_owner(db, node))
            if request is None:
                return self.send_error(404)
            try:
                reply = explanations.exchange(settings.MANAGE_SOCKET, request)
            except (OSError, ValueError):
                return self.send_error(503)
            if reply.get("status") in {"failed","pending"}:
                return self.send_error(503)
            if reply.get("status") != "ready" or visible_owner(db, node) != "canvas:" + request["ref"]["conversation_id"]:
                return self.send_error(404)
        return self.send(200, json.dumps(reply).encode(), "application/json")

    def explanation(self, node, event, start=False, retry=False):
        if not isinstance(node, str) or not NODE_ID.fullmatch(node) or not isinstance(event, str) or not 1 <= len(event) <= 256:
            return self.send_error(400)
        with closing(sqlite3.connect(settings.DB, timeout=20)) as db, db:
            db.execute("BEGIN IMMEDIATE" if start else "BEGIN")
            result = explanations.request_job(db, node, event, visible_owner(db, node), start, retry)
        if result is None:
            return self.send_error(404)
        return self.send(202 if result["status"] == "pending" else 200, json.dumps(result).encode(), "application/json")

    def do_GET(self):
        if not self.reader_origin():
            return self.send_error(403)
        route = self.route()
        if route == "snapshot":
            return self.send(200, json.dumps(snapshot()).encode(), "application/json")
        if route == "explanation":
            if not settings.capabilities()["explanations"]:
                return self.send_error(404)
            query = parse_qs(urlsplit(self.path).query)
            return self.explanation(query.get("node", [""])[0], query.get("event", [""])[0])
        if route == "history":
            node = parse_qs(urlsplit(self.path).query).get("node", [""])[0]
            return self.send(200, json.dumps(history(node)).encode(), "application/json")
        if route == "events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.end_headers()
            try:
                prior = None
                while True:
                    data = snapshot()
                    sig = (data["version"], tuple(n["badge"] for n in data["nodes"]))
                    chunk = ": keepalive\n\n"
                    if sig != prior:
                        chunk = "data: " + json.dumps(data) + "\n\n"
                    self.wfile.write(chunk.encode())
                    self.wfile.flush()
                    prior = sig
                    time.sleep(2)
            except (BrokenPipeError, ConnectionResetError):
                return
        file = "index.html" if not route else route
        if file in ASSETS:
            return self.send(200, (STATIC_DIR / file).read_bytes(), ASSETS[file])
        self.send_error(404)
