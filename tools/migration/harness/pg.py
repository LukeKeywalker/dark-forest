"""M5-H harness shared plumbing: guarded psql over the run-owned PG16 fixture.

Owned path: tools/migration/harness/ (worker H). Read-only consumed conventions:
tools/migration/importer/guard.py (the B importer's guard handshake — the same
closed psql invocation shape, bounded output and CLOSED diagnostics are mirrored
here for the H-side evidence collectors; the importer itself is NEVER modified).

RULES (fail closed everywhere):
  * OWNERSHIP IS VERIFIED, NOT ASSUMED: a container id reaching docker must be
    proven run-owned FIRST — per process, ONE bounded verification: the
    nonsecret target/verification/pg.run tracking cross-check (the importer's
    load_pg_run_tracking shape: tracked ID == bound container, tracked RUN ==
    bound run id + the guard default-profile m1 format; NEVER pg.env), then ONE
    bounded READ-ONLY `docker inspect` checks: running == true, the three
    labels (darkforest.m1 == 1, darkforest.lifecycle == pg, darkforest.run ==
    the recorded run id passed by the verified runner via argv), the ABSENCE of
    the scale profile label (darkforest.profile), AutoRemove (--rm), and image
    id == the pinned postgres:16-alpine digest. `docker inspect` on a container
    has no .Spec field (service/swarm-only) — it is NEVER used here.
  * Every database call is `docker exec [-i] <cid> psql -X -w -U darkforest
    -d <db> ...` over the container's LOCAL trust socket. NO password on any
    argv, NO PGPASSWORD, NO published port, NO host psql. The database must be
    in the owned DB_ALLOWLIST (darkforest / m5_shadow / m5_restore).
  * Docker is used ONLY for the read-only ownership inspect and the guarded
    psql exec shape — never for arbitrary CLI docker exec, never for run/pull/
    start/stop/remove, never for lifecycle or migrations.
  * psql stderr is DRAINED AND DISCARDED (it may quote row data or source
    detail); failures carry a CLOSED code only — never command text, never
    stderr content, never row content. (The bounded-capture variant exists
    ONLY for the constraint-rollback control's own closed SQLSTATE proof
    token; that stderr carries the control's sentinel, never real data.)
  * Output is bounded (1 MiB per invocation); overflow is a hard failure.
  * This module NEVER starts/stops/creates/removes containers, NEVER runs
    migrations, NEVER touches pg.env or pg.run (the gate owns lifecycle via
    tools/engine/pg-guard.sh), and NEVER writes anything except via the
    explicit fresh-only helpers callers pass in.

The `<null>` sentinel: in `-A -t` mode PostgreSQL renders NULL as an empty
string, which is ambiguous against legitimate empty strings. Queries here
COALESCE nullable columns to the literal `'<null>'`; no closed synthetic
vocabulary in the M5 fixture can produce that value, so the sentinel is
collision-free for this gate.
"""

import os
import re
import subprocess

PSQL_USER = "darkforest"
MAX_OUTPUT_BYTES = 1 << 20  # 1 MiB bounded capture per invocation (overflow = FAIL)
MAX_STDERR_BYTES = 1 << 16  # bounded stderr capture for the SQLSTATE-proof control
DEFAULT_TIMEOUT_SECONDS = 120
NULL_SENTINEL = "<null>"

# Container ids are EXACTLY the guard-verified tracked-run ids: 12 or 64 lower
# hex characters (same shape rule as tools/migration/importer/guard.py). Shape
# alone is NOT ownership: bind_owned_container() + _ensure_ownership() prove the
# id is the live, running, labeled, --rm, pinned-image, non-scaled run-owned
# container BEFORE any psql call. No name/label resolution, no bypass outside
# the verified runner.
_CONTAINER_ID_RE = re.compile(r"^(?:[0-9a-f]{12}|[0-9a-f]{64})$")

# The EXACT pinned local image (same digest the gate pins; never pulled).
PG_IMAGE_ID = "sha256:f67ed0fd71923a18e1e67a6a1a3592056b3b85616fdff9c8dc17ef2ea0ebc729"

# The ONLY databases this harness may touch (H-owned lifecycle names).
DB_ALLOWLIST = ("darkforest", "m5_shadow", "m5_restore")

