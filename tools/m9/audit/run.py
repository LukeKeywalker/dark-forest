#!/usr/bin/env python3
"""M9 integration-lane creation/ownership audit driver — guard-integrated.

M9 [DF-M9-LIVE-CREATE], integration lane. Stdlib-only; NO standalone mode:
runs ONLY under tools/engine/m4-slot.sh as

    python3 -B "$ROOT/tools/m9/audit/run.py" "$EVID"

after sbt rc=0, under the held build lock and the guard-owned slot context.
Nothing here was executed or accepted by the writing lane.

GUARD PROOF (fail closed): EVID must ALREADY exist (never created here) —
canonically ``<repo>/target/verification/m4-M9-audit-<slug>`` with the slug
``M9-``-prefixed (tools/engine/m9-assets.sh discipline), directory,
non-symlink, mode 0700, current-uid owned, with the guard's fresh marker
``xml-fresh.marker``; inherited fd 9 must fstat-identify
``project/build.properties`` itself (never read/changed/locked);
``target/verification/pg.run`` must exist regular non-symlink (stat only;
tracking files NEVER opened); cwd must be the repo root; ``DF_NO_GIT``
must be exactly ``1``.

CHILD. Classpath ONLY from
``tools/m9/audit/target/streams/runtime/fullClasspath/_global/streams/export``
(absolute, existing, non-symlink entries; must carry
``darkforest/server/M9Audit.class``/``$.class`` and a repo-local entry).
Pinned JVM ``/usr/lib/jvm/java-21-openjdk-amd64/bin/java``; foreground,
NO timeouts; stdin EXACTLY ``{"scenario": "m9-invariants"}``.
``darkforest.server.M9Audit`` prints ONE flat JSON with exactly
``reservations, refusals, confirmations, staleSettles, claims, releases,
replays, denials, observations, dedupes, independence`` (ALL pinned EXACT:
3, 4, 3, 1, 2, 2, 3, 6, 1, 1, 1) and exits 0. On nonzero exit, ONLY stdout
is parsed as ``{"stage": <literal>}`` against the closed child stage set ->
fixed label ``child-<stage>`` (fallback ``child-rc``); raw output is never
emitted.

CHILD ENV (exact allowlist): ``M9_AUDIT`` == ``invariants`` plus TMPDIR,
PATH, HOME, JAVA_HOME, NODE_HOME, LANG, DF_NO_GIT (only when present). The
M9 audit child performs NO database I/O (it audits the in-process reference
interpreter), so NO DF_PG_* variable ever reaches it. Values are validated,
never echoed. No raw data anywhere.

GATES (all count-only, all fail closed):
  1. positive control: the child's summary matches the EXACT pinned totals;
  2. determinism: a SECOND identical child run must emit the IDENTICAL
     summary JSON (the scenario is deterministic; no clock/uuid/network);
  3. negative control: a child run with a MALFORMED scenario payload must
     exit nonzero with the closed ``input`` stage label (the child never
     silently accepts an unknown scenario);
  4. summary: the driver writes its own count-only record to
     ``<EVID>/audit.txt`` (O_EXCL, 0600) and prints ONE sorted JSON.

The driver NEVER creates EVID, NEVER touches the build lock, NEVER spawns
sbt, NEVER opens tracking files, and NEVER emits inputs, payloads,
identifiers or raw child output.
"""
import json
import os
import re
import stat
import subprocess
import sys
import zipfile
from pathlib import Path

sys.dont_write_bytecode = True

REPO = Path(__file__).resolve().parents[3]
JAVA_PIN = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java"
EXPORT_REL = "tools/m9/audit/target/streams/runtime/fullClasspath/_global/streams/export"
PIN_FILE = REPO / "project/build.properties"
VERIF = REPO / "target/verification"
AUDIT_CLASS = "darkforest.server.M9Audit"
AUDIT_CLASS_FILES = ("darkforest/server/M9Audit.class", "darkforest/server/M9Audit$.class")
EXPORT_MAX_BYTES = 1 << 20
SCENARIO = "m9-invariants"
# Closed child stage set — inspected from tools/m9/audit/src/main/scala/
# darkforest/server/M9Audit.scala (integration lane).
CHILD_STAGES = frozenset({
    "usage", "input", "env", "guard", "store", "reserve", "status",
    "refuse", "dispatch", "confirm", "stale-settle", "claim", "release",
    "reclaim", "replay", "cross-family", "stale-rev", "disconnect",
    "observation", "dedupe", "independence", "summary", "internal"})
# The EXACT pinned scenario totals (integration-lane contract; a drift fails
# closed — the child itself also pins them at stage "summary").
COUNT_KEYS = ("reservations", "refusals", "confirmations", "staleSettles",
              "claims", "releases", "replays", "denials", "observations",
              "dedupes", "independence")
PINNED = {"reservations": 3, "refusals": 4, "confirmations": 3,
          "staleSettles": 1, "claims": 2, "releases": 2, "replays": 3,
          "denials": 6, "observations": 1, "dedupes": 1, "independence": 1}
