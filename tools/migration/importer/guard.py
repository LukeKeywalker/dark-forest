"""Guard handshake, container/tracking verification and the guarded psql plumbing.

Contract (normative text: tools/migration/importer.md §Guard handshake):

  * The RUNNING guard (worker C's orchestrator) writes a grant token file BEFORE invoking
    the importer. Token format (single line, strict):
        darkforest-m5-importer-grant <run-slug> <container-id>
    where <run-slug> matches ^[A-Za-z0-9][A-Za-z0-9._-]{2,40}$ and <container-id> is a
    12- or 64-hex Docker container id.
  * The importer validates the token at START and re-validates at END as RAW BYTES plus
    the parsed (slug, container-id) pair; any change fails closed. The importer NEVER
    writes, moves or deletes the token — the guard owns it.
  * Container verification (read-only `docker inspect`, re-run immediately before the
    write): the target must be the LIVE run-owned pg-lifecycle fixture —
      - image `postgres:16-alpine` (NEVER the scale profile: a darkforest.profile=scale
        label is refused),
      - labels darkforest.m1=1 and darkforest.lifecycle=pg,
      - label darkforest.run EXACTLY equals the RUN field of the tracked
        `target/verification/pg.run` record (format m1-YYYYmmdd-HHMMSS-pid — the
        pg-lifecycle run id, NOT an arbitrary slug),
      - the container id EXACTLY matches the tracked ID field (12-hex prefix or full
        64-hex equality),
      - the container is RUNNING.
    The `pg.env` file is NEVER read (type-checked only by the lifecycle helpers; this
    importer does not touch it at all). No pg.env contents are ever parsed or printed.
  * EVERY database call is `docker exec -i <cid> psql -X -w -U <db-user> -d <db> ...`
    over the container's LOCAL trust socket: NO password on the CLI, NO PGPASSWORD, no
    network port, bounded timeout. Output OVERFLOW is a hard failure (never truncated
    data); failure diagnostics are CLOSED (exit code only — no psql stderr text, no
    source detail ever leaves this module).
"""

import os
import re
import subprocess
import time

from errors import ImporterError

TOKEN_PREFIX = "darkforest-m5-importer-grant"
TOKEN_RE = re.compile(
    r"^darkforest-m5-importer-grant ([A-Za-z0-9][A-Za-z0-9._-]{2,40}) ([0-9a-f]{12}|[0-9a-f]{64})\n?$")
CONTAINER_ID_RE = re.compile(r"^([0-9a-f]{12}|[0-9a-f]{64})$")
PG_RUN_ID_RE = re.compile(r"^m1-[0-9]{8}-[0-9]{6}-[0-9]+$")
PG_IMAGE_REQUIRED = "postgres:16-alpine"
PG_USER = "darkforest"
DEFAULT_TIMEOUT_SECONDS = 300
MAX_OUTPUT_BYTES = 1 << 20  # 1 MiB bounded capture per psql invocation (overflow = FAIL)

# Repository root (this file lives at <root>/tools/migration/importer/guard.py).
_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
PG_RUN_FILE = os.path.join(_ROOT, "target", "verification", "pg.run")


def validate_container_id(cid: str) -> str:
    if not isinstance(cid, str) or not CONTAINER_ID_RE.fullmatch(cid):
        raise ImporterError("container-id-malformed", "container id is not 12/64-hex")
    return cid


def _read_token_bytes(path: str) -> bytes:
    if not os.path.exists(path):
        raise ImporterError("guard-token-missing", "grant token file does not exist")
    if os.path.islink(path):
        raise ImporterError("guard-token-symlink", "grant token is a symlink; refusing")
    if not os.path.isfile(path):
        raise ImporterError("guard-token-missing", "grant token is not a regular file")
    try:
        with open(path, "rb") as fh:
            return fh.read(4096)
    except OSError:
        raise ImporterError("guard-token-missing", "grant token not readable") from None


def parse_token(raw: bytes) -> tuple:
    text = raw.decode("utf-8", "replace")
    m = TOKEN_RE.fullmatch(text)
    if not m:
        raise ImporterError("guard-token-malformed", "grant token format invalid")
    return m.group(1), m.group(2)


def read_guard_token(path: str) -> tuple:
    """Validate the grant token; returns (run_slug, container_id). Read-only, fail closed."""
    return parse_token(_read_token_bytes(path))