# One bounded read-only inspect fetches every ownership field (pipe-separated).
# NOTE: `docker inspect` on a CONTAINER has NO .Spec field (that is a
# service/swarm field — a template using it fails and the inspect is unusable).
# Scale is judged by the guard's ACTUAL profile label instead: the default
# profile carries NO darkforest.profile label; the scale profile sets it
# (=scale), which must be refused here.
_OWNERSHIP_FORMAT = (
    '{{.State.Running}}|'
    '{{index .Config.Labels "darkforest.m1"}}|'
    '{{index .Config.Labels "darkforest.lifecycle"}}|'
    '{{index .Config.Labels "darkforest.run"}}|'
    '{{index .Config.Labels "darkforest.profile"}}|'
    '{{.HostConfig.AutoRemove}}|'
    '{{.Image}}'
)
_OWNERSHIP_MAX_BYTES = 4096
# The guard's default-profile run format (pg-guard.sh record_owned_run).
_M1_RUN_RE = re.compile(r"^m1-[0-9]{8}-[0-9]{6}-[0-9]+$")
# pg.run tracking keys — the importer guard.py load_pg_run_tracking set.
_TRACKING_KEYS = ("NAME", "ID", "RUN", "VOLUME", "BACKING")
_TRACKING_MAX_BYTES = 4096

# Per-process binding/verification state (the verified runner binds ONCE).
_BIND = {}
_VERIFIED = set()


def validate_container_id(cid: str) -> str:
    """SHAPE check only: exact 12/64 lower-hex container id. Ownership is a
    separate, stronger proof (_ensure_ownership)."""
    if not isinstance(cid, str) or not _CONTAINER_ID_RE.match(cid):
        raise HarnessError("harness-container-id-invalid",
                           "container id is not an exact 12/64-hex tracked id")
    return cid


def bind_owned_container(cid: str, run_id: str, verif_dir: str) -> None:
    """Bind the run-owned container + recorded run id + verification dir for
    THIS process. The runner passes all three from the guard-verified values;
    pg.run is read ONLY for the tracking cross-check below (NEVER pg.env).
    Ownership is PROVEN lazily on the first psql call."""
    validate_container_id(cid)
    require_ok(isinstance(run_id, str) and run_id != "" and run_id.strip() == run_id,
               "harness-run-id-invalid", "run id must be a non-empty exact string")
    require_ok(isinstance(verif_dir, str) and verif_dir != "",
               "harness-verif-dir-invalid", "verification dir must be a non-empty string")
    _BIND["cid"] = cid
    _BIND["run"] = run_id
    _BIND["verif"] = verif_dir


def _verify_pg_run_tracking() -> None:
    """Parse target/verification/pg.run exactly like the importer's
    load_pg_run_tracking (bounded read, nonsymlink, regular file, KEY=VALUE,
    no duplicated/unknown keys; NEVER pg.env) and require the tracked ID/RUN to
    agree with the bound container id / run id, and the RUN to match the guard's
    default-profile m1 format. Values are compared, never echoed."""
    path = os.path.join(_BIND["verif"], "pg.run")
    if os.path.islink(path) or not os.path.isfile(path):
        raise HarnessError("harness-tracking-missing",
                           "pg.run tracking record missing or not regular")
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as fh:
            text = fh.read(_TRACKING_MAX_BYTES)
    except OSError:
        raise HarnessError("harness-tracking-unreadable", "pg.run not readable") from None
    fields = {}
    for line in text.splitlines():
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        if key not in _TRACKING_KEYS or key in fields:
            raise HarnessError("harness-tracking-malformed",
                               "pg.run field malformed or duplicated")
        fields[key] = value
    require_ok(fields.get("ID") == _BIND["cid"], "harness-tracking-id-mismatch",
               "tracked pg.run container id does not match the bound container")
    tracked_run = fields.get("RUN", "")
    require_ok(tracked_run == _BIND["run"], "harness-tracking-run-mismatch",
               "tracked pg.run RUN does not match the bound run id")
    require_ok(bool(_M1_RUN_RE.match(tracked_run)), "harness-tracking-run-format",
               "tracked RUN does not match the guard default-profile m1 format")


