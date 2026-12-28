#!/usr/bin/env python3
"""M8 lane-J parity audit driver — guard-integrated (J4 final).

M8 [M8-LIVE-READ-ONLY-FOREST], lane J. Stdlib-only; NO standalone mode:
runs ONLY under tools/engine/m4-slot.sh (lane H) as

    python3 -B "$ROOT/tools/m8/audit/run.py" "$EVID" "$M8_AUDIT_MODE"

after sbt rc=0 and aux=0, under the held build lock and the LIVE guard-
owned loopback pg fixture. Nothing here was executed or accepted.

GUARD PROOF (fail closed): EVID must ALREADY exist (never created here) —
canonically ``<repo>/target/verification/m4-M8-parity-<mode>-<slug>``,
directory, non-symlink, mode 0700, current-uid owned, with the guard's
fresh marker ``xml-fresh.marker``; inherited fd 9 must fstat-identify
``project/build.properties`` itself (never read/changed/locked);
``target/verification/pg.run`` must exist regular non-symlink (stat only;
tracking files NEVER opened). cwd must be the repo root in BOTH modes.

ENV (validated, never echoed): ``M8_AUDIT`` == mode argument; ``DF_PG_URL``
exactly ``jdbc:postgresql://127.0.0.1:<port>/darkforest``; ``DF_PG_USER``
exactly ``darkforest``; nonempty ``DF_PG_PASSWORD``. Child env is the exact
allowlist: those four plus TMPDIR, PATH, HOME, JAVA_HOME, NODE_HOME, LANG,
DF_NO_GIT (only when present). No raw data anywhere.

MODES. fixture: deterministic synthetic UUIDs, synthetic workspace
``/isolated/fixture``; >= 12 visible nodes, visible depth >= 5, archived
subtree; before BOTH Java children: the pinned feed-test gate
(``unittest.defaultTestLoader.discover('tools/m8/feed/tests',
top_level_dir='.')``, >= 58 tests, zero failures/errors/skips/expected/
unexpected; reports counts + ``test_[A-Za-z0-9_]+`` names only) and
``bash tools/m8/serve/isolation-check.sh`` (restricted env; raw output
discarded; reports count-only pass or fixed A*/B* invariant labels).
source: ONLY via inherited canonical ``M8_ROOT_ID``/``M8_TIP_ID`` through
``darkforest.host.canvas.CanvasAPI`` (HTTPS/loopback, key via ``from_env``),
EXACTLY ``GET /api/conversations/<UUID>``; TIP -> chain -> ROOT (<= 32);
fail-closed per-record validation (id, ``tags.forestroot``,
``workspace.working_dir == repo cwd``, NO coercion of child lists, no
duplicate children, exact ``archived`` flag, ``execution_status`` a known
``feed.STATUS_TABLE`` key — never guessed, explanation runs rejected);
tip's direct children (<= 32); provided child lists DELIBERATELY restricted
to the authorized set before the feed.

FEED (tools/m8/feed/mirror.py): ``Mirror(":memory:", root_id, workspace)``;
``poll(fetch(cid))``; ``drain(send -> 204)`` collecting events IN MEMORY;
report ``complete``; repeat identical poll MUST yield zero events;
``close()``. The only DB opened by the driver is Mirror's ``:memory:``
SQLite.

CHILDREN. Classpath ONLY from
``tools/m8/audit/target/streams/runtime/fullClasspath/_global/streams/export``
(absolute, existing, non-symlink entries; must carry
``darkforest/server/M8Audit.class``/``$.class`` and a repo-local entry).
Pinned JVM ``/usr/lib/jvm/java-21-openjdk-amd64/bin/java``; foreground,
NO timeouts; stdin ONLY:
``{"mode", "workspace", "events", "expected"}``.
``darkforest.server.M8Audit`` prints ONE flat JSON with exactly
``nodes, edges, maxDepth, links, replay, restart, denied, recovered,
clipped`` (positive ints; ``nodes``/``edges`` exact, ``links`` == nodes
incl. ROOT, ``maxDepth`` EXACT (ROOT = 0), ``denied`` >= 7) and exits 0.
``darkforest.server.M8Browser`` (fixture ONLY; same stdin + env) prints
EXACTLY ``{"checks":12}`` (J7: 12 mandatory checks = the original 9 + 3
additive synthetic incremental gates) and exits 0. On nonzero exit, ONLY stdout is
parsed as ``{"stage": <literal>}`` against the closed child sets below ->
fixed label ``child-<stage>`` / ``browser-<stage>`` (fallback ``child-rc``
/ ``browser-rc``); raw output never emitted.

    M8Audit stages: usage, mode-env, db-env, guard, workspace, input,
      database, store, ingest, auth, anonymous, replay, restart, window,
      depth, links, ungranted, revoke, recovery, writes, summary, internal.
    M8Browser stages: usage, env, input, workspace, assets, launch,
      provision, browser, counts, internal; plus its 12 check ids (the 9
      listed below plus 3 additive synthetic incremental gates) and the
      fixed K diagnostic literals (J6/J7):
      m8-readonly-bootstrap, m8-connected, m8-no-picker,
      m8-no-write-controls, m8-list-nested, m8-deep-child-link,
      m8-parent-nav, m8-zoom, m8-unauth-no-fallback, m8-list-empty,
      m8-list-missing, m8-list-level, m8-list-extra, m8-list-toggle,
      m8-link-click, m8-link-target, m8-zoom-value, m8-live-add,
      m8-leaf-link, m8-live-archive, m8-add-http, m8-archive-http,
      m8-archive-hide, m8-archive-restore.

OUTPUT: success — ONE closed summary JSON (stdout + ``EVID/audit.txt``,
0600 create-new); failure — ONE fixed stage (stderr + ``EVID/audit.txt``),
nonzero exit (2 usage, 1 failure); failures additive, never masking.

CLOSED STAGE VOCABULARY: usage, mode-env, evid, guard, pg-env, source-auth,
workspace, feed-tests, isolation, classpath, java, canvas, source-scope,
feed-api, feed-run, feed-replay, feed-empty, feed-incomplete, expected,
child-launch, child-rc, child-json, child-counts, child-<stage>, browser-rc,
browser-<stage>, browser, summary, internal.
"""

