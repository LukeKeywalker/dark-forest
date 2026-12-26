"""Build the canonical `ingest_*` rows (V8 tables) directly from the validated legacy state.

Target shapes (V8 migration + `wire/.../ingest/ProducerJson.scala` canonical encoding):

  ingest_events (forest_id, event_id, node_id, source_time, kind, payload)
      payload = canonical ProducerJson.encodeEvent JSON — {data, id, kind, node, t[,
      source_ref][, transcript]} with sorted keys. source_ref comes from the legacy
      `event_sources.ref` and transcript from `transcript_failures.evidence` (LATE source
      evidence attaches here; the legacy reducer already merged replay data in place, so
      one committed row per event id == dedup).
  ingest_nodes (forest_id, node_id, parent_id, record)
      record = canonical ProducerJson.encodeNode JSON — {born, fields:{key:{clock,t,value}}};
      parent_id is the record's Parent clock target (denormalized, as V8 specifies).
  ingest_managed (forest_id, conversation_id, action, changed, event_id)
      conversation_id is the BARE uuid (V8 contract; the reducer's node.drop(7) key).
  ingest_meta (forest_id, source_revision)
      from legacy source_revision.version.

Event IDs, full-precision source clocks and the committed winning field clocks are copied
VERBATIM (never recomputed): the legacy reducer already decided them; the importer must
not re-decide history.
"""

import json

import canonical
from errors import ImporterError
from vocab import (
    AMOUNT_FIELDS, CANVAS_PREFIX, CANONICAL_UUID_RE, FIELD_KEY_WIRE, METADATA_FIELDS,
    NODE_ID_RE,
)


def _field_value_encoded(key: str, value):
    """Encode one legacy field value as the canonical {kind,value} object (sorted pairs)."""
    if key == "parent":
        return canonical.dumps_sorted_pairs([("kind", '"node"'), ("value", _str(value))])
    if key == "archived" or key == "_turn":
        return canonical.dumps_sorted_pairs([("kind", '"flag"'), ("value", "true" if value else "false")])
    if key == "_failed":
        if value is True:
            return canonical.dumps_sorted_pairs([("kind", '"flag"'), ("value", "true")])
        # Text("failed") — the copied failed-state clock.
        return canonical.dumps_sorted_pairs([("kind", '"text"'), ("value", _str(value))])
    if key in AMOUNT_FIELDS:
        return canonical.dumps_sorted_pairs(
            [("kind", '"amount"'), ("value", canonical.num(value))])
    # text fields (state/activity/profile/assignment/metadata/conversation).
    return canonical.dumps_sorted_pairs([("kind", '"text"'), ("value", _str(value))])


def _str(s: str) -> str:
    return canonical._esc(s)


def encode_clock(key: str, clock) -> str:
    """One {clock,t,value} object (sorted keys); clock = [t, clockKey, value]."""
    t_enc = canonical.num(clock[0])
    value_enc = _field_value_encoded(key, clock[2])
    return canonical.dumps_sorted_pairs([
        ("clock", _str(clock[1])),
        ("t", t_enc),
        ("value", value_enc),
    ])


def encode_node_record(born, fields: dict) -> str:
    """Canonical encodeNode: {born, fields:{key:{clock,t,value}}} (sorted keys throughout).

    Round-trips through wire ProducerJson.decodeNode (the durable reloadability contract):
    exactly the keys born/fields; each field exactly clock/t/value; the value kind matches
    the field-key contract (validated upstream in legacy_source).
    """
    field_pairs = [(FIELD_KEY_WIRE[key], encode_clock(key, clock))
                   for key, clock in fields.items()]
    fields_obj = canonical.dumps_sorted_pairs(field_pairs)
    return canonical.dumps_sorted_pairs([
        ("born", canonical.num(born)),
        ("fields", fields_obj),
    ])


def parent_of(fields: dict):
    """The record's Parent clock target (NodeRef), or None."""
    clock = fields.get("parent")
    if clock is None:
        return None
    value = clock[2]
    if not isinstance(value, str) or not NODE_ID_RE.fullmatch(value):
        raise ImporterError("node-invalid", "parent value is not a node id")
    return value


# ------------------------------------------------------------------ event payloads

