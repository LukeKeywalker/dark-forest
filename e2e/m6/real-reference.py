#!/usr/bin/env python3
"""M6 REAL-1 — ISOLATED ORIGINAL Python dashboard synthetic reference adapter.

Owner: worker R ([M6-REOPEN-REAL-20261225] REAL-1). Paired file:
`e2e/m6/real-reference.mjs` (the ONLY two files this worker owns).

WHAT THIS IS
  The reference (ORIGINAL) data path for the REAL paired-capture round. It
  feeds P's synthetic REAL-producer events (`buildRealFixture().events` —
  the EXACT payloads the real `POST /ingest` accepts) through the REAL
  `darkforest.web` code paths — `database.setup`, `ingestion.ingest`,
  `snapshot.snapshot` and `history.history` — against a FRESH disposable
  SQLite created under the supplied run-owned private `outDir`, then writes
  ONE bounded JSON artifact (`reference-output.json`) that the Node side
  serves verbatim at `/legacy/events` (SSE) and `/legacy/history`.

  There is NO replay rewrite and NO second fixture definition: the events
  are ingested through the original reducer unchanged, so timing, topology
  and refs stay equivalent to the REAL Scala data ingested from the same
  producer records. The ORIGINAL frontend
  (`darkforest/web/static`) is READ-ONLY here — this script never edits it
  and never starts the original HTTP server.

ISOLATION (fail-closed; checked, never assumed)
  * `DF_REAL_REFERENCE_OUT` must be a NON-EMPTY env value BEFORE any path
    resolution (an empty value must never fall back to the cwd). It must be
    an EXISTING absolute REAL directory: `os.path.realpath` must equal the
    normalized path (NO symlink component anywhere), its mode must be
    exactly 0700, and it must sit STRICTLY BENEATH the actual
    `<repo>/target/verification` (nested children allowed). A missing path
    aborts — nothing is created here. Freshness is enforced on the exact
    run-owned names: the only permitted pre-existing entry is the parent's
    direct `reference-state` child (real, empty, 0700), and
    `reference-output.json(.tmp)` must not pre-exist (never overwritten).
    No ingest key file is ever created and no private data is read or
    written.
  * The darkforest settings are pinned by the parent env: `DARKFOREST_DB`,
    `DARKFOREST_STATE_DIR` and `DARKFOREST_KEY_FILE` MUST resolve inside
    that directory; anything else aborts.
  * REAL-3 matched-planner capabilities config (purely synthetic, REAL
    original settings only — the produced snapshot is NEVER modified):
    plant is ON via `DARKFOREST_ENABLE_PLANT=1`, the adapter's OWN exact
    loopback `CANVAS_ORIGIN` (pinned again through
    `DF_REAL_REFERENCE_CANVAS_ORIGIN`) and `DARKFOREST_MANAGE_SOCKET` = a
    strictly NEW, never-created, NON-EXISTENT sentinel path under
    reference-state (re-checked with lexists). NO socket is ever opened:
    the original code connects to MANAGE_SOCKET ONLY inside the server's
    POST handlers and the explanation worker (`server.py`, `__main__.py` —
    never run here) and `management.dispatch` (POST /manage only);
    `snapshot()`, `history()`, `ingest()` and `setup()` are pure SQLite +
    settings, verified statically to never connect on a snapshot/read path.
    Explanations stay OFF (`DARKFOREST_ENABLE_EXPLANATIONS=0`). The original
    settings semantics make `management` INEVITABLY true alongside plant
    (`management = bool(MANAGE_SOCKET)`) — recorded in the emitted config
    facts, not hidden. POST endpoints stay ALWAYS refused by the Node side;
    no events are ever submitted and nothing external is ever contacted.
  * The wall clock is FROZEN to `frozenNowSeconds` INSIDE the snapshot
    module only (the original `snapshot()` reads `time.time()`); nothing
    else in the process is time-shifted, so SQLite and the stdlib keep
    their real clocks.
  * No `/tmp` access: the parent sets `TMPDIR`/`HOME` to the run dir and
    `-B` keeps the checkout free of `__pycache__` writes.
  * No network, no existing dashboard/state/config access, no daemon, no
    observer, no credentials: this process only reads the repo sources
    (read-only) and writes inside `outDir`.

PROTOCOL (stdin -> stdout)
  stdin : ONE JSON object {"events": [...], "frozenNowSeconds": <float>}
          (events = the producer HTTP JSON array, chunked <= 500 per
          `ingest()` call exactly like the real HTTP route bound).
  stdout: phase lines (JSON objects) + a final {"phase": "done", "ok": true}
          line; exit code 0 only on full success.
  stderr: bounded diagnostics only (never payloads).

The artifact `reference-output.json` under `outDir`:
  {"snapshot": <original snapshot() dict, time frozen>,
   "histories": {nodeId: <original history() rows>},
   "frozenNowSeconds": <float>, "eventCount": <int>, "nodeCount": <int>}
"""

