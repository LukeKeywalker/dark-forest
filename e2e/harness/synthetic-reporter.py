#!/usr/bin/env python3
"""Synthetic e2e driver for the REAL darkforest.observers.reporter.Reporter.

M3 executor E — STATIC-ONLY authoring; never executed in the authoring slot.
Owned path: e2e/harness/synthetic-reporter.py (nothing else is touched).

Design contract (e2e/m3-ingest.md §7):
  * stdin: ONE JSON config line {"mode","endpoint","key","workDir"} — the
    producer token travels ONLY on this private pipe (never argv/file/report).
  * stdout: JSONL, one bounded line per phase (synthetic sha256 event ids,
    counts, statuses ONLY — never event bodies, keys, transcripts, config
    lines, or real workspace paths). Exit 0/1 via os._exit.
  * The REAL Reporter is constructed with its REAL urllib opener; the key is
    injected IN MEMORY: Path.read_text is patched for EXACTLY one fake path
    during __init__ and ANY other read during construction raises (fail-closed
    proof that no real key file is touched). The patch is removed immediately.
  * COMMIT DISCIPLINE: Reporter.emit does NOT commit (delivery/beats commit
    explicitly via `with self.lock, self.db`). Every synthetic emit group is
    therefore executed under `with rep.lock, rep.db:` — lock held (delivery
    cannot interleave; it takes the same lock) and the transaction COMMITTED —
    before any db_count from a separate connection, any close/restart, any
    start of delivery, or any outcome check. The (before, after) queue counts
    taken INSIDE that block prove the enqueue happened NON-VACUOUSLY.
  * Waits are bounded polls over OBSERVABLE state (queue/rejected counts,
    opener 401 observations). The only time-based construct is the bounded
    401-observation wait itself (delivery backoff starts at 1 s, so >= 2 real
    attempts occur within ~1.1 s; the 15 s deadline bounds the poll).
  * Threads are daemons; the process exits via os._exit — no worker daemon
    outlives the case.
"""
import json
import os
import re
import sqlite3
import sys
import time
from pathlib import Path
from urllib.error import HTTPError

# Project-root import under SCRIPT execution: sys.path[0] is the script's own
# directory (e2e/harness); the `darkforest` package lives at the repo root,
# two levels up. Insert explicitly so the import works regardless of cwd or
# PYTHONPATH (Node also sets PYTHONPATH; belt and suspenders).
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

# Scrub the environment BEFORE importing the project: no proxies, no
# DARKFOREST_* (the real ingest_url() default must never apply), no user
# state. Then pin a long heartbeat so the beats thread never fires.
for _var in list(os.environ):
    _low = _var.lower()
    if ("proxy" in _low or _var.startswith("DARKFOREST_")
            or _var in {"XDG_STATE_HOME", "HEARTBEAT_SECONDS"}):
        del os.environ[_var]
os.environ["HEARTBEAT_SECONDS"] = "3600"  # beats idle: the driver registers no live probes
os.environ["no_proxy"] = "*"
sys.dont_write_bytecode = True

from darkforest.observers.reporter import Reporter, event_id  # noqa: E402  (after scrub)

# The fake key path: never opened by the OS — Path.read_text is patched for it
# during Reporter construction only.
FAKE_KEY_PATH = "/darkforest-synthetic-ingest-key-do-not-read"

# Synthetic transcript evidence shared with the Node harness (e2e/harness/ingest.mjs
# LEAK_MARKERS / enrichment assertions). Keep byte-identical.
ENRICH_TRANSCRIPT_INPUT = "SYNTHETIC-ENRICH-INPUT-9f2c"

# Fixed synthetic clock base (Unix seconds; integer-valued throughout).
T0 = 1700000000

# Strict run-owned endpoint: EXACTLY http://127.0.0.1:<1024..65535>/ingest.
ENDPOINT_RE = re.compile(r"http://127\.0\.0\.1:(\d{2,5})/ingest")

