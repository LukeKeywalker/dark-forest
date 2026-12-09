# Deploy DarkForest

## Web service

Start `python3 -m darkforest.web` from the repository root. Settings are read from the environment at startup.

| Setting | Purpose and default |
| --- | --- |
| `DARKFOREST_HOST`, `DARKFOREST_PORT` | Listen address and port, initially `127.0.0.1` and `8765`. |
| `DARKFOREST_STATE_DIR` | Private state directory. Defaults to `$XDG_STATE_HOME/dark-forest` or `~/.local/state/dark-forest`. |
| `DARKFOREST_DB`, `DARKFOREST_KEY_FILE` | Override the database or ingest key path individually. A new installation creates a random key. Each trusted producer needs a copy. |
| `DARKFOREST_READ_CLIENTS` | Comma-separated IP addresses or CIDRs permitted to read the graph in addition to loopback. Readers can see event history. |
| `DARKFOREST_PUBLIC_ORIGIN` | Browser-visible HTTP(S) origin when the dashboard is served behind a proxy. Preserve the public Host header, restrict trusted readers to the proxy address, and authenticate readers at the proxy. |
| `CANVAS_ORIGIN` | Optional browser-visible Canvas HTTP(S) origin for conversation links. |
| `STALE_SECONDS`, `STALL_SECONDS` | Durations used to flag missing contact and stalled activity. Defaults are 60 and 300 seconds. |

To run two instances, assign each its own port and state directory. The supplied Compose deployment publishes to host loopback. Its reader settings allow the container's own Docker bridge gateway. Docker generates the producer key in its data volume. To use it on the host, run the following from the repository root.

```sh
umask 077
docker compose -f deploy/compose.yaml cp dashboard:/data/ingest.key ./ingest.key
chmod 600 ./ingest.key
```

A separate producer can reach `/ingest` with its bearer key without being granted read access. When overriding Docker settings, pass them to the service's environment, and mount any paths the container needs.

## Canvas actions and explanations

DarkForest can link to Canvas with just `CANVAS_ORIGIN`. Archive, delete, event review, workspace selection, and conversation creation use a host adapter that calls the Canvas API. The web service communicates with the adapter through a private Unix socket. The Canvas API key is read by the adapter.

1. Choose a socket path in a private directory accessible to both processes. Set `DARKFOREST_MANAGE_SOCKET` to that path in the adapter and the web service.
2. On the adapter, set `DARKFOREST_CANVAS_API_URL` to the Canvas API origin, and `DARKFOREST_CANVAS_KEY_FILE` to its session API key file. Use HTTPS for a remote Canvas instance or HTTP on loopback.
3. Start `python3 -m darkforest.host.manage_canvas`. Start or restart the web service with its socket setting. For Docker, mount the socket's parent directory into the web container. The socket is owner-only. Set the web container UID to the adapter user's UID and give it a writable data volume.
4. To enable **Plant new tree**, set `DARKFOREST_ENABLE_PLANT=1` on both processes and `CANVAS_ORIGIN` on the web service. Users can choose a registered workspace and agent profile, create a workspace, and open the resulting conversation in their browser.
5. For event explanations, choose an existing Canvas LLM profile and a dedicated workspace already registered on that Canvas instance. Set `DARKFOREST_EXPLAINER_MODEL` to the LLM profile name, `DARKFOREST_EXPLAINER_WORKSPACE` to the absolute workspace path, and `DARKFOREST_ENABLE_EXPLANATIONS=1` on the adapter. Run `python3 -m darkforest.host.explain_canvas` once with that environment to provision the dedicated reviewer. Its agent profile name defaults to `DarkForest-Explainer` and can be set with `DARKFOREST_EXPLAINER_PROFILE`. Enable `DARKFOREST_ENABLE_EXPLANATIONS=1` on the web service as well.

When these actions are enabled, give dashboard access only to users who should be able to perform them with the configured Canvas account.

## Producer options

The observer's `--help` lists the input directories, modes and delivery settings. `HEARTBEAT_SECONDS` and `PROGRESS_SECONDS` configure heartbeat and progress intervals. The Codex result reader uses `CODEX_HOME` or `~/.codex` when correlating tool output.

To monitor an ACP subprocess, set `DARKFOREST_INGEST_URL` and `DARKFOREST_INGEST_KEY_FILE` for `python3 -m darkforest.observers.acp_tap PROGRAM [ARG ...]`. Set `DARKFOREST_OBSERVER_DATA` to select its queue directory.

For an existing, trusted Docker container, run `python3 -m darkforest.host.attach --help` on its Docker host. Select one container with `--container NAME`, or supervise containers carrying an explicit `--watch-label key=value`. Supply the input root, a private install directory inside the container, the local ingest key file, and the URL as the producer sees it. The selected container needs Python 3.11+ and tar. Use `--network NAME` to join an existing reporting network. The helper copies the producer modules and key into the selected container and starts the observer there.