import json
import os
import stat
import sys
from pathlib import Path

# -B is passed by the parent; belt-and-braces for any stray import.
sys.dont_write_bytecode = True

MAX_BATCH = 500  # the real HTTP ingest route bound (server.py do_POST)


def emit(phase, ok, **extra):
    """Bounded phase line on stdout (the parent parses JSON lines)."""
    line = {"phase": phase, "ok": bool(ok)}
    line.update(extra)
    sys.stdout.write(json.dumps(line) + "\n")
    sys.stdout.flush()


def die(phase, message):
    emit(phase, False, error=str(message)[:200])
    sys.exit(1)


def main():
    # The env value must be present and non-empty BEFORE any Path('') cwd
    # fallback can happen — an unset/blank variable is a hard refusal.
    raw_out = os.environ.get("DF_REAL_REFERENCE_OUT", "")
    if not raw_out.strip():
        die("env", "DF_REAL_REFERENCE_OUT must be set to the run-owned private directory (no cwd fallback)")
    norm = os.path.normpath(raw_out)
    if not os.path.isabs(norm):
        die("env", "DF_REAL_REFERENCE_OUT must be an absolute path")
    # No symlink component ANYWHERE: realpath must equal the normalized path.
    real = os.path.realpath(norm)
    if real != norm:
        die("env", f"DF_REAL_REFERENCE_OUT contains a symlink component (realpath {real} != {norm})")
    # An EXISTING real directory — never created, never populated here.
    if not os.path.isdir(norm):
        die("env", f"DF_REAL_REFERENCE_OUT does not exist and is never created here: {norm}")
    out_dir = Path(norm)
    # Private: mode exactly 0700 (owner rwx only).
    mode = stat.S_IMODE(os.stat(norm).st_mode)
    if mode != 0o700:
        die("env", f"DF_REAL_REFERENCE_OUT must be private mode 0700, got {oct(mode)}: {norm}")
    # Actual private repository verification scope: STRICTLY beneath
    # <repo>/target/verification (nested children allowed).
    repo_root = Path(__file__).resolve().parents[2]
    verification = repo_root / "target" / "verification"
    if verification not in out_dir.parents:
        die("scope", f"DF_REAL_REFERENCE_OUT must sit strictly beneath {verification}: {norm}")
    # Fresh: the ONLY permitted pre-existing entry is the run-owned
    # `reference-state` child the parent created as a DIRECT child (no
    # recursive creation on either side). It must be a real, empty, private
    # (0700) directory — no pre-existing database or state — and NEITHER
    # artifact name may pre-exist (never overwritten: the final write uses
    # os.replace but both target names must be free).
    state_dir = out_dir / "reference-state"
    with os.scandir(norm) as entries:
        for entry in entries:
            if entry.name != "reference-state":
                die("fresh", f"unexpected pre-existing entry in outDir (must be FRESH): {entry.name!r}")
    if state_dir.is_symlink():
        die("fresh", "reference-state must be a real directory, never a symlink")
    if state_dir.exists():
        if not state_dir.is_dir():
            die("fresh", "reference-state must be a directory, not a file")
        if stat.S_IMODE(os.stat(state_dir).st_mode) != 0o700:
            die("fresh", f"reference-state must be private mode 0700: {state_dir}")
        with os.scandir(state_dir) as state_entries:
            if next(state_entries, None) is not None:
                die("fresh", "reference-state must be empty (no pre-existing database or state)")
    for name in ("reference-output.json", "reference-output.json.tmp"):
        if (out_dir / name).exists():
            die("fresh", f"{name} already exists — refusing to overwrite: {norm}")
    try:
        frozen = float(os.environ.get("DF_REAL_REFERENCE_FROZEN", ""))
    except ValueError:
        die("env", "DF_REAL_REFERENCE_FROZEN must be a finite epoch-seconds number")
    if not (frozen > 0) or frozen != frozen or frozen in (float("inf"), float("-inf")):
        die("env", "DF_REAL_REFERENCE_FROZEN must be a finite positive epoch-seconds value")

    payload = json.loads(sys.stdin.read())
    if not isinstance(payload, dict):
        die("input", "stdin payload must be a JSON object")
    events = payload.get("events")
    payload_frozen = payload.get("frozenNowSeconds")
    if not isinstance(events, list) or not 1 <= len(events) <= 5000:
        die("input", "events must be a non-empty array (<= 5000) of producer records")
    if not isinstance(payload_frozen, (int, float)) or payload_frozen != frozen:
        die("input", "payload frozenNowSeconds must equal the pinned environment clock")

    # REAL source paths, read-only; the parent pins PYTHONPATH to the repo.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

    from darkforest.web import database, settings
    from darkforest.web import ingestion
    from darkforest.web import snapshot as snapshot_module
    from darkforest.web import history as history_module

    # ---- fail-closed isolation checks (verified, never assumed) ----------
    db_path = Path(settings.DB).resolve()
    if out_dir not in db_path.parents:
        die("isolation", f"settings.DB {db_path} is not inside the run-owned outDir {out_dir}")
    key_file = Path(settings.KEY_FILE).resolve()
    if out_dir not in key_file.parents:
        die("isolation", f"settings.KEY_FILE {key_file} is not inside the run-owned outDir {out_dir}")
    # ---- REAL-3 matched-planner capabilities (verified, never assumed) ----
    caps = settings.capabilities()
    if settings.ENABLE_EXPLANATIONS or caps["explanations"]:
        die("isolation", "explanations must stay OFF for the synthetic reference")
    if caps["plant"] is not True:
        die("isolation", f"plant capability must be ON for the matched planner tile, got {caps}")
    # The manage-socket sentinel: strictly NEW, never created, never
    # connected — it only makes the ORIGINAL settings report plant/management
    # so the ORIGINAL frontend shows the same authorized planner tile.
    sentinel = Path(settings.MANAGE_SOCKET)
    if not sentinel.is_absolute() or state_dir not in sentinel.parents:
        die("isolation", "DARKFOREST_MANAGE_SOCKET must be the run-owned sentinel path under reference-state")
    if os.path.lexists(sentinel):
        die("isolation", f"the manage-socket sentinel must NEVER exist (never created, never connected): {sentinel}")
    # CANVAS_ORIGIN must be the pinned exact loopback origin of the isolated
    # reference adapter itself (settings.origin() already rejects any path,
    # userinfo or non-HTTP(S) scheme).
    expected_origin = os.environ.get("DF_REAL_REFERENCE_CANVAS_ORIGIN", "")
    if not expected_origin.startswith("http://127.0.0.1:"):
        die("isolation", "CANVAS_ORIGIN must be the exact loopback HTTP origin of the isolated reference adapter")
    if settings.ORIGIN != expected_origin:
        die("isolation", "settings.ORIGIN does not match the pinned loopback adapter origin")
    config_facts = {
        "plant": caps["plant"],
        "management": caps["management"],
        "explanations": caps["explanations"],
        "canvas_origin": settings.ORIGIN,
        "manage_socket_sentinel": settings.MANAGE_SOCKET,
        "manage_socket_exists": False,  # verified with lexists above
        "socket_opened": False,          # no connect on any snapshot/read path
    }
    emit("isolation", True)
    emit("config", True, **config_facts)

    # ---- REAL reducer/ingestion path, chunked exactly like the HTTP route --
    database.setup()
    emit("schema", True)
    for start in range(0, len(events), MAX_BATCH):
        # ingestion.ingest validates EVERY event in the batch BEFORE writing
        # (ingestion.validate), so a bad record aborts the whole run with the
        # REAL producer contract errors — the fresh outDir is then discarded.
        ingestion.ingest(events[start:start + MAX_BATCH])
    emit("ingest", True, events=len(events))

    # ---- frozen clock INSIDE the snapshot module ONLY ----------------------
    class FrozenClock:
        def time(self):
            return frozen

    snapshot_module.time = FrozenClock()

    snap = snapshot_module.snapshot()
    if snap.get("time") != frozen:
        die("snapshot", "snapshot time is not the frozen clock")
    nodes = sorted({e["node"] for e in events if isinstance(e, dict) and isinstance(e.get("node"), str)})
    histories = {node: history_module.history(node) for node in nodes}
    emit("history", True, nodes=len(histories))

    output = {
        "snapshot": snap,
        "histories": histories,
        "frozenNowSeconds": frozen,
        "eventCount": len(events),
        "nodeCount": len(snap.get("nodes", [])),
        "config": config_facts,
    }
    tmp = out_dir / "reference-output.json.tmp"
    final = out_dir / "reference-output.json"
    tmp.write_text(json.dumps(output))
    os.replace(tmp, final)
    emit("done", True, nodes=output["nodeCount"])


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as exc:  # bounded, synthetic-only diagnostics
        # The REAL validation/ingest errors surface here verbatim (type +
        # message); nothing else is printed and no payload is retained.
        emit("fatal", False, error=f"{type(exc).__name__}: {exc}")
        sys.exit(1)
