"""Serve the optional Canvas integration over a local Unix socket."""

import fcntl
import json
import os
import socketserver
from pathlib import Path
from uuid import UUID

from . import explain_canvas
from .canvas import CanvasAPI, CanvasError, enabled, required
from .plant import plant


def apply(api, request):
    if set(request) != {"action", "conversation"}:
        return False
    action, cid = request["action"], request["conversation"]
    if action not in {"archive", "delete"} or str(UUID(cid)) != cid:
        return False
    path = "/api/conversations/" + cid
    info = api.request("GET", path, missing_ok=True)
    if info is None:
        return action == "delete"
    if info.get("id") != cid or info.get("parent_conversation_id"):
        return False
    if action == "delete":
        api.request("DELETE", path, missing_ok=True)
    else:
        tags = dict(info.get("tags") or {})
        if tags.get("archived") != "true":
            tags["archived"] = "true"
            api.request("PATCH", path, {"tags": tags})
    return True


def dispatch(api, request):
    action = request.get("action")
    if action == "plant":
        if not enabled("DARKFOREST_ENABLE_PLANT") or set(request) != {"action", "request"}:
            return {"ok": False, "status": 403}
        try:
            return {"ok": True, "result": plant(api, request["request"])}
        except CanvasError as exc:
            return {"ok": False, "status": 503 if exc.transient else 502}
        except (ValueError, KeyError, TypeError, AttributeError):
            return {"ok": False, "status": 400}
    if action in {"explain", "command_quote"}:
        if not enabled("DARKFOREST_ENABLE_EXPLANATIONS"):
            return {"status": "failed"}
        operation = explain_canvas.command_quote if action == "command_quote" else explain_canvas.explain
        try:
            return operation(api, request)
        except CanvasError as exc:
            return {"status": "pending" if exc.transient else "failed"}
    return {"ok": apply(api, request)}


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(3)
        try:
            request = json.loads(self.rfile.readline(65536))
            result = dispatch(self.server.api, request)
        except (CanvasError, ValueError, KeyError, TypeError, RecursionError, AttributeError, OSError):
            result = {"ok": False, "status": "failed"}
        self.wfile.write(json.dumps(result).encode() + b"\n")


def main():
    api = CanvasAPI.from_env()
    path = Path(required('DARKFOREST_MANAGE_SOCKET')).expanduser()
    if enabled('DARKFOREST_ENABLE_EXPLANATIONS'):
        explain_canvas.settings()
    os.umask(0o077)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with path.with_name(path.name + '.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if path.is_socket():
            path.unlink()
        with socketserver.ThreadingUnixStreamServer(str(path), Handler) as server:
            server.api = api
            try:
                server.serve_forever()
            finally:
                path.unlink(missing_ok=True)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError) as exc:
        raise SystemExit(str(exc)) from None
