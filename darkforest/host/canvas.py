"""Client for an operator-configured OpenHands Canvas instance."""

import http.client
import ipaddress
import json
import os
from pathlib import Path
from urllib.parse import quote, urlsplit


class CanvasError(Exception):
    def __init__(self, message, *, transient=False):
        super().__init__(message)
        self.transient = transient


def enabled(setting):
    return os.environ.get(setting, '').lower() in {'1', 'true', 'yes', 'on'}


def required(setting):
    value = os.environ.get(setting, '').strip()
    if not value:
        raise ValueError(f'Set {setting} to use the Canvas integration.')
    return value


class CanvasAPI:
    def __init__(self, origin, key_file):
        parsed = urlsplit(origin)
        try:
            local = parsed.hostname == 'localhost' or ipaddress.ip_address(parsed.hostname or '').is_loopback
        except ValueError:
            local = False
        if (not parsed.hostname or not (parsed.scheme == 'https' or (parsed.scheme == 'http' and local))
                or parsed.path not in {'', '/'} or any(char.isspace() for char in origin)
                or parsed.username is not None or parsed.password is not None or parsed.query or parsed.fragment):
            raise ValueError('DARKFOREST_CANVAS_API_URL must be an HTTPS origin or a loopback HTTP origin.')
        self.connection_type = http.client.HTTPSConnection if parsed.scheme == 'https' else http.client.HTTPConnection
        self.hostname = parsed.hostname
        self.port = parsed.port
        self.key_file = Path(key_file).expanduser()

    @classmethod
    def from_env(cls):
        return cls(required('DARKFOREST_CANVAS_API_URL'), required('DARKFOREST_CANVAS_KEY_FILE'))

    def request(self, method, path, payload=None, *, missing_ok=False):
        key = self.key_file.read_text(encoding='utf-8').strip()
        if not key or any(not 33 <= ord(ch) <= 126 for ch in key):
            raise ValueError('The Canvas API key file is empty or malformed.')
        connection = self.connection_type(self.hostname, self.port, timeout=15)
        try:
            connection.request(method, path, body=None if payload is None else json.dumps(payload).encode(),
                               headers={'X-Session-API-Key': key, 'Content-Type': 'application/json',
                                        'Accept': 'application/json'})
            response = connection.getresponse()
            if response.status == 404 and missing_ok:
                return None
            if not 200 <= response.status < 300:
                raise CanvasError(f'Canvas API returned HTTP {response.status}.',
                                  transient=response.status in {409, 429, 500, 502, 503, 504})
            data = response.read()
        except (OSError, http.client.HTTPException) as exc:
            raise CanvasError('Could not connect to Canvas.', transient=True) from exc
        finally:
            connection.close()
        return json.loads(data) if data else {}

    def profile(self, name, *, missing_ok=False):
        result = self.request('GET', '/api/agent-profiles/' + quote(name, safe=''), missing_ok=missing_ok)
        if result is None:
            return None
        profile = result.get('profile')
        if not isinstance(profile, dict):
            raise CanvasError('Canvas returned an invalid agent profile.')
        return profile