CHILD_ENV_NAMES = ("M9_AUDIT", "TMPDIR", "PATH", "HOME", "JAVA_HOME",
                   "NODE_HOME", "LANG", "DF_NO_GIT")

EVID_NAME = re.compile(r"^m4-M9-audit-M9-[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")


class AuditError(BaseException):
    """Fixed-stage failure. BaseException so no ``except Exception`` block
    anywhere in the pipeline can swallow it or rewrite it into raw text.
    ``extra`` may carry ONLY pre-sanitized closed data (counts); never
    inputs, exceptions or raw output."""

    def __init__(self, stage, extra=None):
        super().__init__(stage)
        self.stage = stage
        self.extra = extra or {}


def fail(stage):
    raise AuditError(stage)


def check_mode_env():
    if os.environ.get("M9_AUDIT") != SCENARIO:
        fail("mode-env")


def check_evid(arg):
    """EVID was created by the guard; it is REQUIRED, never created here."""
    name = Path(arg).name
    if not EVID_NAME.fullmatch(name):
        fail("evid")
    path = Path(arg) if os.path.isabs(arg) else REPO / arg
    if path.parent != VERIF or path.name != name:
        fail("evid")
    try:
        verif_stat = VERIF.lstat()
        path_stat = os.lstat(str(path))
    except OSError:
        fail("evid")
    if not stat.S_ISDIR(verif_stat.st_mode) or stat.S_ISLNK(verif_stat.st_mode):
        fail("evid")
    if not stat.S_ISDIR(path_stat.st_mode) or stat.S_ISLNK(path_stat.st_mode):
        fail("evid")
    if stat.S_IMODE(path_stat.st_mode) != 0o700 or path_stat.st_uid != os.getuid():
        fail("evid")
    marker = path / "xml-fresh.marker"
    try:
        marker_stat = os.lstat(str(marker))
    except OSError:
        fail("evid")
    if not stat.S_ISREG(marker_stat.st_mode) or stat.S_ISLNK(marker_stat.st_mode):
        fail("evid")
    return path


def check_workspace():
    """The driver and every relative-path gate require the repo root cwd."""
    if Path.cwd() != REPO:
        fail("workspace")


def check_no_git():
    """The slot contract: DF_NO_GIT must be exactly '1' (when present it
    must be 1; the m9 asset script requires it — refuse anything else)."""
    if os.environ.get("DF_NO_GIT") != "1":
        fail("guard")


def check_guard_fd9():
    """Inherited fd 9 must fstat-identify project/build.properties itself.
    The file is never read, changed, locked or truncated by this driver."""
    try:
        fd_stat = os.fstat(9)
        pin_stat = PIN_FILE.lstat()  # stat only; NEVER opened
    except OSError:
        fail("guard")
    if not stat.S_ISREG(fd_stat.st_mode) or not stat.S_ISREG(pin_stat.st_mode):
        fail("guard")
    if (fd_stat.st_dev, fd_stat.st_ino) != (pin_stat.st_dev, pin_stat.st_ino):
        fail("guard")


def check_pg_fixture_present():
    """pg.run must exist as a regular non-symlink file. Stat only; the
    tracking file is NEVER opened. (The M9 child performs NO database I/O —
    this is slot-context defence in depth, same discipline as M8.)"""
    try:
        run_stat = os.lstat(str(VERIF / "pg.run"))
    except OSError:
        fail("guard")
    if not stat.S_ISREG(run_stat.st_mode) or stat.S_ISLNK(run_stat.st_mode):
        fail("guard")


def child_environment():
    """Exact allowlist passthrough. M9_AUDIT is already validated; NO
    DF_PG_* variable ever reaches the M9 child (no database I/O)."""
    return {name: os.environ[name] for name in CHILD_ENV_NAMES
            if name in os.environ}


def _entry_has_class(path, class_files):
    if path.is_dir():
        return any((path / rel).is_file() for rel in class_files)
    try:
        with zipfile.ZipFile(str(path)) as archive:
            names = set(archive.namelist())
    except (OSError, zipfile.BadZipFile, ValueError):
        fail("classpath")
    return any(rel in names for rel in class_files)


def load_classpath():
    export = REPO / EXPORT_REL
    if export.is_symlink() or not export.is_file():
        fail("classpath")
    if export.stat().st_size > EXPORT_MAX_BYTES:
        fail("classpath")
    text = export.read_text(encoding="utf-8")
    entries, seen = [], set()
    repo_prefix = str(REPO) + os.sep
    audited = in_repo = False
    for raw in text.replace("\n", ":").split(":"):
        entry = raw.strip()
        if not entry or entry in seen:
            continue
        seen.add(entry)
        if not os.path.isabs(entry):
            fail("classpath")
        path = Path(entry)
        if path.is_symlink() or not path.exists():
            fail("classpath")
        if not (path.is_dir() or path.is_file()):
            fail("classpath")
        if _entry_has_class(path, AUDIT_CLASS_FILES):
            audited = True
        if entry.startswith(repo_prefix):
            in_repo = True
        entries.append(entry)
    if not entries or not audited or not in_repo:
        fail("classpath")
    return entries