def _ensure_ownership() -> None:
    """ONE bounded verification per (cid, run) per process: the pg.run tracking
    cross-check, then ONE bounded read-only docker inspect. Fails closed on any
    mismatch; values are compared, never echoed."""
    cid = _BIND.get("cid")
    run = _BIND.get("run")
    require_ok(cid and run and _BIND.get("verif"),
               "harness-container-unbound",
               "no owned container bound in this process (bind_owned_container)")
    key = (cid, run)
    if key in _VERIFIED:
        return
    _verify_pg_run_tracking()
    proc = _docker(["inspect", "-f", _OWNERSHIP_FORMAT, cid])
    require_ok(proc.returncode == 0 and 0 < len(proc.stdout) <= _OWNERSHIP_MAX_BYTES,
               "harness-ownership-inspect-failed",
               "ownership inspect failed or returned malformed output")
    fields = proc.stdout.decode("utf-8", "replace").strip().split("|")
    require_ok(len(fields) == 7,
               "harness-ownership-inspect-failed", "ownership inspect shape mismatch")
    running, m1, lifecycle, label_run, profile, autorrem, image = fields
    require_ok(running == "true", "harness-container-not-running",
               "tracked container is not running")
    require_ok(m1 == "1", "harness-label-m1-missing",
               "container lacks darkforest.m1=1")
    require_ok(lifecycle == "pg", "harness-label-lifecycle-missing",
               "container lacks darkforest.lifecycle=pg")
    require_ok(label_run == run, "harness-label-run-mismatch",
               "darkforest.run label does not match the recorded run id")
    require_ok(profile == "", "harness-container-scaled",
               "container carries the scale profile label (default profile required)")
    require_ok(autorrem == "true", "harness-container-not-rm",
               "container is not --rm (AutoRemove)")
    require_ok(image == PG_IMAGE_ID, "harness-image-pin-mismatch",
               "container image is not the pinned postgres:16-alpine digest")
    _VERIFIED.add(key)


def _check_db(db: str) -> None:
    require_ok(db in DB_ALLOWLIST, "harness-db-not-allowed",
               "database is outside the owned allowlist")

# Closed core-table inventory (schema identifiers only) — the same public-table
# allowlist the C rehearsal uses (M5RehearsalSupport.DigestTables) minus the
# m5_rehearsal.* rehearsal schema and schema_migrations. Used for the
# empty-stage / unchanged-stage controls. Post-bootstrap every table exists.
CORE_TABLES = [
    "forests",
    "workspaces",
    "membership_grants",
    "conversations",
    "events",
    "receipts",
    "audit",
    "journal",
    "nodes",
    "node_events",
    "node_flat",
    "node_graves",
    "ingest_events",
    "ingest_nodes",
    "ingest_managed",
    "ingest_meta",
    "creations",
    "creation_refusals",
    "managed_state",
    "manage_jobs",
    "manage_receipts",
    "manage_receipt_results",
    "explanation_jobs",
    "explanation_report_items",
    "explanation_refusals",
]

# Tables the import must NEVER fabricate rows in (rewrite §7: no legacy claims
# exist to journal; the new head starts at 0 with an EMPTY journal).
NO_EFFECT_TABLES = [
    "receipts", "audit", "journal", "creations", "creation_refusals",
    "managed_state", "manage_jobs", "manage_receipts", "manage_receipt_results",
    "explanation_jobs", "explanation_report_items", "explanation_refusals",
    "node_graves", "events",
]


class HarnessError(Exception):
    """Closed-code failure. The code is a closed token; detail is bounded,
    content-free fixed text (never row content, stderr text or credentials)."""

    def __init__(self, code: str, detail: str = ""):
        super().__init__(code)
        self.code = code
        self.detail = detail


def require_ok(condition: bool, code: str, detail: str = "") -> None:
    if not condition:
        raise HarnessError(code, detail)


def _docker(args, stdin=None, timeout=DEFAULT_TIMEOUT_SECONDS):
    try:
        proc = subprocess.run(
            ["docker"] + args,
            input=stdin,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
        )
    except FileNotFoundError:
        raise HarnessError("harness-docker-missing", "docker executable not found") from None
    except subprocess.TimeoutExpired:
        raise HarnessError("harness-timeout", "docker invocation exceeded the bounded timeout") from None
    return proc


def psql_script(cid: str, db: str, script: bytes,
                timeout: int = DEFAULT_TIMEOUT_SECONDS) -> int:
    """Run one SQL script through the container's local trust socket.

    Returns the psql exit code. Stderr is drained and DISCARDED. A failed
    invocation with ON_ERROR_STOP aborts any open transaction (rollback on
    disconnect) — that is the constraint-rollback control's mechanism.
    Output overflow fails closed.
    """
    validate_container_id(cid)
    _check_db(db)
    _ensure_ownership()
    args = ["exec", "-i", cid,
            "psql", "-X", "-w", "-U", PSQL_USER, "-d", db, "-v", "ON_ERROR_STOP=1"]
    proc = _docker(args, stdin=script, timeout=timeout)
    if len(proc.stdout) > MAX_OUTPUT_BYTES:
        raise HarnessError("harness-output-overflow", "psql stdout exceeded the bounded cap")
    return proc.returncode