def load_pg_run_tracking() -> tuple:
    """Parse the pg-lifecycle run tracking record `target/verification/pg.run`
    (NAME/ID/RUN; never pg.env). Fail closed on anything ambiguous. Returns (id, run)."""
    if not os.path.exists(PG_RUN_FILE):
        raise ImporterError("pg-tracking-missing", "pg.run tracking record does not exist")
    if os.path.islink(PG_RUN_FILE):
        raise ImporterError("pg-tracking-malformed", "pg.run is a symlink; refusing to follow")
    if not os.path.isfile(PG_RUN_FILE):
        raise ImporterError("pg-tracking-missing", "pg.run is not a regular file")
    try:
        with open(PG_RUN_FILE, "r", encoding="utf-8", errors="replace") as fh:
            text = fh.read(4096)
    except OSError:
        raise ImporterError("pg-tracking-missing", "pg.run not readable") from None
    fields = {}
    for line in text.splitlines():
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        if key in fields or key not in ("NAME", "ID", "RUN", "VOLUME", "BACKING"):
            raise ImporterError("pg-tracking-malformed", "pg.run field malformed or duplicated")
        fields[key] = value.strip()
    if "ID" not in fields or "RUN" not in fields:
        raise ImporterError("pg-tracking-malformed", "pg.run must carry ID= and RUN=")
    cid = fields["ID"]
    if not CONTAINER_ID_RE.fullmatch(cid):
        raise ImporterError("pg-tracking-malformed", "pg.run ID is not a valid container id")
    run = fields["RUN"]
    if not PG_RUN_ID_RE.fullmatch(run):
        # m2-scale-* (or any foreign) run ids are refused: the importer only accepts the
        # default-profile pg-lifecycle fixture, never a scale container.
        raise ImporterError("pg-tracking-mismatch", "pg.run RUN is not a default-profile m1 run id")
    if fields.get("VOLUME") or fields.get("BACKING"):
        raise ImporterError("pg-tracking-mismatch", "pg.run carries scale-profile fields; refused")
    return cid, run


def container_id_matches(tracked_id: str, docker_id: str) -> bool:
    if tracked_id == docker_id:
        return True
    return len(tracked_id) == 12 and docker_id.startswith(tracked_id)


