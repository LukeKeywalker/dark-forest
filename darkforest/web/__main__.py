"""Run the DarkForest HTTP server and any enabled explanation worker."""

import os
from pathlib import Path
import socket
import threading
from http.server import ThreadingHTTPServer

from . import history_explanations, settings
from .database import setup
from .management import visible_owner
from .server import Handler


def main():
    os.umask(0o077)
    Path(settings.DB).parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    token = settings.ingest_token(settings.KEY_FILE)
    setup()
    class Server(ThreadingHTTPServer):
        address_family = socket.AF_INET6 if ":" in settings.HOST else socket.AF_INET

    with Server((settings.HOST, settings.PORT), Handler) as server:
        server.ingest_token = token
        if settings.capabilities()["explanations"]:
            threading.Thread(target=history_explanations.worker,
                             args=(settings.DB, settings.MANAGE_SOCKET, visible_owner),
                             daemon=True).start()
        print(f"DarkForest listening on {server.server_address[:2]}; ingest key file: {settings.KEY_FILE}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