from __future__ import annotations

import datetime
import json
import os
import re
import stat
import subprocess
import sys
import uuid
import zipfile
from pathlib import Path

sys.dont_write_bytecode = True

REPO = Path(__file__).resolve().parents[3]
JAVA_PIN = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java"
EXPORT_REL = "tools/m8/audit/target/streams/runtime/fullClasspath/_global/streams/export"
PIN_FILE = REPO / "project/build.properties"
VERIF = REPO / "target/verification"
AUDIT_CLASS = "darkforest.server.M8Audit"
AUDIT_CLASS_FILES = ("darkforest/server/M8Audit.class", "darkforest/server/M8Audit$.class")
BROWSER_CLASS = "darkforest.server.M8Browser"
BROWSER_CLASS_FILES = ("darkforest/server/M8Browser.class", "darkforest/server/M8Browser$.class")
FIXTURE_WORKSPACE = "/isolated/fixture"
FEED_TEST_MIN = 58
ISOLATION_CHECK = "tools/m8/serve/isolation-check.sh"
CHAIN_MAX = 32
CHILDREN_MAX = 32
FEED_CONV_MAX = 64
FEED_EVENT_MAX = 100000
EXPORT_MAX_BYTES = 1 << 20
COUNT_KEYS = ("nodes", "edges", "maxDepth", "links", "replay",
              "restart", "denied", "recovered", "clipped")
# Closed child stage sets — inspected from tools/m8/audit/src/main/scala/
# darkforest/server/M8Audit.scala and M8Browser.scala (lane I / lane K).
AUDIT_CHILD_STAGES = frozenset({
    "usage", "mode-env", "db-env", "guard", "workspace", "input",
    "database", "store", "ingest", "auth", "anonymous", "replay",
    "restart", "window", "depth", "links", "ungranted", "revoke",
    "recovery", "writes", "summary", "internal"})