def _encode_data(kind: str, d: dict) -> str:
    """Canonical encodeData for the stored (legacy) shape. Per-kind exact shapes mirror
    ProducerJson.encodeData; labels are appended for the label-bearing kinds only."""
    if kind == "step":
        pairs = [("step", _str(d["step"]))]
        pairs += _label_pairs(d)
        return canonical.dumps_sorted_pairs(pairs)
    if kind == "wait timing":
        pairs = [("call", _str(d["call"])), ("related", _str(d["related"])),
                 ("start", "true" if d["start"] else "false")]
        if "timeout_ms" in d:
            pairs.append(("timeout_ms", canonical.num(d["timeout_ms"])))
        return canonical.dumps_sorted_pairs(pairs)
    if kind == "coordination":
        return canonical.dumps_sorted_pairs([
            ("operation", _str(d["operation"])),
            ("phase", _str(d["phase"])),
            ("target", _str(d["target"])),
        ])
    if kind == "tool diagnostic":
        pairs = [("tool_event_id", _str(d["tool_event_id"])), ("tool_name", _str(d["tool_name"]))]
        if "tool_reason" in d:
            pairs.append(("tool_reason", _str(d["tool_reason"])))
        if "exit_code" in d:
            pairs.append(("exit_code", canonical.num(d["exit_code"])))
        return canonical.dumps_sorted_pairs(pairs)
    if kind == "diagnostic":
        if set(d) == {"failure_reason"}:
            return canonical.dumps_sorted_pairs([("failure_reason", _str(d["failure_reason"]))])
        pairs = [("failure_code", _str(d["failure_code"])),
                 ("failure_reason", _str(d["failure_reason"])),
                 ("outcome_id", _str(d["outcome_id"]))]
        if "reset_at" in d:
            pairs.append(("reset_at", canonical.num(d["reset_at"])))
        return canonical.dumps_sorted_pairs(pairs)
    # Fields kinds (create/turn/outcome/activity/heartbeat/usage/tool error/link/metadata).
    pairs = []
    if "parent" in d:
        pairs.append(("parent", _str(d["parent"])))
    if "conversation" in d:
        pairs.append(("conversation", _str(d["conversation"])))
    if "archived" in d:
        pairs.append(("archived", "true" if d["archived"] else "false"))
    for key in ("state", "activity", "profile", "assignment"):
        if key in d:
            pairs.append((key, _str(d[key])))
    for key in ("input", "output", "used", "capacity", "progress", "contact",
                "read_seconds", "tokens_per_second"):
        if key in d:
            pairs.append((key, canonical.num(d[key])))
    for key in sorted(METADATA_FIELDS):
        if key in d:
            pairs.append((key, _str(d[key])))
    pairs += _label_pairs(d)
    return canonical.dumps_sorted_pairs(pairs)


def _label_pairs(d: dict):
    pairs = []
    if "activity_summary" in d:
        pairs.append(("activity_summary", _str(d["activity_summary"])))
    if "tool_label" in d:
        pairs.append(("tool_label", _str(d["tool_label"])))
    return pairs


def _encode_source_ref(ref: dict) -> str:
    """Canonical encodeSource (canvas branch or call branch; sorted keys)."""
    if "conversation_id" in ref:
        pairs = [("event_id", _str(ref["event_id"]))]
        for key in ("input_event_id", "output_event_id", "call_key", "conversation_id"):
            if key in ref:
                pairs.append((key, _str(ref[key])))
        return canonical.dumps_sorted_pairs(pairs)
    pairs = [("call_key", _str(ref["call_key"])), ("scope", _str(ref["scope"]))]
    if "helper_key" in ref:
        pairs.append(("helper_key", _str(ref["helper_key"])))
    return canonical.dumps_sorted_pairs(pairs)


def _encode_transcript(t: dict) -> str:
    findings = "[" + ",".join(
        "[" + _str(label) + "," + _str(where) + "]" for label, where in t["findings"]) + "]"
    return canonical.dumps_sorted_pairs([
        ("call_key", _str(t["call_key"])),
        ("findings", findings),
        ("input", _str(t["input"])),
        ("is_command", "true" if t["is_command"] else "false"),
        ("output", _str(t["output"])),
        ("tool", _str(t["tool"])),
    ])


def build_ingest_rows(forest_id: str, legacy: dict) -> dict:
    """Return the full ingest-table row sets (lists of tuples, deterministically ordered).

    ingest_events is ordered by event_id; ingest_nodes by node_id; ingest_managed by
    conversation_id — the canonical deterministic order for replay equality.
    """
    event_rows = []
    for e in sorted(legacy["events"], key=lambda e: e["id"]):
        d = json.loads(e["data"]) if isinstance(e["data"], str) else e["data"]
        data_enc = _encode_data(e["kind"], d)
        pairs = [
            ("data", data_enc),
            ("id", _str(e["id"])),
            ("kind", _str(e["kind"])),
            ("node", _str(e["node"])),
            ("t", canonical.num(e["t"])),
        ]
        if e["id"] in legacy["sources"]:
            pairs.append(("source_ref", _encode_source_ref(legacy["sources"][e["id"]])))
        if e["id"] in legacy["transcripts"]:
            pairs.append(("transcript", _encode_transcript(legacy["transcripts"][e["id"]])))
        payload = canonical.dumps_sorted_pairs(pairs)
        event_rows.append((forest_id, e["id"], e["node"], e["t"], e["kind"], payload))

    node_rows = []
    for n in sorted(legacy["nodes"], key=lambda n: n["node"]):
        record = encode_node_record(n["born"], n["fields"])
        node_rows.append((forest_id, n["node"], parent_of(n["fields"]), record))

    managed_rows = [
        (forest_id, m["conversation"], m["action"], m["changed"], m["event_id"])
        for m in sorted(legacy["managed"], key=lambda m: m["conversation"])
    ]

    meta_rows = [(forest_id, legacy["source_revision"])]
    # The committed ARRIVAL order (SQLite rowid), independent of t/id — durable in
    # m5_rehearsal.legacy_order (no source event loss; C verifies directly via CLI).
    order_rows = [
        (forest_id, e["id"], e["legacy_rowid"])
        for e in sorted(legacy["events"], key=lambda e: e["legacy_rowid"])
    ]
    return {
        "ingest_events": event_rows,
        "ingest_nodes": node_rows,
        "ingest_managed": managed_rows,
        "ingest_meta": meta_rows,
        "legacy_order": order_rows,
    }


def canvas_uuid(node_id: str):
    """The canonical creation UUID of a `canvas:<uuid>` node id, or None (fail-closed:
    non-canonical canvas ids are stored but never materialized)."""
    if not node_id.startswith(CANVAS_PREFIX):
        return None
    uuid = node_id[len(CANVAS_PREFIX):]
    return uuid if CANONICAL_UUID_RE.fullmatch(uuid) else None