def psql_script_capture(cid: str, db: str, script: bytes,
                        timeout: int = DEFAULT_TIMEOUT_SECONDS):
    """Like psql_script but returns (rc, stderr_bytes) with stderr bounded at
    MAX_STDERR_BYTES. Used ONLY by the constraint-rollback control, which scans
    the bounded stderr for its own closed SQLSTATE proof token; the token text
    is the control's own sentinel (never row content, never credentials).
    Overflow of either stream fails closed."""
    validate_container_id(cid)
    _check_db(db)
    _ensure_ownership()
    args = ["exec", "-i", cid,
            "psql", "-X", "-w", "-U", PSQL_USER, "-d", db, "-v", "ON_ERROR_STOP=1"]
    proc = _docker(args, stdin=script, timeout=timeout)
    if len(proc.stdout) > MAX_OUTPUT_BYTES:
        raise HarnessError("harness-output-overflow", "psql stdout exceeded the bounded cap")
    if len(proc.stderr) > MAX_STDERR_BYTES:
        raise HarnessError("harness-output-overflow", "psql stderr exceeded the bounded cap")
    return proc.returncode, proc.stderr


def psql_query(cid: str, db: str, sql: str,
               timeout: int = DEFAULT_TIMEOUT_SECONDS) -> list:
    """Read-only single query; returns rows as lists of strings (-A -t, US sep).

    Closed failure codes only; stderr discarded; bounded output.
    """
    validate_container_id(cid)
    _check_db(db)
    _ensure_ownership()
    args = ["exec", cid,
            "psql", "-X", "-w", "-U", PSQL_USER, "-d", db,
            "-v", "ON_ERROR_STOP=1", "-A", "-t", "-F", "\x1f", "-c", sql]
    proc = _docker(args, timeout=timeout)
    if proc.returncode != 0:
        raise HarnessError("harness-psql-failed", "read-only query exit code %d" % proc.returncode)
    if len(proc.stdout) > MAX_OUTPUT_BYTES:
        raise HarnessError("harness-output-overflow", "psql output exceeded the bounded cap")
    text = proc.stdout.decode("utf-8", "replace")
    rows = []
    for line in text.splitlines():
        if line == "":
            continue
        rows.append(line.split("\x1f"))
    return rows


def query_one_scalar(cid: str, db: str, sql: str, timeout=DEFAULT_TIMEOUT_SECONDS) -> str:
    rows = psql_query(cid, db, sql, timeout=timeout)
    require_ok(len(rows) == 1 and len(rows[0]) == 1,
               "harness-query-shape", "expected exactly one scalar cell")
    return rows[0][0]


def stage_counts(cid: str, db: str, timeout: int = DEFAULT_TIMEOUT_SECONDS) -> dict:
    """Row counts for EVERY core table in ONE bounded read-only query.

    Returns {table: count}. A missing table is a closed failure (the stage
    must be migrated before any control runs).
    """
    parts = ["SELECT '%s', count(*) FROM %s" % (t, t) for t in CORE_TABLES]
    sql = " UNION ALL ".join(parts) + " ORDER BY 1"
    rows = psql_query(cid, db, sql, timeout=timeout)
    require_ok(len(rows) == len(CORE_TABLES),
               "harness-count-shape", "expected one count row per core table")
    counts = {}
    for row in rows:
        require_ok(len(row) == 2 and row[0] in CORE_TABLES,
                    "harness-count-shape", "unexpected count row shape")
        counts[row[0]] = int(row[1])
    return counts


def core_tables_empty(cid: str, db: str, timeout: int = DEFAULT_TIMEOUT_SECONDS):
    """(all_empty, counts). Fails closed on any query/shape problem."""
    counts = stage_counts(cid, db, timeout=timeout)
    nonempty = {t: n for t, n in counts.items() if n != 0}
    return (not nonempty), counts


def rehearsal_schema_present(cid: str, db: str, timeout: int = DEFAULT_TIMEOUT_SECONDS) -> bool:
    rows = psql_query(cid, db,
                      "SELECT count(*) FROM information_schema.tables WHERE table_schema='m5_rehearsal'",
                      timeout=timeout)
    require_ok(len(rows) == 1 and len(rows[0]) == 1,
               "harness-query-shape", "rehearsal-schema probe shape")
    return int(rows[0][0]) > 0


def write_fresh_private(path: str, text: str) -> None:
    """Fresh-only (O_EXCL), regular, 0600 output. Never overwrites evidence."""
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        os.write(fd, text.encode("utf-8"))
    finally:
        os.close(fd)


def sha256_file(path: str) -> str:
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()