BROWSER_CHILD_STAGES = frozenset({
    "usage", "env", "input", "workspace", "assets", "launch",
    "provision", "browser", "counts", "internal"} | {
    # The 9 mandatory M8Browser UI check ids (lane K M8Browser.scala
    # CheckIds) — sanitized closed failure handling.
    "m8-readonly-bootstrap", "m8-connected", "m8-no-picker",
    "m8-no-write-controls", "m8-list-nested", "m8-deep-child-link",
    "m8-parent-nav", "m8-zoom", "m8-unauth-no-fallback"} | {
    # K synthetic diagnostic vocabulary (lane J6): sanitized closed labels.
    "m8-list-empty", "m8-list-missing", "m8-list-level", "m8-list-extra",
    "m8-list-toggle", "m8-link-click", "m8-link-target", "m8-zoom-value"} | {
    # K synthetic incremental-gate diagnostic vocabulary (lane J7).
    "m8-live-add", "m8-leaf-link", "m8-live-archive", "m8-add-http",
    "m8-archive-http", "m8-archive-hide", "m8-archive-restore"})
BROWSER_CHECKS = 12  # pinned success schema: {"checks":12} ONLY (J7: 9 + 3)
CHILD_ENV_NAMES = ("DF_PG_URL", "DF_PG_USER", "DF_PG_PASSWORD", "M8_AUDIT",
                   "TMPDIR", "PATH", "HOME", "JAVA_HOME", "NODE_HOME",
                   "LANG", "DF_NO_GIT")

