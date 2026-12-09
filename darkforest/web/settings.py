"""Configuration for the dashboard's storage, trusted readers and optional adapters."""

import ipaddress
import os
from pathlib import Path
import secrets
import tempfile
from urllib.parse import urlsplit


def origin(value):
    """Accept an HTTP(S) origin with no userinfo, path, query or fragment."""
    if not value:
        return ""
    if any(char.isspace() or ord(char) < 32 for char in value) or "\\" in value:
        raise ValueError("Invalid origin")
    url = urlsplit(value)
    if (url.scheme not in {"https", "http"} or not url.hostname or url.username is not None
            or url.path not in ("", "/") or "?" in value or "#" in value):
        raise ValueError("An origin must be an HTTP(S) scheme and host, with optional port")
    # Accessing port also rejects malformed and out-of-range values.
    port = url.port
    host = url.hostname if ":" not in url.hostname else "[" + url.hostname + "]"
    if port is not None and port != {"http": 80, "https": 443}[url.scheme]:
        host += ":" + str(port)
    return url.scheme + "://" + host


def enabled(name):
    value = os.getenv(name, "").strip().lower()
    if value not in {"", "0", "false", "no", "off", "1", "true", "yes", "on"}:
        raise ValueError(f"{name} must be a boolean")
    return value in {"1", "true", "yes", "on"}


STATE_DIR = Path(os.getenv("DARKFOREST_STATE_DIR") or
                 Path(os.getenv("XDG_STATE_HOME") or Path.home() / ".local/state") / "dark-forest").expanduser()
DB = str(Path(os.getenv("DARKFOREST_DB") or STATE_DIR / "dashboard.sqlite").expanduser())
KEY_FILE = Path(os.getenv("DARKFOREST_KEY_FILE") or STATE_DIR / "ingest.key").expanduser()
HOST = os.getenv("DARKFOREST_HOST", "127.0.0.1")
PORT = int(os.getenv("DARKFOREST_PORT", "8765"))
STALE = float(os.getenv("STALE_SECONDS", "60"))
STALL = float(os.getenv("STALL_SECONDS", "300"))
ORIGIN = origin(os.getenv("CANVAS_ORIGIN"))
PUBLIC_ORIGIN = origin(os.getenv("DARKFOREST_PUBLIC_ORIGIN"))
MANAGE_SOCKET = os.getenv("DARKFOREST_MANAGE_SOCKET", "")
ENABLE_PLANT = enabled("DARKFOREST_ENABLE_PLANT")
ENABLE_EXPLANATIONS = enabled("DARKFOREST_ENABLE_EXPLANATIONS")
READ_CLIENTS = tuple(ipaddress.ip_network(item.strip()) for item in
                     os.getenv("DARKFOREST_READ_CLIENTS", "").split(",") if item.strip())


def capabilities():
    return {"management": bool(MANAGE_SOCKET),
            "explanations": bool(MANAGE_SOCKET and ENABLE_EXPLANATIONS),
            "plant": bool(MANAGE_SOCKET and ORIGIN and ENABLE_PLANT)}


def ingest_token(path):
    if not path.exists():
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        # Install the completed private file atomically, even on concurrent first starts.
        with tempfile.NamedTemporaryFile(mode="w", dir=path.parent) as temp:
            temp.write(secrets.token_urlsafe(48) + "\n")
            temp.flush()
            try:
                os.link(temp.name, path)
            except FileExistsError:
                pass
    token = path.read_text().strip()
    if len(token) < 32 or not token.isascii() or not all(33 <= ord(c) <= 126 for c in token):
        raise ValueError(f"Expected an ingest key with at least 32 printable ASCII characters at {path}")
    return token