# Conservative redaction for UNEXPECTED exception strings (never for our own
# PhaseError messages, which are synthetic by construction): Bearer tokens,
# absolute paths (real workspace/home/tmp), long hex runs, bounded length.
_REDACT_BEARER = re.compile(r"Bearer\s+\S+")
_REDACT_PATH = re.compile(r"/[A-Za-z0-9_.\-/]+")
_REDACT_HEX = re.compile(r"\b[0-9a-fA-F]{16,}\b")


class PhaseError(RuntimeError):
    pass


def redact(text):
    """Strip anything that could carry a secret, a real path, or a config
    line out of an unexpected exception message. Never echoes content."""
    t = _REDACT_BEARER.sub("Bearer <redacted>", str(text))
    t = _REDACT_PATH.sub("<path>", t)
    t = _REDACT_HEX.sub("<hex>", t)
    return t[:200]


def emit_line(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def fail(phase, err):
    if isinstance(err, PhaseError):
        detail = str(err)  # self-authored; synthetic-only by construction
    else:
        detail = redact(err)  # unexpected: type name + redacted message only
    emit_line({"phase": phase, "ok": False, "error": f"{type(err).__name__}: {detail}"[:300]})


# --------------------------------------------------------------------------
# 2. Config + reporter construction (in-memory key injection).
# --------------------------------------------------------------------------
def read_config():
    line = sys.stdin.readline()
    if not line:
        raise PhaseError("no config line on stdin")
    try:
        cfg = json.loads(line)
    except ValueError:
        # Never echo the config line itself (it may carry the key).
        raise PhaseError("config line is not valid JSON (line content never echoed)")
    if not isinstance(cfg, dict):
        raise PhaseError("config line is not a JSON object")
    for field in ("mode", "endpoint", "key", "workDir"):
        if not isinstance(cfg.get(field), str) or not cfg[field] or "\r" in cfg[field] or "\n" in cfg[field]:
            raise PhaseError(f"config field {field!r} missing, empty, or contains a newline")
    if cfg["mode"] not in ("main", "wrongkey"):
        raise PhaseError("unknown mode (must be main|wrongkey)")
    m = ENDPOINT_RE.fullmatch(cfg["endpoint"])
    if not m:
        raise PhaseError("endpoint is not the strict run-owned http://127.0.0.1:<1024..65535>/ingest URL")
    if not (1024 <= int(m.group(1)) <= 65535):
        raise PhaseError("endpoint port is outside the ephemeral run-owned range 1024..65535")
    return cfg


def make_reporter(db_path, endpoint, key):
    """Construct the REAL Reporter with the key injected IN MEMORY.

    Only the ONE fake path is served by the patched read_text; any other
    file read during construction fails closed (proves no real key file is
    touched — the fake path is never opened by the OS). The patch is removed
    immediately after __init__ returns.
    """
    original = Path.read_text

    def fake_read_text(self, *args, **kwargs):
        if str(self) == FAKE_KEY_PATH:
            return key
        raise PhaseError("synthetic reporter: unexpected real file read during init")

    Path.read_text = fake_read_text
    try:
        return Reporter(db_path, endpoint, FAKE_KEY_PATH)
    finally:
        Path.read_text = original


# --------------------------------------------------------------------------
# 3. Commit-disciplined emits + bounded observable waits.
# --------------------------------------------------------------------------
def emit_committed(rep, emits, expected_delta):
    """Emit a group atomically and COMMIT it.

    Reporter.emit does NOT commit (the real delivery()/beats() commit
    explicitly). Holding rep.lock AND wrapping the group in `with rep.db`
    means: (a) delivery cannot interleave (it takes the same lock), (b) the
    rows are COMMITTED before the block exits — visible to db_count on a
    SEPARATE connection and durable across close/restart. The (before,
    after) queue counts taken inside the block prove the enqueue happened
    NON-VACUOUSLY (after - before == expected_delta).

    `emits` is a list of (positional_args_tuple, kwargs_dict) — Reporter.emit
    takes keyword-only arguments after `source`.
    """
    with rep.lock, rep.db:
        before = rep.db.execute("SELECT count(*) FROM queue").fetchone()[0]
        for args, kwargs in emits:
            rep.emit(*args, **kwargs)
        after = rep.db.execute("SELECT count(*) FROM queue").fetchone()[0]
    if after - before != expected_delta:
        raise PhaseError(f"emit group: expected queue delta {expected_delta}, got {after - before}")
    return before, after


def queue_state(rep):
    with rep.lock:
        q = rep.db.execute("SELECT count(*) FROM queue").fetchone()[0]
        r = rep.db.execute("SELECT count(*) FROM rejected").fetchone()[0]
        statuses = [row[0] for row in rep.db.execute("SELECT status FROM rejected ORDER BY rowid")]
    return q, r, statuses


def wait_queue_empty(rep, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        q, _, _ = queue_state(rep)
        if q == 0:
            return True
        time.sleep(0.05)
    return False


def wait_queue_empty_and_rejected(rep, rejected_count, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        q, r, statuses = queue_state(rep)
        if q == 0 and r == rejected_count:
            return statuses
        time.sleep(0.05)
    return None


def db_count(db_path, table):
    """Separate-connection read — valid ONLY after the emitting connection
    committed (emit_committed guarantees that)."""
    db = sqlite3.connect(db_path, timeout=20)
    try:
        return db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
    finally:
        db.close()


# --------------------------------------------------------------------------
# 4. Wrong-key opener observation: wrap the REAL opener with a PURE
# delegation counter (no mutation of requests/responses, no logging of
# contents): counts HTTPError 401s raised by the real opener. Bounded wait
# for >= min_count OBSERVED 401s — observable evidence of real attempts
# against the live endpoint (replaces any time.sleep-based probe).
# --------------------------------------------------------------------------
def wrap_opener_401_counter(rep):
    real_open = rep.opener.open
    seen = {"401": 0, "total": 0}

    def counting_open(req, *args, **kwargs):
        seen["total"] += 1
        try:
            return real_open(req, *args, **kwargs)
        except HTTPError as exc:
            if exc.code == 401:
                seen["401"] += 1
            raise  # delegation unchanged: the real error propagates untouched

    rep.opener.open = counting_open
    return seen


def wait_opener_401s(seen, min_count, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if seen["401"] >= min_count:
            return seen
        time.sleep(0.05)
    return seen


# --------------------------------------------------------------------------
# 5. Phases (main mode). Every phase prints one JSONL line and raises
#    PhaseError on any unmet expectation (the runner converts it to an error
#    line + exit 1; errors are preserved, never masked).
# --------------------------------------------------------------------------
def phase_baseline(cfg):
    """emit -> COMMITTED queue -> REAL urllib delivery -> 204 -> drain."""
    work = cfg["workDir"]
    endpoint = cfg["endpoint"]
    db_path = os.path.join(work, "queue-a.db")
    rep = make_reporter(db_path, endpoint, cfg["key"])
    node_a = "session:synthetic-ingest-a1"
    node_b = "agent:synthetic-ingest-a2"
    plan = [
        ((node_a, T0 + 1, "activity", "synthetic-baseline-1"), {"activity": "thinking", "progress": 1}),
        ((node_a, T0 + 2, "turn", "synthetic-baseline-2"), {"state": "running"}),
        ((node_b, T0 + 3, "usage", "synthetic-baseline-3"), {"input": 10, "output": 20}),
    ]
    emit_committed(rep, plan, expected_delta=3)
    ids = [event_id(args[0], args[2], args[3]) for args, _ in plan]
    # Committed: a SEPARATE connection sees the rows.
    queued = db_count(db_path, "queue")
    if queued != 3:
        raise PhaseError(f"baseline: expected 3 committed queued rows, got {queued}")
    rep.start()
    if not wait_queue_empty(rep, 15.0):
        raise PhaseError("baseline: queue not drained within the bounded wait (delivery failed?)")
    _, rejected, statuses = queue_state(rep)
    if rejected != 0:
        raise PhaseError(f"baseline: unexpected rejected rows={rejected} statuses={statuses}")
    emit_line({"phase": "baseline", "ok": True, "queue": 0, "rejected": 0, "ids": ids})


def phase_restart(cfg):
    """Queue durability across a Reporter restart over the SAME SQLite file.
    The emit group is committed BEFORE the close, so the rows survive."""
    work = cfg["workDir"]
    endpoint = cfg["endpoint"]
    db_path = os.path.join(work, "queue-b.db")
    node_a = "session:synthetic-ingest-a1"
    node_b = "agent:synthetic-ingest-a2"
    rep_b = make_reporter(db_path, endpoint, cfg["key"])
    # NOT started: no delivery thread — the committed rows must survive close.
    emit_committed(rep_b, [
        ((node_a, T0 + 10, "activity", "synthetic-restart-1"), {"activity": "reading"}),
        ((node_b, T0 + 11, "heartbeat", "synthetic-restart-2"), {"contact": 5}),
    ], expected_delta=2)
    rep_b.db.close()
    # Restart: a NEW Reporter over the same queue file must see both rows.
    rep_c = make_reporter(db_path, endpoint, cfg["key"])
    survived = db_count(db_path, "queue")
    if survived != 2:
        raise PhaseError(f"restart: queue did not survive the restart (rows={survived})")
    ids = [event_id(node_a, "activity", "synthetic-restart-1"),
           event_id(node_b, "heartbeat", "synthetic-restart-2")]
    rep_c.start()
    if not wait_queue_empty(rep_c, 15.0):
        raise PhaseError("restart: post-restart queue not drained within the bounded wait")
    _, rejected, statuses = queue_state(rep_c)
    if rejected != 0:
        raise PhaseError(f"restart: unexpected rejected rows={rejected} statuses={statuses}")
    emit_line({"phase": "restart", "ok": True, "survived": survived, "queue": 0,
               "rejected": 0, "ids": ids})


def phase_enrichment(cfg):
    """Queue-side duplicate merge + server-side first-seen enrichment.

    (1) local: the same event id emitted twice BEFORE delivery merges in the
        queue (merge_replay; first-seen labels win) -> ONE committed row
        delivered (delta 1 from two emits proves the merge).
    (2) server: event delivered first WITHOUT source/transcript, then the same
        id redelivered WITH source + completed transcript + a second label:
        the server enriches the stored record (source filled, transcript
        filled, FIRST label kept) and applies NO node effect twice.
    """
    work = cfg["workDir"]
    endpoint = cfg["endpoint"]
    db_path = os.path.join(work, "queue-d.db")
    rep = make_reporter(db_path, endpoint, cfg["key"])
    node_e = "session:synthetic-enrich-reporter"
    local_id = event_id(node_e, "tool error", "synthetic-local-dup")
    enrich_id = event_id(node_e, "tool error", "synthetic-enrich-server")

    # (1) local queue-side merge (same id, same t/kind/source; differing labels).
    emit_committed(rep, [
        ((node_e, T0 + 20, "tool error", "synthetic-local-dup"),
         {"progress": 1, "activity_summary": "local-first-label"}),
        ((node_e, T0 + 20, "tool error", "synthetic-local-dup"),
         {"progress": 1, "activity_summary": "local-second-label", "tool_label": "Bash"}),
    ], expected_delta=1)  # delta 1 from TWO emits: the merge happened in queue
    local_rows = db_count(db_path, "queue")
    if local_rows != 1:
        raise PhaseError(f"enrichment: local duplicate did not merge in queue (rows={local_rows})")

    rep.start()
    if not wait_queue_empty(rep, 15.0):
        raise PhaseError("enrichment: stage-1 queue not drained within the bounded wait")

    # (2) server-side enrichment across two deliveries.
    transcript_evidence = {
        "call_key": "a" * 64, "tool": "", "input": "", "output": "exit 2",
        "findings": [], "is_command": False,
    }
    transcript_complete = {
        "call_key": "a" * 64, "tool": "Bash", "input": ENRICH_TRANSCRIPT_INPUT,
        "output": "exit 2", "findings": [["synthetic_finding", "input"]], "is_command": True,
    }
    # Stage 2: first delivery (no source, incomplete transcript, first label).
    emit_committed(rep, [
        ((node_e, T0 + 21, "tool error", "synthetic-enrich-server"),
         {"progress": 1, "activity_summary": "enrich-first-label",
          "transcript": transcript_evidence}),
    ], expected_delta=1)
    if not wait_queue_empty(rep, 15.0):
        raise PhaseError("enrichment: stage-2 queue not drained within the bounded wait")
    # Stage 3: redelivery with source + completed transcript + second label.
    ref = {"scope": "tool", "call_key": "a" * 64}
    with rep.source(ref):
        emit_committed(rep, [
            ((node_e, T0 + 21, "tool error", "synthetic-enrich-server"),
             {"progress": 1, "activity_summary": "enrich-second-label", "tool_label": "Bash",
              "transcript": transcript_complete}),
        ], expected_delta=1)
    if not wait_queue_empty(rep, 15.0):
        raise PhaseError("enrichment: stage-3 queue not drained within the bounded wait")
    _, rejected, statuses = queue_state(rep)
    if rejected != 0:
        raise PhaseError(f"enrichment: unexpected rejected rows={rejected} statuses={statuses}")
    emit_line({"phase": "enrichment", "ok": True, "localRows": 1, "queue": 0, "rejected": 0,
               "ids": [local_id, enrich_id], "enrichInput": ENRICH_TRANSCRIPT_INPUT})


def phase_conflict(cfg):
    """Conflicting replay quarantined LOCALLY at 400 (merge_replay ValueError),
    mirroring delivery-time server 400 semantics; the ORIGINAL stays queued."""
    work = cfg["workDir"]
    endpoint = cfg["endpoint"]
    db_path = os.path.join(work, "queue-f.db")
    rep = make_reporter(db_path, endpoint, cfg["key"])  # never started: local-only
    node_g = "session:synthetic-conflict-reporter"
    emit_committed(rep, [
        ((node_g, T0 + 30, "activity", "synthetic-conflict-src"), {"activity": "reading"}),
        ((node_g, T0 + 30, "activity", "synthetic-conflict-src"),
         {"activity": "writing", "tool_label": "Write"}),
    ], expected_delta=1)  # original retained; conflicting duplicate quarantined
    q, r, statuses = queue_state(rep)
    gid = event_id(node_g, "activity", "synthetic-conflict-src")
    if q != 1 or r != 1 or statuses != [400]:
        raise PhaseError(f"conflict: expected queue=1 rejected=[400], got queue={q} rejected={r}/{statuses}")
    emit_line({"phase": "conflict", "ok": True, "queue": q, "rejected": r,
               "rejectedStatus": statuses[0], "id": gid})


def phase_split(cfg):
    """Server 400 splits the batch (halving) until the single poison row is
    quarantined at 400; the valid rows still deliver with 204. The poison row
    is INVALID by wire contract (a `step` WITHOUT source_ref)."""
    work = cfg["workDir"]
    endpoint = cfg["endpoint"]
    db_path = os.path.join(work, "queue-h.db")
    rep = make_reporter(db_path, endpoint, cfg["key"])
    node_p = "session:synthetic-split"
    ok_sources = [f"synthetic-split-ok-{i}" for i in (1, 2, 3)]
    ok_ids = [event_id(node_p, "activity", s) for s in ok_sources]
    poison_id = event_id(node_p, "step", "synthetic-split-poison")
    # Order matters: poison sits between valid rows (rowid order drives batches).
    emit_committed(rep, [
        ((node_p, T0 + 41, "activity", ok_sources[0]), {"activity": "reading"}),
        # Poison: a step WITHOUT source_ref — invalid to emit, 400 at the server.
        ((node_p, T0 + 42, "step", "synthetic-split-poison"), {"step": "tool action"}),
        ((node_p, T0 + 43, "activity", ok_sources[1]), {"activity": "writing"}),
        ((node_p, T0 + 44, "activity", ok_sources[2]), {"activity": "tool"}),
    ], expected_delta=4)
    rep.start()
    statuses = wait_queue_empty_and_rejected(rep, 1, 25.0)
    if statuses is None or statuses != [400]:
        raise PhaseError(f"split: expected drain + rejected [400], got statuses={statuses}")
    emit_line({"phase": "split", "ok": True, "queue": 0, "rejected": 1,
               "rejectedStatus": 400, "okIds": ok_ids, "poisonId": poison_id})


def phase_wrongkey(cfg):
    """401 retries with backoff and NEVER quarantines — proven by OBSERVING
    real opener attempts: the real opener is wrapped with a pure-delegation
    counter (no mutation, no logging); a bounded wait observes >= 2 real 401
    HTTPError observations against the live endpoint (delivery's first attempt
    is immediate and the 401 backoff starts at 1 s). The row stays queued and
    is never rejected. The deterministic 401 proof is the HTTP matrix
    (ing-http-auth-wrong-401) on the Node side."""
    work = cfg["workDir"]
    endpoint = cfg["endpoint"]
    db_path = os.path.join(work, "queue-w.db")
    wrong_key = "synthetic-wrong-key-not-the-run-token"
    rep = make_reporter(db_path, endpoint, wrong_key)
    node_a = "session:synthetic-ingest-a1"
    seen = wrap_opener_401_counter(rep)  # installed BEFORE start
    emit_committed(rep, [
        ((node_a, T0 + 50, "activity", "synthetic-wrongkey"), {"activity": "idle"}),
    ], expected_delta=1)
    rep.start()
    seen = wait_opener_401s(seen, 2, 15.0)
    q, r, statuses = queue_state(rep)
    if seen["401"] < 2 or q != 1 or r != 0:
        raise PhaseError(
            f"wrongkey: expected >=2 observed 401 attempts with retry-not-quarantine, "
            f"got observed401={seen['401']} total={seen['total']} queue={q} rejected={r}/{statuses}")
    emit_line({"phase": "wrongkey", "ok": True, "queue": q, "rejected": r,
               "observed401": seen["401"], "attempts": seen["total"]})


# --------------------------------------------------------------------------
# 6. Runner.
# --------------------------------------------------------------------------
PHASES = ("baseline", "restart", "enrichment", "conflict", "split")


def main():
    try:
        cfg = read_config()
    except Exception as err:  # noqa: BLE001 — config errors are harness errors
        fail("config", err)
        sys.stdout.flush()
        os._exit(1)
        return

    code = 0
    if cfg["mode"] == "wrongkey":
        try:
            phase_wrongkey(cfg)
        except Exception as err:  # noqa: BLE001
            fail("wrongkey", err)
            code = 1
    else:
        for phase in PHASES:
            handler = {"baseline": phase_baseline, "restart": phase_restart,
                       "enrichment": phase_enrichment, "conflict": phase_conflict,
                       "split": phase_split}[phase]
            try:
                handler(cfg)
            except Exception as err:  # noqa: BLE001
                fail(phase, err)
                code = 1
                break

    # Bounded exit: delivery/beats threads are daemons and die with the
    # process; we never join them and never wait on I/O. No worker daemon
    # outlives the case.
    sys.stdout.flush()
    os._exit(code)


if __name__ == "__main__":
    main()
