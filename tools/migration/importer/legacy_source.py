"""Read-only extraction and validation of the legacy SQLite backup.

The importer reads ONLY `RUN_DIR/backup.sqlite` (produced by the sibling fixture
`tools/migration/legacy/fixture.py` per `tools/migration/legacy.md` — the REAL legacy
schema through the reducer with committed WAL data). It NEVER reads `oracle.json` and
NEVER opens any other database. The backup is opened with a read-only SQLite URI, an
integrity check is run first, and every row is validated against the closed producer
vocabularies (a faithful port of `darkforest/web/ingestion.py::validate`,
`darkforest/events/source.py` and the reducer's node/managed invariants). ANY row the
new schema cannot represent fails the whole import (fail closed).
"""

import json
import math
import os
import re
import sqlite3
from urllib.parse import quote

from errors import ImporterError
from vocab import (
    AMOUNT_FIELDS, BARE_FAILURE_REASONS, CALL_SCOPES, COORD_OPERATIONS, COORD_PHASES,
    COORD_TARGET_RE, DATA_FIELD_KEYS, DIGEST_RE, EVENT_KINDS, FAILURE_CODES,
    FIELD_KEY_WIRE, FIELD_VALUE_KIND, LABEL_KEYS, LEGACY_LABEL_STRIP_KINDS,
    MAX_BACKUP_BYTES, MAX_CLOCK_KEY_CP, MAX_EVENT_ID_CP, MAX_EVENTS, MAX_LABEL_LEN,
    MAX_MANAGED, MAX_METADATA_LEN, MAX_NODES, MAX_PROFILE_ASSIGNMENT_LEN,
    MAX_TRANSCRIPT_FINDINGS, MAX_TRANSCRIPT_INPUT, MAX_TRANSCRIPT_OUTPUT,
    MAX_TRANSCRIPT_TOOL, METADATA_FIELDS, NODE_ID_RE, RUN_ACTIVITIES, RUN_STATES,
    SOURCE_ID_RE, STEP_KINDS, TOOL_NAMES, TOOL_REASONS, TRANSCRIPT_LABEL_RE,
    TRANSCRIPT_WHERES,
)

# The REAL legacy schema (darkforest/web/database.py + history_explanations.SCHEMA).
# Required table -> required columns (extra columns are a schema drift = fail closed).
LEGACY_SCHEMA = {
    "events": {"id", "node", "t", "kind", "data"},
    "nodes": {"node", "born", "fields"},
    "managed": {"conversation", "action", "changed", "event_id"},
    "source_revision": {"id", "version"},
    "event_sources": {"event", "conversation", "call_key", "helper_key", "scope", "ref", "t"},
    "transcript_failures": {"event", "node", "call_key", "evidence"},
    "explanations": {"event", "node", "conversation", "ref", "run", "status", "report",
                     "warning_count", "created", "next_check", "revision"},
}


def _cp_len(s: str) -> int:
    return len(s)  # Python len counts code points (parity with the producer validator).


def open_backup(path: str) -> sqlite3.Connection:
    """Open the backup READ-ONLY after bounded pre-checks. Never writes, never recovers."""
    if not os.path.exists(path):
        raise ImporterError("source-missing", "backup.sqlite path does not exist")
    if os.path.islink(path):
        raise ImporterError("source-symlink", "backup path is a symlink; refusing to follow")
    if not os.path.isfile(path):
        raise ImporterError("source-not-regular", "backup path is not a regular file")
    size = os.path.getsize(path)
    if size > MAX_BACKUP_BYTES:
        raise ImporterError("source-too-large", "backup exceeds the bounded size cap")
    uri = "file:{}?mode=ro".format(quote(os.path.abspath(path)))
    try:
        db = sqlite3.connect(uri, uri=True)
    except sqlite3.Error as exc:
        raise ImporterError("source-missing", "cannot open backup read-only") from exc
    try:
        row = db.execute("PRAGMA integrity_check").fetchone()
        if row[0] != "ok":
            raise ImporterError("source-integrity", "backup integrity_check failed")
    except Exception:
        db.close()
        raise
    return db