class Guard:
    """Holds the verified handshake state for one importer invocation."""

    def __init__(self, token_path: str, container_id: str,
                 timeout_seconds: int = DEFAULT_TIMEOUT_SECONDS, database: str = "darkforest"):
        if database not in ("darkforest", "m5_shadow"):
            raise ImporterError("database-flag-invalid", "database must be darkforest or m5_shadow")
        validate_container_id(container_id)
        self.token_path = token_path
        self.timeout_seconds = timeout_seconds
        self._container_id = container_id
        self.database = database
        self._token_bytes = _read_token_bytes(token_path)
        self.run_slug, token_cid = parse_token(self._token_bytes)
        if token_cid != container_id:
            raise ImporterError("guard-token-malformed",
                                "token container id does not match --pg-container-id")
        # Tracked pg-lifecycle run identity (ID + RUN) — read ONCE here, re-verified
        # before the write by verify_before_write().
        self._tracked_id, self._tracked_run = load_pg_run_tracking()

    def verify_end(self) -> None:
        """Re-read the token as RAW BYTES; any change (or re-parse drift) fails closed."""
        now = _read_token_bytes(self.token_path)
        if now != self._token_bytes:
            raise ImporterError("guard-token-changed", "grant token changed during the run")
        slug, cid = parse_token(now)
        if slug != self.run_slug or cid != self._container_id:
            raise ImporterError("guard-token-changed", "grant token identity drift at end")

    # -- docker plumbing (read-only inspect + exec; never lifecycle) -------------------------

    def _docker(self, args: list, stdin: bytes = None) -> subprocess.CompletedProcess:
        try:
            proc = subprocess.run(
                ["docker"] + args,
                input=stdin,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                timeout=self.timeout_seconds,
            )
        except FileNotFoundError:
            raise ImporterError("docker-unavailable", "docker executable not found") from None
        except subprocess.TimeoutExpired:
            raise ImporterError("psql-timeout", "docker invocation exceeded the bounded timeout") from None
        return proc

    def inspect_container(self) -> None:
        """Full fixture verification against the tracked pg.run record (read-only)."""
        fmt = ("{{.Config.Image}}|{{.State.Running}}|{{.Id}}|"
               "{{index .Config.Labels \"darkforest.m1\"}}|"
               "{{index .Config.Labels \"darkforest.lifecycle\"}}|"
               "{{index .Config.Labels \"darkforest.run\"}}|"
               "{{index .Config.Labels \"darkforest.profile\"}}")
        proc = self._docker(["inspect", "-f", fmt, self._container_id])
        if proc.returncode != 0:
            raise ImporterError("container-not-ours", "docker inspect failed for the target container")
        parts = proc.stdout.decode("utf-8", "replace").strip().split("|")
        if len(parts) < 7:
            raise ImporterError("container-not-ours", "docker inspect output unexpected")
        image, running, docker_id, m1, lifecycle, label_run, profile = parts[:7]
        if image != PG_IMAGE_REQUIRED:
            # EXACT match (not a prefix): digest-suffixed or foreign image references
            # fail closed — only the plain pinned fixture image is accepted.
            raise ImporterError("container-image-invalid",
                                "container image is not the pinned postgres:16-alpine fixture")
        if profile == "scale":
            raise ImporterError("container-image-invalid", "scale-profile container is refused")
        if running != "true":
            raise ImporterError("container-not-running", "container is not running")
        if m1 != "1" or lifecycle != "pg":
            raise ImporterError("container-not-ours", "container lacks the pg-lifecycle labels")
        if label_run != self._tracked_run:
            raise ImporterError("pg-tracking-mismatch",
                                "container darkforest.run label does not match the tracked pg.run RUN")
        if not container_id_matches(self._tracked_id, docker_id):
            raise ImporterError("pg-tracking-mismatch",
                                "container id does not match the tracked pg.run ID")

    def wait_ready(self, attempts: int = 30) -> None:
        """Bounded readiness probe (pg_isready inside the container; no lifecycle actions)."""
        for _ in range(attempts):
            proc = self._docker(["exec", self._container_id, "pg_isready", "-U", PG_USER,
                                 "-d", self.database])
            if proc.returncode == 0:
                return
            time.sleep(1)
        raise ImporterError("container-not-ready", "container did not become ready within the bounded wait")

    def verify_before_write(self) -> None:
        """Re-load the tracked pg.run record and RE-VERIFY it is byte-identical (ID and
        RUN; the RUN must still match the m1-* default-profile format — enforced by
        load_pg_run_tracking), then re-run the FULL container verification and the
        raw-token re-check immediately before the import write (the guard may revoke by
        rewriting/removing the token, restarting the container, or re-tracking a new run
        between preflight and the write)."""
        tracked_id, tracked_run = load_pg_run_tracking()
        if tracked_id != self._tracked_id or tracked_run != self._tracked_run:
            raise ImporterError("pg-tracking-mismatch",
                                "tracked pg.run record changed between start and write")
        self.inspect_container()
        self.verify_end()

    # -- bounded output (overflow is a hard failure; never truncated data) -------------------

    @staticmethod
    def _bounded(stdout: bytes) -> str:
        if len(stdout) > MAX_OUTPUT_BYTES:
            raise ImporterError("psql-output-overflow",
                                "psql output exceeded the bounded capture cap")
        return stdout.decode("utf-8", "replace")

    # -- psql --------------------------------------------------------------------------------

    def psql(self, script: bytes) -> None:
        """Run one SQL script through the container's local trust socket.

        The script itself carries the explicit BEGIN/COMMIT (atomicity is part of the
        emitted contract, not a psql flag). NO password is ever passed (local trust
        socket, no PGPASSWORD, nothing secret on the argv). Failure diagnostics are
        CLOSED: the exit code only — stderr is drained and DISCARDED (it may quote row
        data or source detail); it never leaves this module.
        """
        args = [
            "exec", "-i", self._container_id,
            "psql", "-X", "-w", "-U", PG_USER, "-d", self.database, "-v", "ON_ERROR_STOP=1",
        ]
        proc = self._docker(args, stdin=script)
        if proc.returncode != 0:
            # CLOSED diagnostic: rc only. stderr deliberately not surfaced.
            raise ImporterError("psql-failed", "psql exit code {}".format(proc.returncode))
        self._bounded(proc.stdout)  # overflow fails closed; content is not needed

    def psql_query(self, sql: str) -> list:
        """Read-only single query; returns list of tuple-strings (-A -t, US field sep)."""
        args = [
            "exec", self._container_id,
            "psql", "-X", "-w", "-U", PG_USER, "-d", self.database,
            "-v", "ON_ERROR_STOP=1", "-A", "-t", "-F", "\x1f", "-c", sql,
        ]
        proc = self._docker(args)
        if proc.returncode != 0:
            raise ImporterError("psql-failed", "read-only query exit code {}".format(proc.returncode))
        text = self._bounded(proc.stdout)
        out = []
        for line in text.splitlines():
            if line == "":
                continue
            out.append(tuple(line.split("\x1f")))
        return out