EVID_NAME = re.compile(
    r"^m4-M8-parity-(fixture|source)-[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
PG_URL = re.compile(r"jdbc:postgresql://127\.0\.0\.1:(\d{2,5})/darkforest\Z")
_TEST_METHOD = re.compile(r"test_[A-Za-z0-9_]+\Z")
_INVARIANT_LABEL = re.compile(r"[AB][0-9]+[a-z]?\Z")
_ISOLATION_FAIL_LINE = re.compile(r"\bFAIL:\s+([AB][0-9]+[a-z]?)\b")


class AuditError(BaseException):
    """Fixed-stage failure. BaseException so no ``except Exception`` block
    anywhere in the pipeline can swallow it or rewrite it into raw text.
    ``extra`` may carry ONLY pre-sanitized closed data (counts and
    ``test_[A-Za-z0-9_]+`` / invariant labels); never inputs, exceptions
    or raw output."""

    def __init__(self, stage, extra=None):
        super().__init__(stage)
        self.stage = stage
        self.extra = extra or {}


def fail(stage):
    raise AuditError(stage)


def canon_id(value):
    """Canonical UUID string or None (never relabels, never guesses)."""
    if not isinstance(value, str):
        return None
    try:
        parsed = uuid.UUID(value)
    except (ValueError, AttributeError, TypeError):
        return None
    text = str(parsed)
    return text if text == value else None


def aware_iso(value):
    """True only for a timezone-aware ISO-8601 string (Mirror requirement)."""
    if not isinstance(value, str) or not value or len(value) > 64:
        return False
    try:
        parsed = datetime.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return False
    return parsed.tzinfo is not None


# --- guard-integrated argument / evidence / environment validation ----------------------

def check_mode_env(mode):
    if os.environ.get("M8_AUDIT") != mode:
        fail("mode-env")


def check_evid(arg, mode):
    """EVID was created by the guard; it is REQUIRED, never created here."""
    name = Path(arg).name
    if not EVID_NAME.fullmatch(name) or name.split("-")[3] != mode:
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
    return str(REPO)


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
    tracking file is NEVER opened."""
    try:
        run_stat = os.lstat(str(VERIF / "pg.run"))
    except OSError:
        fail("guard")
    if not stat.S_ISREG(run_stat.st_mode) or stat.S_ISLNK(run_stat.st_mode):
        fail("guard")


def check_pg_env():
    """The guard-owned fresh PG fixture contract. Values are validated,
    NEVER echoed."""
    if not PG_URL.fullmatch(os.environ.get("DF_PG_URL", "")):
        fail("pg-env")
    if os.environ.get("DF_PG_USER") != "darkforest":
        fail("pg-env")
    if not os.environ.get("DF_PG_PASSWORD"):
        fail("pg-env")


def child_environment():
    """Exact allowlist passthrough; the four required variables are already
    validated present. No other variable ever reaches a child."""
    return {name: os.environ[name] for name in CHILD_ENV_NAMES
            if name in os.environ}


# --- mode authorization ----------------------------------------------------------------

def authorize_mode(mode):
    if mode == "fixture":
        if "M8_ROOT_ID" in os.environ or "M8_TIP_ID" in os.environ:
            fail("source-auth")  # a live-scope variable in fixture mode: refuse
        return None, None
    root = canon_id(os.environ.get("M8_ROOT_ID", ""))
    tip = canon_id(os.environ.get("M8_TIP_ID", ""))
    if root is None or tip is None:
        fail("source-auth")
    return root, tip


# --- fixture-mode gates: feed tests + isolation check --------------------------------------

def run_feed_tests():
    """Pinned J3 invocation; reports counts + sanitized method names only."""
    import unittest
    if str(REPO) not in sys.path:
        sys.path.insert(0, str(REPO))
    try:
        suite = unittest.defaultTestLoader.discover(
            "tools/m8/feed/tests", top_level_dir=".")
        result = unittest.TestResult()
        suite.run(result)
    except AuditError:
        raise
    except BaseException:
        fail("feed-tests")  # discovery/import failure: never raw text
    tests = result.testsRun
    bad = result.failures + result.errors + result.unexpectedSuccesses
    if tests < FEED_TEST_MIN or bad or result.skipped or result.expectedFailures:
        names = set()
        for test, _detail in bad:
            method = getattr(test, "_testMethodName", None)
            names.add(method if isinstance(method, str)
                      and _TEST_METHOD.fullmatch(method) else "test_unknown")
        raise AuditError("feed-tests", {"feed_tests": {
            "tests": tests, "failed": sorted(names)}})
    return {"tests": tests, "failed": []}


def run_isolation_check():
    """Foreground bash tools/m8/serve/isolation-check.sh; raw output is
    discarded. Reports count-only pass, or fixed invariant labels only."""
    env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"),
           "LANG": "C.UTF-8"}  # restricted; no credentials, no PG config
    try:
        proc = subprocess.run(
            ["bash", ISOLATION_CHECK], stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, env=env, cwd=str(REPO))
    except OSError:
        fail("isolation")
    if proc.returncode == 0:
        return {"passed": True, "invariants": []}
    labels = set()
    try:
        text = proc.stdout.decode("utf-8", "strict")
    except UnicodeDecodeError:
        text = ""
    for match in _ISOLATION_FAIL_LINE.finditer(text):
        label = match.group(1)
        if _INVARIANT_LABEL.fullmatch(label):
            labels.add(label)
    if not labels:
        labels.add("unknown")
    raise AuditError("isolation", {"isolation": {
        "passed": False, "invariants": sorted(labels)}})


# --- classpath / pinned java -----------------------------------------------------------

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


# --- deterministic synthetic fixture ------------------------------------------------------

# Deterministic FIXED synthetic UUIDs (canonical lowercase; never real data).
_FIXTURE_IDS = {
    name: "00000000-0000-4000-8000-%012d" % index
    for index, name in enumerate(
        ["R", "V1", "V2", "V3", "V4", "V5", "X3", "W3", "X2", "W1", "W2",
         "W4", "X1", "A1", "A4", "A2", "A3"], start=1)
}
# name -> (parent name, archived). Visible: 13 nodes (>= 12), deepest visible
# depth 6 (ROOT = 0, >= 5). Archived subtree: A1 -> A2 -> A3; A4 is a
# non-archived descendant of archived A1 and is therefore hidden too.
_FIXTURE_PARENTS = {
    "R": None, "V1": "R", "V2": "V1", "V3": "V2", "V4": "V3", "V5": "V4",
    "X3": "V1", "W3": "V2", "X2": "W3", "W1": "V3", "W2": "V4", "W4": "W1",
    "X1": "V5", "A1": "V2", "A4": "A1", "A2": "A1", "A3": "A2",
}
_FIXTURE_ARCHIVED = {"A1", "A2", "A3"}
_FIXTURE_STATUSES = {"R": "idle", "V1": "running"}  # rest: "finished"


def build_fixture():
    """17 synthetic conversations: 13 visible (depth 6) + archived subtree.
    Workspace is the synthetic FIXTURE_WORKSPACE, never the repo path."""
    base = datetime.datetime(2026, 1, 1, tzinfo=datetime.timezone.utc)
    records = {}
    for index, (name, parent) in enumerate(_FIXTURE_PARENTS.items()):
        records[_FIXTURE_IDS[name]] = {
            "id": _FIXTURE_IDS[name],
            "parent": _FIXTURE_IDS[parent] if parent is not None else None,
            "archived": name in _FIXTURE_ARCHIVED,
            "children": [],
            "created_at": (base + datetime.timedelta(minutes=index)).isoformat()
                          .replace("+00:00", "Z"),
            "execution_status": _FIXTURE_STATUSES.get(name, "finished"),
        }
    for name, parent in _FIXTURE_PARENTS.items():
        if parent is not None:
            records[_FIXTURE_IDS[parent]]["children"].append(_FIXTURE_IDS[name])
    return _FIXTURE_IDS["R"], records


# --- authorized source walk ---------------------------------------------------------------

def _canvas_api():
    try:
        if str(REPO) not in sys.path:
            sys.path.insert(0, str(REPO))
        from darkforest.host.canvas import CanvasAPI
    except BaseException:
        fail("canvas")
    try:
        api = CanvasAPI.from_env()
    except BaseException:
        fail("canvas")
    # HTTPS origin, or loopback HTTP (the CanvasAPI constructor already
    # enforces https-or-loopback; re-assert the closed choice here).
    import http.client
    import ipaddress
    if api.connection_type is not http.client.HTTPSConnection:
        try:
            host = ipaddress.ip_address(api.hostname or "")
            loopback = host.is_loopback
        except ValueError:
            loopback = api.hostname == "localhost"
        if not loopback:
            fail("canvas")
    return api


def _fetch_conversation(api, cid):
    try:
        data = api.request("GET", "/api/conversations/" + cid)
    except BaseException:
        fail("canvas")
    if not isinstance(data, dict):
        fail("canvas")
    return data


def _validate_conversation(data, cid, root_id, workspace, statuses):
    if data.get("id") != cid:
        fail("canvas")
    tags = data.get("tags")
    if not isinstance(tags, dict) or tags.get("forestroot") != root_id:
        fail("canvas")
    box = data.get("workspace")
    if not isinstance(box, dict) or box.get("working_dir") != workspace:
        fail("canvas")
    if not aware_iso(data.get("created_at")):
        fail("canvas")
    # Known real status mapped via the feed's closed STATUS_TABLE — never guessed.
    status = data.get("execution_status")
    if not isinstance(status, str) or status not in statuses:
        fail("canvas")
    # Archive flag is OPTIONAL (per darkforest/observers/observe.py and the
    # feed): missing means false; a present value must be exactly
    # "true"/"false" or it fails closed.
    archived = tags.get("archived", "false")
    if archived not in ("true", "false"):
        fail("canvas")
    # Explanation runs are rejected in the bounded sample (never mirrored).
    explanation = tags.get("forestexplanation")
    if explanation is not None and explanation not in ("true", "false"):
        fail("canvas")
    if explanation == "true":
        fail("source-scope")
    parent = data.get("parent_conversation_id")
    if parent is not None:
        parent = canon_id(parent)
        if parent is None:
            fail("canvas")
    # NO coercion: sub_conversation_ids must be a present list; empty
    # strings, non-canonical ids, self- and duplicate references all fail closed.
    raw_children = data.get("sub_conversation_ids")
    if not isinstance(raw_children, list):
        fail("canvas")
    children = []
    for item in raw_children:
        child = canon_id(item)
        if child is None or child == cid or child in children:
            fail("canvas")
        children.append(child)
    return {"id": cid, "parent": parent, "archived": archived == "true",
            "created_at": data["created_at"], "execution_status": status,
            "children": children}


def fetch_source(root_id, tip_id, workspace):
    api = _canvas_api()
    try:
        if str(REPO) not in sys.path:
            sys.path.insert(0, str(REPO))
        from tools.m8.feed import STATUS_TABLE
    except BaseException:
        fail("feed-api")
    statuses = frozenset(STATUS_TABLE)
    fetched = {}

    def get(cid):
        record = _validate_conversation(_fetch_conversation(api, cid), cid,
                                        root_id, workspace, statuses)
        fetched[cid] = record
        return record

    # TIP -> parent chain -> ROOT, bounded, cycle-safe.
    current, steps, seen = tip_id, 0, set()
    while True:
        if current not in fetched:
            get(current)
        if current == root_id:
            if fetched[root_id]["parent"] is not None:
                fail("source-scope")  # the ROOT itself must have no parent
            break
        if current in seen or steps >= CHAIN_MAX:
            fail("source-scope")
        seen.add(current)
        parent = fetched[current]["parent"]
        if parent is None:
            fail("source-scope")  # chain ended before ROOT
        current = parent
        steps += 1

    # Direct tip children, bounded; reciprocity validated on fetch.
    tip_children = fetched[tip_id]["children"]
    if len(tip_children) > CHILDREN_MAX:
        fail("source-scope")
    for child in tip_children:
        if child in fetched:
            if fetched[child]["parent"] != tip_id:
                fail("source-scope")
            continue
        record = get(child)
        if record["parent"] != tip_id:
            fail("source-scope")

    # Reciprocity across the whole fetched set.
    for cid, record in fetched.items():
        parent = record["parent"]
        if parent is not None and parent in fetched:
            if cid not in fetched[parent]["children"]:
                fail("source-scope")
        for child in record["children"]:
            if child in fetched and fetched[child]["parent"] != cid:
                fail("source-scope")

    if len(fetched) > FEED_CONV_MAX:
        fail("source-scope")
    return root_id, fetched


# --- feed (tools/m8/feed/mirror.py delivered API) -------------------------------------------

def make_fetcher(root_id, records, workspace):
    """fetch(cid) for Mirror.poll: answers ONLY authorized ids with a
    sanitized metadata dict; every provided sub_conversation_ids list is
    DELIBERATELY restricted to the authorized id set before the feed."""
    allowed = set(records)

    def fetch(cid):
        if not isinstance(cid, str) or cid not in allowed:
            fail("source-scope")  # asked outside the authorization
        record = records[cid]
        if record["parent"] is not None and record["parent"] not in allowed:
            fail("source-scope")
        tags = {"forestroot": root_id,
                "archived": "true" if record["archived"] else "false"}
        return {"id": cid,
                "parent_conversation_id": record["parent"],
                "tags": tags,
                "workspace": {"kind": "LocalWorkspace", "working_dir": workspace},
                "created_at": record["created_at"],
                "execution_status": record["execution_status"],
                "sub_conversation_ids": [c for c in record["children"] if c in allowed]}

    return fetch


def run_feed(root_id, records, workspace):
    try:
        if str(REPO) not in sys.path:
            sys.path.insert(0, str(REPO))
        from tools.m8.feed import Mirror
    except BaseException:
        fail("feed-api")
    fetcher = make_fetcher(root_id, records, workspace)
    collected = []

    def send(batch):
        if not isinstance(batch, list) or any(not isinstance(item, dict)
                                              for item in batch):
            fail("feed-run")
        for item in batch:
            if (set(item) != {"id", "node", "t", "kind", "data"}
                    or not isinstance(item.get("data"), dict)
                    or not isinstance(item.get("node"), str)
                    or not isinstance(item.get("kind"), str)
                    or isinstance(item.get("t"), bool)
                    or not isinstance(item.get("t"), (int, float))):
                fail("feed-run")
        ids = [item["id"] for item in batch]
        if len(set(ids)) != len(ids):
            fail("feed-run")  # a single batch must already be deduped
        collected.extend(batch)
        return 204

    try:
        mirror = Mirror(":memory:", root_id, workspace)
        try:
            report = mirror.poll(fetcher)
            if not isinstance(report, dict) or report.get("complete") is not True:
                fail("feed-incomplete")
            sent = mirror.drain(send)
            if not isinstance(sent, int) or isinstance(sent, bool) or sent != len(collected):
                fail("feed-run")
            if not collected:
                fail("feed-empty")
            if len(collected) > FEED_EVENT_MAX:
                fail("feed-run")
            if len({item["id"] for item in collected}) != len(collected):
                fail("feed-run")  # drained events must be deduped overall
            # Identical repeat poll: MUST yield zero events (dedupe proof).
            repeat = mirror.poll(fetcher)
            if not isinstance(repeat, dict) or repeat.get("complete") is not True:
                fail("feed-incomplete")
            before = len(collected)
            mirror.drain(send)
            if len(collected) != before:
                fail("feed-replay")
        finally:
            mirror.close()
    except AuditError:
        raise
    except BaseException:
        fail("feed-run")
    return collected


# --- independent visible expectation (archived ancestors excluded) --------------------------

def expected_tree(root_id, records):
    def hidden(cid, guard):
        record = records[cid]
        if record["archived"] or cid in guard:
            return True
        parent = record["parent"]
        if parent is None:
            return False
        if parent not in records:
            fail("expected")  # parent outside the authorized set: never guess
        return hidden(parent, guard | {cid})

    def depth(cid, guard):
        if cid in guard:
            fail("expected")
        parent = records[cid]["parent"]
        if parent is None:
            return 0
        if parent not in records:
            fail("expected")
        return depth(parent, guard | {cid}) + 1

    visible = {}
    for cid in records:
        if cid == root_id and records[cid]["parent"] is not None:
            fail("expected")
        if not hidden(cid, frozenset()):
            visible[cid] = records[cid]
    if not visible:
        fail("expected")
    expected = []
    max_depth = 0
    for cid in sorted(visible):
        parent = visible[cid]["parent"]
        if parent is not None and parent not in visible:
            fail("expected")  # visibility is monotone; this can never hold
        expected.append({"id": cid, "parent": parent})
        max_depth = max(max_depth, depth(cid, frozenset()))
    return expected, max_depth


# --- Java children ----------------------------------------------------------------------------

def _launch(java, entries, class_name, payload, env):
    try:
        return subprocess.run(
            [java, "-cp", os.pathsep.join(entries), class_name],
            input=payload, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            env=env, cwd=str(REPO))  # foreground; NO timeout wrappers
    except OSError:
        fail("child-launch")


def _child_stage_label(proc, closed_stages, prefix):
    """Parse ONLY the child's stdout as {"stage": <literal>}; map a closed
    literal to the fixed driver label <prefix>-<stage>. Raw output is never
    emitted."""
    try:
        data = json.loads(proc.stdout.decode("utf-8", "strict"))
    except (ValueError, UnicodeDecodeError):
        return prefix + "-rc"
    if (isinstance(data, dict) and set(data) == {"stage"}
            and isinstance(data["stage"], str)
            and data["stage"] in closed_stages):
        return prefix + "-" + data["stage"]
    return prefix + "-rc"


def run_audit_child(java, entries, env, mode, workspace, events, expected, max_depth):
    edges = sum(1 for item in expected if item["parent"] is not None)
    payload = json.dumps({"mode": mode, "workspace": workspace,
                          "events": events, "expected": expected}).encode("utf-8")
    proc = _launch(java, entries, AUDIT_CLASS, payload, env)
    if proc.returncode != 0:
        fail(_child_stage_label(proc, AUDIT_CHILD_STAGES, "child"))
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
    if counts["nodes"] != len(expected) or counts["edges"] != edges:
        fail("child-counts")
    if counts["links"] != counts["nodes"]:
        fail("child-counts")  # links == all visible nodes INCLUDING the ROOT
    if counts["maxDepth"] != max_depth:
        fail("child-counts")  # EXACT expected visible depth (ROOT = 0)
    if counts["denied"] < 7:
        fail("child-counts")  # J4: all 7 closed denial observations required
    return counts


def run_browser_child(java, entries, env, mode, workspace, events, expected):
    """FIXTURE MODE ONLY: same stdin payload and env; pinned J3 success
    schema {"checks":12} ONLY (J7). No browser node/link/depth metrics are
    compared here (they belong to M8Audit alone). No fallback, no skip."""
    if not any(_entry_has_class(Path(entry), BROWSER_CLASS_FILES)
               for entry in entries):
        fail("browser")
    payload = json.dumps({"mode": mode, "workspace": workspace,
                          "events": events, "expected": expected}).encode("utf-8")
    proc = _launch(java, entries, BROWSER_CLASS, payload, env)
    if proc.returncode != 0:
        fail(_child_stage_label(proc, BROWSER_CHILD_STAGES, "browser"))
    try:
        result = json.loads(proc.stdout.decode("utf-8", "strict"))
    except (ValueError, UnicodeDecodeError):
        fail("browser")
    if (not isinstance(result, dict) or set(result) != {"checks"}
            or isinstance(result["checks"], bool)
            or result["checks"] != BROWSER_CHECKS):
        fail("browser")
    return {"checks": BROWSER_CHECKS}


# --- evidence emission (closed vocabulary only) ---------------------------------------------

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
        if len(argv) != 3 or argv[2] not in ("fixture", "source"):
            fail("usage")
        mode = argv[2]
        check_mode_env(mode)
        evid_dir = check_evid(argv[1], mode)
        check_workspace()
        check_guard_fd9()
        check_pg_fixture_present()
        check_pg_env()
        root_id, tip_id = authorize_mode(mode)
        feed_tests = None
        isolation = None
        if mode == "fixture":
            workspace = FIXTURE_WORKSPACE
            root_id, records = build_fixture()
        else:
            workspace = str(REPO)
            root_id, records = fetch_source(root_id, tip_id, workspace)
        # Independent visible expectation (computed before the feed; pure).
        expected, max_depth = expected_tree(root_id, records)
        if mode == "fixture":
            # Malformed-fixture gate: >= 12 visible nodes, visible depth
            # >= 5, and an archived subtree must exist; else fail closed.
            if len(expected) < 12 or max_depth < 5:
                fail("expected")
            if not any(records[cid]["archived"] for cid in records):
                fail("expected")
            feed_tests = run_feed_tests()
            isolation = run_isolation_check()
        entries = load_classpath()
        java = check_java()
        env = child_environment()
        events = run_feed(root_id, records, workspace)
        counts = run_audit_child(java, entries, env, mode, workspace, events,
                                 expected, max_depth)
        browser_counts = None
        if mode == "fixture":
            browser_counts = run_browser_child(java, entries, env, mode,
                                               workspace, events, expected)
        summary = {
            "milestone": "M8-LIVE-READ-ONLY-FOREST",
            "lane": "J",
            "mode": mode,
            "synthetic": mode == "fixture",
            "acceptance": False,
            "ok": True,
            "counts": counts,
            "expected": {"nodes": len(expected),
                         "edges": sum(1 for item in expected
                                      if item["parent"] is not None),
                         "maxDepth": max_depth},
        }
        if feed_tests is not None:
            summary["feed_tests"] = feed_tests
        if isolation is not None:
            summary["isolation"] = isolation
        if browser_counts is not None:
            summary["browser"] = browser_counts
        try:
            write_audit(evid_dir, summary)
        except OSError:
            fail("summary")
        print(json.dumps(summary, sort_keys=True))
        return 0
    except AuditError as exc:
        failure = {"milestone": "M8-LIVE-READ-ONLY-FOREST", "lane": "J",
                   "stage": exc.stage, "acceptance": False}
        failure.update(exc.extra)  # pre-sanitized closed data only
        if evid_dir is not None:
            try:
                write_audit(evid_dir, failure)
            except OSError:
                pass
        print("m8-audit: " + exc.stage, file=sys.stderr)
        return 2 if exc.stage == "usage" else 1
    except BaseException:
        if evid_dir is not None:
            try:
                write_audit(evid_dir, {"milestone": "M8-LIVE-READ-ONLY-FOREST",
                                       "lane": "J", "stage": "internal",
                                       "acceptance": False})
            except OSError:
                pass
        print("m8-audit: internal", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