def check_java():
    java = Path(JAVA_PIN)
    if java.is_symlink() or not java.is_file() or not os.access(str(java), os.X_OK):
        fail("java")
    return JAVA_PIN


def _launch(java, entries, class_name, payload, env):
    try:
        return subprocess.run(
            [java, "-cp", os.pathsep.join(entries), class_name],
            input=payload, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            env=env, cwd=str(REPO))  # foreground; NO timeout wrappers
    except OSError:
        fail("child-launch")


def _child_stage_label(proc):
    """Parse ONLY the child's stdout as {"stage": <literal>}; map a closed
    literal to the fixed driver label child-<stage>. Raw output is never
    emitted."""
    try:
        data = json.loads(proc.stdout.decode("utf-8", "strict"))
    except (ValueError, UnicodeDecodeError):
        return "child-rc"
    if (isinstance(data, dict) and set(data) == {"stage"}
            and isinstance(data["stage"], str)
            and data["stage"] in CHILD_STAGES):
        return "child-" + data["stage"]
    return "child-rc"


def _parse_summary(proc):
    try:
        result = json.loads(proc.stdout.decode("utf-8", "strict"))
    except (ValueError, UnicodeDecodeError):
        fail("child-json")
    if not isinstance(result, dict) or set(result) != set(COUNT_KEYS):
        fail("child-json")
    counts = {}
    for key in COUNT_KEYS:
        value = result[key]
        if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
            fail("child-counts")
        counts[key] = value
    return counts


def run_positive_control(java, entries, env):
    payload = json.dumps({"scenario": SCENARIO}).encode("utf-8")
    proc = _launch(java, entries, AUDIT_CLASS, payload, env)
    if proc.returncode != 0:
        fail(_child_stage_label(proc))
    return proc, _parse_summary(proc)


def run_determinism(java, entries, env, first_proc, first_counts):
    """A SECOND identical run must emit the IDENTICAL summary JSON (the
    scenario is deterministic: no clock, no uuid, no network, no threads)."""
    payload = json.dumps({"scenario": SCENARIO}).encode("utf-8")
    proc = _launch(java, entries, AUDIT_CLASS, payload, env)
    if proc.returncode != 0:
        fail(_child_stage_label(proc))
    counts = _parse_summary(proc)
    if proc.stdout != first_proc.stdout or counts != first_counts:
        fail("determinism")
    return counts


def run_negative_control(java, entries, env):
    """A MALFORMED scenario payload must fail closed at the child's 'input'
    stage (the child never silently accepts an unknown scenario)."""
    payload = json.dumps({"scenario": "m9-not-a-real-scenario"}).encode("utf-8")
    proc = _launch(java, entries, AUDIT_CLASS, payload, env)
    if proc.returncode == 0:
        fail("negative-control")
    if _child_stage_label(proc) != "child-input":
        fail("negative-control")


def write_audit(evid_dir, payload):
    handle = os.open(str(evid_dir / "audit.txt"),
                     os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(handle, "w", encoding="utf-8") as stream:
        json.dump(payload, stream, sort_keys=True)
        stream.write("\n")


def main(argv):
    os.umask(0o077)
    evid_dir = None
    try:
        if len(argv) != 2:
            fail("usage")
        check_mode_env()
        evid_dir = check_evid(argv[1])
        check_workspace()
        check_no_git()
        check_guard_fd9()
        check_pg_fixture_present()
        entries = load_classpath()
        java = check_java()
        env = child_environment()
        first_proc, first = run_positive_control(java, entries, env)
        second = run_determinism(java, entries, env, first_proc, first)
        run_negative_control(java, entries, env)
        for key in COUNT_KEYS:
            if first[key] != PINNED[key] or second[key] != PINNED[key]:
                fail("child-counts")
        summary = {
            "milestone": "M9-LIVE-CREATE",
            "lane": "integration",
            "scenario": SCENARIO,
            "synthetic": True,
            "acceptance": False,
            "ok": True,
            "counts": first,
            "pinned": dict(PINNED),
            "deterministic": True,
            "negativeControl": "child-input",
        }
        try:
            write_audit(evid_dir, summary)
        except OSError:
            fail("summary")
        print(json.dumps(summary, sort_keys=True))
        return 0
    except AuditError as exc:
        failure = {"milestone": "M9-LIVE-CREATE", "lane": "integration",
                   "stage": exc.stage, "acceptance": False}
        failure.update(exc.extra)  # pre-sanitized closed data only
        if evid_dir is not None:
            try:
                write_audit(evid_dir, failure)
            except OSError:
                pass
        print("m9-audit: " + exc.stage, file=sys.stderr)
        return 2 if exc.stage == "usage" else 1
    except BaseException:
        if evid_dir is not None:
            try:
                write_audit(evid_dir, {"milestone": "M9-LIVE-CREATE",
                                       "lane": "integration", "stage": "internal",
                                       "acceptance": False})
            except OSError:
                pass
        print("m9-audit: internal", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))