def check_schema(db: sqlite3.Connection) -> None:
    tables = {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    for table, columns in LEGACY_SCHEMA.items():
        if table not in tables:
            raise ImporterError("source-schema", "missing legacy table: " + table)
        actual = {r[1] for r in db.execute("PRAGMA table_info({})".format(table))}
        if actual != columns:
            raise ImporterError("source-schema", "column drift in legacy table: " + table)


# ------------------------------------------------------------------ event validation
# Faithful structural port of darkforest/web/ingestion.py::validate (the closed shapes and
# bounds only; the live module is NEVER imported or executed by this tool).

def _validate_source_ref(ref, node: str) -> None:
    if not isinstance(ref, dict):
        raise ImporterError("event-invalid", "source_ref is not an object")
    if "conversation_id" in ref:
        cid = ref["conversation_id"]
        if (not isinstance(cid, str)
                or not re.fullmatch(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", cid or "")
                or (node.startswith("canvas:") and node != "canvas:" + cid)
                or not {"event_id"} <= set(ref) <= {"conversation_id", "event_id",
                                                    "input_event_id", "output_event_id", "call_key"}):
            raise ImporterError("event-invalid", "invalid Canvas source")
        for key in set(ref) - {"conversation_id", "call_key"}:
            if not isinstance(ref[key], str) or not SOURCE_ID_RE.fullmatch(ref[key]):
                raise ImporterError("event-invalid", "invalid source event id")
    else:
        if (set(ref) not in ({"scope", "call_key"}, {"scope", "call_key", "helper_key"})
                or ref["scope"] not in CALL_SCOPES
                or node.startswith("canvas:")):
            raise ImporterError("event-invalid", "invalid call source")
    for key in set(ref) & {"call_key", "helper_key"}:
        if not isinstance(ref[key], str) or not DIGEST_RE.fullmatch(ref[key]):
            raise ImporterError("event-invalid", "invalid call key")


def _validate_transcript(data, node: str, kind: str) -> None:
    if (kind != "tool error" or not node.startswith(("session:", "agent:"))
            or not isinstance(data, dict)
            or set(data) != {"call_key", "tool", "input", "output", "findings", "is_command"}
            or not isinstance(data["call_key"], str) or not DIGEST_RE.fullmatch(data["call_key"])
            or any(not isinstance(data[k], str) or len(data[k]) > limit
                   for k, limit in (("input", MAX_TRANSCRIPT_INPUT),
                                    ("output", MAX_TRANSCRIPT_OUTPUT),
                                    ("tool", MAX_TRANSCRIPT_TOOL)))
            or type(data["is_command"]) is not bool
            or not isinstance(data["findings"], list)
            or len(data["findings"]) > MAX_TRANSCRIPT_FINDINGS
            or any(not isinstance(pair, list) or len(pair) != 2
                   or not isinstance(pair[0], str) or not TRANSCRIPT_LABEL_RE.fullmatch(pair[0])
                   or pair[1] not in TRANSCRIPT_WHERES
                   for pair in data["findings"])):
        raise ImporterError("event-invalid", "invalid transcript evidence")


def _validate_fields_data(d, kind: str, node: str) -> None:
    """The common fields branch (create/turn/outcome/activity/heartbeat/usage/tool error/
    link/metadata) + the label-bearing kinds. Port of ingestion.py's generic branch."""
    if not isinstance(d, dict) or not set(d) <= (DATA_FIELD_KEYS | LABEL_KEYS):
        raise ImporterError("event-invalid", "unknown event data field")
    for k, v in d.items():
        if k in LABEL_KEYS:
            if kind not in LEGACY_LABEL_STRIP_KINDS:
                raise ImporterError("event-invalid", "history label on a non-label kind")
            if not isinstance(v, str) or not 0 < len(v) <= 240:
                raise ImporterError("event-invalid", "invalid history label")
        elif k == "parent":
            if not isinstance(v, str) or not NODE_ID_RE.fullmatch(v) or v == node:
                raise ImporterError("event-invalid", "invalid parent field")
        elif k == "conversation":
            if not (node.startswith("canvas:") and isinstance(v, str)
                    and node == "canvas:" + v):
                raise ImporterError("event-invalid", "invalid conversation field")
        elif k == "archived":
            if kind != "metadata" or not node.startswith("canvas:") or type(v) is not bool:
                raise ImporterError("event-invalid", "invalid archived field")
        elif k in METADATA_FIELDS:
            if not isinstance(v, str) or not 0 < len(v) <= MAX_METADATA_LEN:
                raise ImporterError("event-invalid", "invalid metadata field")
        elif k in ("assignment", "profile"):
            if not isinstance(v, str) or len(v) > MAX_PROFILE_ASSIGNMENT_LEN:
                raise ImporterError("event-invalid", "invalid profile/assignment field")
        elif k == "state":
            if v not in RUN_STATES:
                raise ImporterError("event-invalid", "unknown run state")
        elif k == "activity":
            if v not in RUN_ACTIVITIES:
                raise ImporterError("event-invalid", "unknown run activity")
        elif k in AMOUNT_FIELDS:
            if not isinstance(v, (int, float)) or isinstance(v, bool) \
                    or not math.isfinite(v) or v < 0:
                raise ImporterError("event-invalid", "invalid numeric field")


def validate_event(e: dict) -> None:
    """Full structural validation of ONE legacy events row (dict with the legacy columns
    plus the captured `legacy_rowid`)."""
    keys = {"legacy_rowid", "id", "node", "t", "kind", "data"}
    if set(e) != keys:
        raise ImporterError("event-invalid", "event column set drift")
    eid, node, t, kind, raw = e["id"], e["node"], e["t"], e["kind"], e["data"]
    if not isinstance(eid, str) or not 1 <= _cp_len(eid) <= MAX_EVENT_ID_CP:
        raise ImporterError("event-invalid", "event id bounds")
    if not isinstance(node, str) or not NODE_ID_RE.fullmatch(node):
        raise ImporterError("event-invalid", "event node shape")
    if not isinstance(t, (int, float)) or isinstance(t, bool) \
            or not math.isfinite(t) or t <= 0:
        raise ImporterError("event-invalid", "event time bounds")
    if kind not in EVENT_KINDS:
        raise ImporterError("event-invalid", "unknown event kind")
    try:
        d = json.loads(raw) if isinstance(raw, str) else raw
    except (ValueError, TypeError):
        raise ImporterError("event-invalid", "event data is not JSON") from None
    if isinstance(d, dict) and kind in LEGACY_LABEL_STRIP_KINDS:
        for field in LABEL_KEYS:
            if field in d and (not isinstance(d[field], str) or not 0 < len(d[field]) <= MAX_LABEL_LEN):
                raise ImporterError("event-invalid", "invalid history label")
    if kind == "step":
        if (not isinstance(d, dict) or set(d) - LABEL_KEYS != {"step"}
                or d["step"] not in STEP_KINDS):
            raise ImporterError("event-invalid", "invalid step shape")
        return
    if kind == "wait timing":
        if (not isinstance(d, dict)
                or set(d) - {"timeout_ms"} not in ({"call", "related", "start"},
                                                   {"call", "related", "start", "timeout_ms"})
                or type(d.get("start")) is not bool
                or any(not isinstance(d.get(k), str) or not DIGEST_RE.fullmatch(d.get(k, ""))
                       for k in ("call", "related"))
                or ("timeout_ms" in d and (not d["start"] or type(d["timeout_ms"]) is not int
                                           or not 0 <= d["timeout_ms"] <= 2 ** 53 - 1))):
            raise ImporterError("event-invalid", "invalid wait timing shape")
        return
    if kind == "coordination":
        if (not isinstance(d, dict) or set(d) != {"operation", "target", "phase"}
                or d["operation"] not in COORD_OPERATIONS
                or d["phase"] not in COORD_PHASES
                or not isinstance(d["target"], str)
                or not COORD_TARGET_RE.fullmatch(d["target"])):
            raise ImporterError("event-invalid", "invalid coordination shape")
        return
    if kind == "tool diagnostic":
        if (not isinstance(d, dict) or not {"tool_event_id", "tool_name"} <= set(d)
                or not set(d) <= {"tool_event_id", "tool_name", "tool_reason", "exit_code"}
                or not isinstance(d["tool_event_id"], str)
                or not DIGEST_RE.fullmatch(d["tool_event_id"])
                or not isinstance(d["tool_name"], str) or d["tool_name"] not in TOOL_NAMES):
            raise ImporterError("event-invalid", "invalid tool diagnostic shape")
        if "tool_reason" in d and (not isinstance(d["tool_reason"], str)
                                   or d["tool_reason"] not in TOOL_REASONS):
            raise ImporterError("event-invalid", "unknown tool reason")
        if "exit_code" in d and (type(d["exit_code"]) is not int
                                 or not -255 <= d["exit_code"] <= 255):
            raise ImporterError("event-invalid", "invalid exit code")
        return
    if kind == "diagnostic":
        if not isinstance(d, dict):
            raise ImporterError("event-invalid", "invalid diagnostic shape")
        if set(d) == {"failure_reason"}:
            if (not node.startswith(("canvas:", "session:"))
                    or not isinstance(d["failure_reason"], str)
                    or d["failure_reason"] not in BARE_FAILURE_REASONS):
                raise ImporterError("event-invalid", "invalid bare failure reason")
            return
        required = {"failure_code", "failure_reason", "outcome_id"}
        if (set(d) not in (required, required | {"reset_at"})
                or not isinstance(d["failure_code"], str) or d["failure_code"] not in FAILURE_CODES
                or d["failure_reason"] != FAILURE_CODES[d["failure_code"]]
                or not isinstance(d["outcome_id"], str)
                or not DIGEST_RE.fullmatch(d["outcome_id"])):
            raise ImporterError("event-invalid", "invalid diagnostic detail")
        if "reset_at" in d and (isinstance(d["reset_at"], bool)
                                or not isinstance(d["reset_at"], (int, float))
                                or not 0 < d["reset_at"] < 253402300800):
            raise ImporterError("event-invalid", "invalid reset_at")
        return
    _validate_fields_data(d, kind, node)


# ------------------------------------------------------------------ extraction

def _json_column(raw, table: str, column: str):
    try:
        return json.loads(raw) if isinstance(raw, str) else raw
    except (ValueError, TypeError):
        raise ImporterError("source-schema", "non-JSON {} {}.{}".format(table, column)) from None


def extract(db: sqlite3.Connection) -> dict:
    """Extract and validate every legacy row. Returns plain dicts/lists; bounded.

    The events extraction ALSO captures each row's SQLite `rowid` — the committed
    ARRIVAL order (independent of t/id): the reducer's INSERT order is durable through
    the backup and is preserved into `m5_rehearsal.legacy_order` (no source event loss,
    no re-ordering)."""
    events = []
    for row in db.execute("SELECT rowid, id, node, t, kind, data FROM events ORDER BY rowid"):
        legacy_rowid, eid, node, t, kind, raw = row
        if not isinstance(legacy_rowid, int) or legacy_rowid < 1:
            raise ImporterError("event-invalid", "event rowid out of range")
        e = {"legacy_rowid": legacy_rowid, "id": eid, "node": node, "t": t, "kind": kind,
             "data": raw}
        validate_event(e)
        events.append(e)
        if len(events) > MAX_EVENTS:
            raise ImporterError("row-limit-exceeded", "events exceed the bounded cap")

    nodes = []
    for row in db.execute("SELECT node, born, fields FROM nodes ORDER BY node"):
        node, born, raw_fields = row
        if not isinstance(node, str) or not NODE_ID_RE.fullmatch(node):
            raise ImporterError("node-invalid", "node id shape")
        if not isinstance(born, (int, float)) or isinstance(born, bool) \
                or not math.isfinite(born) or born <= 0:
            raise ImporterError("node-invalid", "node birth bounds")
        props = _json_column(raw_fields, "nodes", "fields")
        if not isinstance(props, dict):
            raise ImporterError("node-invalid", "node fields is not an object")
        for key, clock in props.items():
            _validate_field_clock(key, clock)
        nodes.append({"node": node, "born": born, "fields": props})
        if len(nodes) > MAX_NODES:
            raise ImporterError("row-limit-exceeded", "nodes exceed the bounded cap")

    managed = []
    for row in db.execute("SELECT conversation, action, changed, event_id FROM managed ORDER BY conversation"):
        cid, action, changed, event_id = row
        if not isinstance(cid, str) or not re.fullmatch(
                r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", cid):
            raise ImporterError("managed-invalid", "managed conversation is not a canonical uuid")
        if action not in ("archive", "active", "delete"):
            raise ImporterError("managed-invalid", "unknown managed action")
        if not isinstance(changed, (int, float)) or isinstance(changed, bool) \
                or not math.isfinite(changed) or changed <= 0:
            raise ImporterError("managed-invalid", "managed changed bounds")
        if event_id is not None and (not isinstance(event_id, str)
                                     or not 1 <= _cp_len(event_id) <= MAX_EVENT_ID_CP):
            raise ImporterError("managed-invalid", "managed event id bounds")
        managed.append({"conversation": cid, "action": action,
                        "changed": changed, "event_id": event_id})
        if len(managed) > MAX_MANAGED:
            raise ImporterError("row-limit-exceeded", "managed rows exceed the bounded cap")

    version_row = db.execute("SELECT version FROM source_revision WHERE id=1").fetchone()
    if version_row is None:
        raise ImporterError("meta-invalid", "source_revision id=1 row missing")
    version = version_row[0]
    if not isinstance(version, int) or version < 0:
        raise ImporterError("meta-invalid", "source_revision version bounds")

    sources = {}
    node_by_event = {e["id"]: e["node"] for e in events}
    kind_by_event = {e["id"]: e["kind"] for e in events}
    for row in db.execute("SELECT event, conversation, call_key, helper_key, scope, ref, t "
                          "FROM event_sources ORDER BY event"):
        event, conversation, call_key, helper_key, scope, raw_ref, t = row
        ref = _json_column(raw_ref, "event_sources", "ref")
        node = node_by_event.get(event)
        if node is None:
            # An orphan source row (event already purged) still must be representable.
            raise ImporterError("event-invalid", "event_sources row references a missing event")
        _validate_source_ref(ref, node)
        sources[event] = ref
    if len(sources) > len(events):
        raise ImporterError("event-invalid", "event_sources exceeds the event count")
    # Step events must carry a source_ref (ingestion.py step branch: "source_ref" not in e).
    for e in events:
        if e["kind"] == "step" and e["id"] not in sources:
            raise ImporterError("event-invalid", "step event without source_ref")

    transcripts = {}
    for row in db.execute("SELECT event, node, call_key, evidence FROM transcript_failures ORDER BY event"):
        event, node, call_key, raw_evidence = row
        evidence = _json_column(raw_evidence, "transcript_failures", "evidence")
        kind = kind_by_event.get(event)
        if kind is None:
            raise ImporterError("event-invalid", "transcript_failures row references a missing event")
        _validate_transcript(evidence, node, kind)
        transcripts[event] = evidence

    explanations = []
    for row in db.execute("SELECT event, node, conversation, run, status, created, next_check, "
                          "revision, warning_count FROM explanations ORDER BY event"):
        event, node, conversation, run, status, created, next_check, revision, warning_count = row
        if status not in ("pending", "ready", "failed"):
            raise ImporterError("source-schema", "unknown legacy explanation status")
        explanations.append({"event": event, "node": node, "conversation": conversation,
                             "run": run, "status": status, "created": created,
                             "next_check": next_check, "revision": revision,
                             "warning_count": warning_count})

    return {
        "events": events,
        "nodes": nodes,
        "managed": managed,
        "source_revision": version,
        "sources": sources,
        "transcripts": transcripts,
        "explanations": explanations,
    }


def _validate_field_clock(key: str, clock) -> None:
    """One legacy node field clock: [t, clockKey, value] within the 24-key vocabulary."""
    if key not in FIELD_KEY_WIRE:
        raise ImporterError("node-invalid", "unknown node field key")
    if (not isinstance(clock, list) or len(clock) != 3
            or not isinstance(clock[0], (int, float)) or isinstance(clock[0], bool)
            or not math.isfinite(clock[0]) or clock[0] <= 0
            or not isinstance(clock[1], str)
            or not 1 <= _cp_len(clock[1]) <= MAX_CLOCK_KEY_CP):
        raise ImporterError("node-invalid", "field clock bounds: " + key)
    value = clock[2]
    expected = FIELD_VALUE_KIND.get(key)
    if key == "_failed":
        ok = value is True or (isinstance(value, str) and value == "failed")
    elif expected == "node":
        ok = isinstance(value, str) and bool(NODE_ID_RE.fullmatch(value))
    elif expected == "text":
        ok = isinstance(value, str)
    elif expected == "flag":
        ok = type(value) is bool
    elif expected == "amount":
        ok = isinstance(value, (int, float)) and not isinstance(value, bool) \
            and math.isfinite(value) and value >= 0
    else:
        ok = False
    if not ok:
        raise ImporterError("node-invalid", "field value kind mismatch: " + key)
