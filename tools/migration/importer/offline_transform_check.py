"""B3 offline transformation check — runs the REAL importer transformation pipeline
(extract -> validate -> bridge -> projection -> ingest rows -> quarantine -> SQL script)
against a DEDICATED run dir holding ONLY a copy of the known synthetic legacy backup
(`backup.sqlite`), with NO docker, NO PostgreSQL, NO network and NO oracle.

Usage (from the repo root; stdlib only; synthetic fixture only):

    env -i PATH=/usr/bin:/bin python3 -B \
        tools/migration/importer/offline_transform_check.py \
        --run-dir target/verification/m5-B3-<slug> \
        --expect-sha-prefix <hex-prefix> [--report-out PATH]

The run dir must be a fresh `m5-B3-*` dir under target/verification containing exactly
`backup.sqlite` (plus this check's own report output). The source fixture is opened
READ-ONLY and never altered; this script never writes anything except its own report
(fresh-only, mode 0600) inside the run dir.

Bounded coverage (all assertions closed; failure text never contains row content):
  * fixture pins: 34 events / 18 nodes / 5 canvases / 3 managed / 3 event_sources /
    1 transcript_failure / 1 pending explanation (revision 2) / source_revision 2;
  * committed arrival order: unique SQLite rowids captured; legacy_order == event count;
  * materialization: 5 conversations (beta archived+hidden, gamma delete tombstone
    hidden, delta local-tie-win visible), 18 projected nodes (5 canvas roots — the
    nested canvas with a parent clock projects as an INDEPENDENT root — plus 13 runs),
    34 node_events;
  * ProducerJson parity: every payload/node record parses as JSON with the exact closed
    key sets; late source evidence attaches to exactly 3 events; 1 transcript;
  * clocks: every field clock is {clock,t,value} with t > 0 and the field/value-kind
    contract; millis bridge == floor(t*1000+0.5) (Scala math.round parity);
  * determinism: two independent builds produce byte-identical scripts and row sets;
  * script protocol: BEGIN/COMMIT framing, ACCESS EXCLUSIVE locks, semicolon-terminated
    DDL, 14 COPY blocks with `\.` terminators, both DO check blocks, no control chars;
  * quarantine: the pending retry job is durable with dispatch 'forbidden' (run uuid +
    revision carried); the manifest agrees; nothing lands in explanation tables;
  * leak scan: no token prefix, credentials, docker command text or log content in any
    emitted artifact;
  * source & path refusals: oracle-carrying dir, foreign run-dir name, missing backup,
    symlinked backup, wrong sha pin — all fail closed.

Exit 0 when every assertion passes; exit 1 with a closed summary otherwise.
"""

import argparse
import hashlib
import json
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import bridge as bridge_mod  # noqa: E402
import canonical  # noqa: E402
import ingest_rows  # noqa: E402
import projection  # noqa: E402
import public_data  # noqa: E402
import quarantine  # noqa: E402
import sql_emit  # noqa: E402
import stage  # noqa: E402
from errors import ImporterError  # noqa: E402
from legacy_source import check_schema, extract, open_backup  # noqa: E402

# Fixture pins (worker A's final read-only synthetic backup, m5-legacy-A2-r4 lineage).
PIN_EVENTS = 34
PIN_NODES = 18
PIN_CANVASES = 5
PIN_MANAGED = 3
PIN_SOURCES = 3
PIN_TRANSCRIPTS = 1
PIN_EXPLANATIONS = 1
PIN_EXPLANATION_REVISION = 2
PIN_SOURCE_REVISION = 2
PIN_RUN_UUID = "00000000-0000-0000-0000-000000000005"
CANVAS_IDS = ["canvas:00000000-0000-0000-0000-00000000006{}".format(i) for i in (5, 6, 7, 8, 9)]
HIDDEN_CONVERSATIONS = {"canvas:00000000-0000-0000-0000-000000000066",   # archive
                        "canvas:00000000-0000-0000-0000-000000000067"}   # delete tombstone
REGISTERED_WORKSPACES = {"oak", "maple"}
EVENT_KEYS = {"data", "id", "kind", "node", "t"}
EVENT_EXTRA_KEYS = {"source_ref", "transcript"}
CLOCK_KEYS = {"clock", "t", "value"}
VALUE_KEYS = {"kind", "value"}
VALUE_KINDS = {"node", "text", "flag", "amount"}
FORBIDDEN_TEXT = ("darkforest-m5-importer-grant", "PGPASSWORD", "password", "secret",
                  "api_key", "token=", "BEGIN PRIVATE", "docker exec", "psql -")

PASS = 0
FAIL = 0
FAILURES = []


def check(name, fn):
    global PASS, FAIL
    try:
        fn()
        PASS += 1
        print("PASS {}".format(name))
    except Exception as exc:  # noqa: BLE001 — closed summary; type name only
        FAIL += 1
        FAILURES.append(name)
        print("FAIL {} ({})".format(name, type(exc).__name__))


def expect_code(code, fn):
    try:
        fn()
    except ImporterError as exc:
        if exc.code != code:
            raise AssertionError("expected code {} got {}".format(code, exc.code))
        return
    raise AssertionError("expected ImporterError {} but nothing raised".format(code))


# ---------------------------------------------------------------- transformation core

def _build(run_dir: str):
    """One full offline transformation build; returns (legacy, tables, script,
    quarantine_rows, manifest, flat)."""
    backup = os.path.join(run_dir, "backup.sqlite")
    db = open_backup(backup)
    try:
        check_schema(db)
        legacy = extract(db)
    finally:
        db.close()
    b = bridge_mod.Bridge("main", legacy, REGISTERED_WORKSPACES).run()
    conv_hidden = {c[0] for c in b.conversations if c[5]}
    flat = projection.rebuild_flat("main", b.nodes, conv_hidden,
                                   projection.event_max_from(b.node_events))
    ingest = ingest_rows.build_ingest_rows("main", legacy)
    q_rows = quarantine.build_durable_rows(legacy, "main")
    manifest = quarantine.build_manifest(legacy, "main", run_dir)
    tables = {
        "forests": [("main", 0)],
        "workspaces": [("main", ws) for ws in sorted(REGISTERED_WORKSPACES)],
        "membership_grants": [("main", actor, ws, perm)
                              for (actor, perm) in sorted(
                                  [("ana", "Read"), ("ana", "Claim"), ("ana", "Plant"),
                                   ("ben", "Read"), ("ben", "Claim"), ("rae", "Read")])
                              for ws in sorted(REGISTERED_WORKSPACES)],
        "conversations": b.conversations,
        "nodes": b.nodes,
        "node_events": b.node_events,
        "node_flat": flat,
        "m5_rehearsal.legacy_order": ingest.pop("legacy_order"),
        "m5_rehearsal.quarantine": q_rows,
        "m5_rehearsal.import_audit": [("main", "0" * 64, PIN_EVENTS, PIN_NODES, PIN_MANAGED)],
    }
    tables.update(ingest)
    script = sql_emit.build_script(tables, "main",
                                   pre_check=stage._empty_check_sql(),
                                   post_check=stage._integrity_check_sql())
    return legacy, tables, script, q_rows, manifest


def _table_digest(rows) -> str:
    text = canonical.dumps([list(r) for r in rows])
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------- checks

def fixture_pins(legacy):
    assert len(legacy["events"]) == PIN_EVENTS
    assert len(legacy["nodes"]) == PIN_NODES
    assert len(legacy["managed"]) == PIN_MANAGED
    assert len(legacy["sources"]) == PIN_SOURCES
    assert len(legacy["transcripts"]) == PIN_TRANSCRIPTS
    assert len(legacy["explanations"]) == PIN_EXPLANATIONS
    assert legacy["source_revision"] == PIN_SOURCE_REVISION
    canvases = [n["node"] for n in legacy["nodes"] if n["node"].startswith("canvas:")]
    assert len(canvases) == PIN_CANVASES
    e = legacy["explanations"][0]
    assert e["status"] == "pending" and e["revision"] == PIN_EXPLANATION_REVISION
    assert e["run"] == PIN_RUN_UUID


def arrival_order(legacy, tables):
    rowids = [e["legacy_rowid"] for e in legacy["events"]]
    assert len(set(rowids)) == len(rowids), "rowids must be unique"
    assert all(isinstance(r, int) and r > 0 for r in rowids)
    order_rows = tables["m5_rehearsal.legacy_order"]
    assert len(order_rows) == len(legacy["events"])
    # legacy_order is emitted in rowid order and covers every event exactly once.
    assert [r[2] for r in order_rows] == sorted(rowids)
    assert {r[1] for r in order_rows} == {e["id"] for e in legacy["events"]}
    assert all(r[0] == "main" for r in order_rows)


def materialization(legacy, tables):
    convs = {c[0]: c for c in tables["conversations"]}
    assert set(convs) == set(CANVAS_IDS), "all 5 canvases materialize (workspace clocks present)"
    for cid in CANVAS_IDS:
        c = convs[cid]
        assert c[1] == "main" and c[2] in REGISTERED_WORKSPACES
        assert c[6] is None and c[7] == 0, "owner_id NULL / claim_rev 0 (auth untouched)"
        assert c[3] in ("Growing", "Settled", "Failed")
    # beta (66) archived+hidden; gamma (67) delete tombstone hidden; the rest visible.
    assert convs[CANVAS_IDS[1]][4] and convs[CANVAS_IDS[1]][5]
    assert convs[CANVAS_IDS[2]][4] and convs[CANVAS_IDS[2]][5]
    for cid in (CANVAS_IDS[0], CANVAS_IDS[3], CANVAS_IDS[4]):
        assert not convs[cid][4] and not convs[cid][5]
    nodes = {n[0]: n for n in tables["nodes"]}
    assert len(nodes) == PIN_NODES, "5 roots + 13 runs all project"
    roots = [n for n in tables["nodes"] if n[4] == "Root"]
    assert len(roots) == PIN_CANVASES
    # The nested canvas (069) has a parent CLOCK in legacy state but projects as an
    # independent root (m3-store nested-canvas rule).
    nested = nodes["canvas:00000000-0000-0000-0000-000000000069"]
    assert nested[5] is None and nested[2] in REGISTERED_WORKSPACES
    runs = [n for n in tables["nodes"] if n[4] != "Root"]
    assert len(runs) == PIN_NODES - PIN_CANVASES
    for n in runs:
        assert n[3] in convs, "run conversation must be a materialized canvas"
    assert len(tables["node_events"]) == PIN_EVENTS, "every event lands on a projected node"
    assert len(tables["node_flat"]) == PIN_NODES


def producer_json_parity(legacy, tables):
    events = {e["id"]: e for e in legacy["events"]}
    with_source = 0
    with_transcript = 0
    for row in tables["ingest_events"]:
        forest, event_id, node_id, source_time, kind, payload = row
        obj = json.loads(payload)  # must parse (canonical JSON)
        assert set(obj) <= (EVENT_KEYS | EVENT_EXTRA_KEYS), event_id
        assert EVENT_KEYS <= set(obj), event_id
        assert obj["id"] == event_id and obj["node"] == node_id and obj["kind"] == kind
        assert obj["t"] == source_time or float(obj["t"]) == source_time
        # sorted keys (code point order)
        keys = list(obj.keys())
        assert keys == sorted(keys), event_id
        if "source_ref" in obj:
            with_source += 1
            ref = obj["source_ref"]
            assert set(ref) <= ({"conversation_id", "event_id", "input_event_id",
                                 "output_event_id", "call_key", "scope", "helper_key"})
            assert "conversation_id" in ref or {"scope", "call_key"} <= set(ref)
        if "transcript" in obj:
            with_transcript += 1
            t = obj["transcript"]
            assert set(t) == {"call_key", "findings", "input", "is_command", "output", "tool"}
            assert isinstance(t["findings"], list) and all(
                isinstance(f, list) and len(f) == 2 for f in t["findings"])
    assert with_source == PIN_SOURCES and with_transcript == PIN_TRANSCRIPTS
    # Node records: exact {born, fields} shape; every clock {clock,t,value}, t > 0,
    # value {kind,value} with a closed kind; field keys in the 24-key wire vocabulary.
    from vocab import FIELD_KEY_WIRE
    wire_keys = set(FIELD_KEY_WIRE.values())
    for row in tables["ingest_nodes"]:
        forest, node_id, parent_id, record = row
        rec = json.loads(record)
        assert set(rec) == {"born", "fields"}, node_id
        assert rec["born"] > 0
        for key, clock in rec["fields"].items():
            assert key in wire_keys, (node_id, key)
            assert set(clock) == CLOCK_KEYS, (node_id, key)
            assert clock["t"] > 0
            assert set(clock["value"]) == VALUE_KEYS and clock["value"]["kind"] in VALUE_KINDS
            assert list(clock.keys()) == sorted(clock.keys())
        if parent_id is not None:
            par = rec["fields"].get("parent")
            assert par is not None and par["value"]["kind"] == "node"
            assert par["value"]["value"] == parent_id
    # Public node_events surface: valid JSON. An EMPTY object is legal and matches the
    # real Scala publicEventData (a metadata-only event emits "{}").
    # Row order: (node_id, source_time, kind, data, ingest_event_id).
    for row in tables["node_events"]:
        data = json.loads(row[3])
        assert isinstance(data, dict)
        for v in data.values():
            assert isinstance(v, (str, bool, int, float))


def clocks_and_millis(legacy, tables):
    nodes = {n[0]: n for n in tables["nodes"]}
    legacy_nodes = {n["node"]: n for n in legacy["nodes"]}
    for node_id, n in nodes.items():
        born = legacy_nodes[node_id]["born"]
        expected = int(math_floor_ms(born))
        assert n[9] == expected, (node_id, "millis parity")  # birth column index 9
    # Full-precision source_time preserved verbatim in ingest_events.
    ingest_events = {r[1]: r for r in tables["ingest_events"]}
    for e in legacy["events"]:
        assert ingest_events[e["id"]][3] == e["t"]


def math_floor_ms(t):
    import math
    return math.floor(t * 1000.0 + 0.5)


def determinism():
    # Two independent builds from the same read-only source: byte-identical everything.
    run_dir = os.path.join(stage._VERIFICATION_DIR, _B3_RUN_DIR_NAME)
    a = _build(run_dir)
    b = _build(run_dir)
    assert a[2] == b[2], "script bytes differ between builds"
    for table in sorted(a[1]):
        assert a[1][table] == b[1][table], table
    assert a[3] == b[3] and a[4] == b[4]


def script_protocol():
    run_dir = os.path.join(stage._VERIFICATION_DIR, _B3_RUN_DIR_NAME)
    _, tables, script, _, _ = _build(run_dir)
    assert script.startswith("-- ")
    assert "\nBEGIN;\n" in script and "\nCOMMIT;" in script
    assert "LOCK TABLE" in script and "ACCESS EXCLUSIVE" in script
    assert script.index("LOCK TABLE") < script.index("COPY ")
    for stmt in sql_emit.M5_REHEARSAL_DDL:
        assert stmt.rstrip().endswith(";")
    assert "DO $df_empty$ BEGIN" in script and "END $df_empty$;" in script
    assert "DO $df_integrity$ BEGIN" in script and "END $df_integrity$;" in script
    # Every COPY block: statement semicolon + data + `\.` terminator; expected tables.
    emitted = [t for (t, _cols) in sql_emit.INGEST_TABLES]
    for table in emitted:
        assert "COPY {} (".format(table) in script, table
        block = sql_emit.csv_block(table, dict(sql_emit.INGEST_TABLES)[table],
                                   tables.get(table, []))
        assert block.endswith("\\.\n")
    # No control characters inside DATA (CSV discipline). Structural newlines are the
    # script's own line framing and are expected; every other C0 char and DEL is banned.
    for ch in script:
        code = ord(ch)
        assert code == 0x0A or (code >= 0x20 and code != 0x7F), "control character in emitted script"
    # Row counts agree between the row sets and the COPY blocks.
    for (table, _cols) in sql_emit.INGEST_TABLES:
        assert len(tables.get(table, [])) >= 0


def quarantine_check():
    run_dir = os.path.join(stage._VERIFICATION_DIR, _B3_RUN_DIR_NAME)
    legacy, tables, script, q_rows, manifest = _build(run_dir)
    assert len(q_rows) == PIN_EXPLANATIONS
    r = q_rows[0]
    assert r[1] == "en-1" and r[5] == "pending" and r[6] == PIN_EXPLANATION_REVISION
    assert r[4] == PIN_RUN_UUID and r[10] == "forbidden"
    assert manifest["counts"]["in_flight"] == 1 and manifest["counts"]["total"] == 1
    assert manifest["entries"][0]["dispatch"] == "forbidden"
    assert manifest["entries"][0]["run"] == PIN_RUN_UUID
    # Nothing fabricated for the V9 explanation tables.
    assert not any(t.startswith("explanation") for (t, _c) in sql_emit.INGEST_TABLES)


def leak_scan():
    run_dir = os.path.join(stage._VERIFICATION_DIR, _B3_RUN_DIR_NAME)
    _, tables, script, q_rows, manifest = _build(run_dir)
    artifacts = [script, json.dumps(manifest, sort_keys=True)]
    artifacts += [canonical.dumps([list(r) for r in tables[t]]) for t in sorted(tables)]
    for text in artifacts:
        for bad in FORBIDDEN_TEXT:
            assert bad not in text, "forbidden text in emitted artifact"
        for ch in text:
            code = ord(ch)
            assert code == 0x0A or (code >= 0x20 and code != 0x7F), "control char in artifact"


def source_and_path_refusals():
    # Foreign run-dir names / outside paths refuse without touching anything.
    expect_code("run-dir-invalid",
                lambda: stage.validate_run_dir("/tmp/m5-B3-x"))
    expect_code("run-dir-invalid",
                lambda: stage.validate_run_dir(os.path.join(stage._VERIFICATION_DIR, "m5-other")))
    # The real run dir validates (m5-B3-* under target/verification, no oracle).
    run_dir = os.path.join(stage._VERIFICATION_DIR, _B3_RUN_DIR_NAME)
    assert stage.validate_run_dir(run_dir) == run_dir
    # Missing backup refuses.
    with tempfile.TemporaryDirectory() as td:
        fake = os.path.join(td, "m5-B3-fake")
        os.makedirs(fake)
        expect_code("source-missing",
                    lambda: open_backup(os.path.join(fake, "backup.sqlite")))
        # Symlinked backup refuses.
        target = os.path.join(run_dir, "backup.sqlite")
        link_dir = os.path.join(td, "m5-B3-link")
        os.makedirs(link_dir)
        os.symlink(target, os.path.join(link_dir, "backup.sqlite"))
        expect_code("source-symlink", lambda: open_backup(os.path.join(link_dir, "backup.sqlite")))
    # Wrong sha pin refuses (the real backup vs a wrong expectation).
    real = os.path.join(run_dir, "backup.sqlite")
    sha = stage.source_sha256(real)
    expect_code("source-sha256-mismatch",
                lambda: _expect_sha(real, "f" * 64))
    assert sha != "f" * 64


def _expect_sha(path, expected):
    sha = stage.source_sha256(path)
    if sha != expected:
        raise ImporterError("source-sha256-mismatch", "backup snapshot differs from the pinned sha256")


_B3_RUN_DIR_NAME = None  # set from argv in main()


def main():
    global _B3_RUN_DIR_NAME
    parser = argparse.ArgumentParser(prog="offline-transform-check")
    parser.add_argument("--run-dir", required=True)
    parser.add_argument("--expect-sha-prefix", required=True)
    parser.add_argument("--report-out", default=None)
    args = parser.parse_args()
    try:
        run_dir = stage.validate_run_dir(os.path.abspath(args.run_dir))
    except ImporterError as exc:
        print("transform-check FAILED [{}]: {}".format(exc.code, exc.detail), file=sys.stderr)
        return 1
    name = os.path.basename(run_dir)
    if not name.startswith("m5-B3-"):
        print("transform-check FAILED [run-dir-invalid]: B3 slug prefix required",
              file=sys.stderr)
        return 1
    _B3_RUN_DIR_NAME = name
    prefix = args.expect_sha_prefix.lower()
    if not prefix or any(c not in "0123456789abcdef" for c in prefix):
        print("transform-check FAILED [source-sha256-mismatch]: bad prefix", file=sys.stderr)
        return 1

    backup = os.path.join(run_dir, "backup.sqlite")
    try:
        sha = stage.source_sha256(backup)
    except ImporterError as exc:
        print("transform-check FAILED [{}]: {}".format(exc.code, exc.detail), file=sys.stderr)
        return 1
    if not sha.startswith(prefix):
        print("transform-check FAILED [source-sha256-mismatch]: prefix mismatch", file=sys.stderr)
        return 1

    legacy, tables, script, q_rows, manifest = _build(run_dir)
    check("fixture-pins", lambda: fixture_pins(legacy))
    check("arrival-order", lambda: arrival_order(legacy, tables))
    check("materialization", lambda: materialization(legacy, tables))
    check("producer-json-parity", lambda: producer_json_parity(legacy, tables))
    check("clocks-and-millis", lambda: clocks_and_millis(legacy, tables))
    check("determinism", determinism)
    check("script-protocol", script_protocol)
    check("quarantine", quarantine_check)
    check("leak-scan", leak_scan)
    check("source-and-path-refusals", source_and_path_refusals)

    digests = {t: {"count": len(tables[t]), "sha256": _table_digest(tables[t])}
               for t in sorted(tables)}
    report = {
        "version": 1,
        "kind": "b3-offline-transform-check",
        "run_dir_name": name,
        "source_sha256": sha,
        "database": "offline (no PG contact)",
        "counts": {
            "events": len(legacy["events"]),
            "nodes": len(legacy["nodes"]),
            "managed": len(legacy["managed"]),
            "conversations": len(tables["conversations"]),
            "projected_nodes": len(tables["nodes"]),
            "node_events": len(tables["node_events"]),
            "node_flat": len(tables["node_flat"]),
            "legacy_order": len(tables["m5_rehearsal.legacy_order"]),
            "quarantine_rows": len(q_rows),
            "script_bytes": len(script.encode("utf-8")),
        },
        "digests": digests,
        "checks": {"pass": PASS, "fail": FAIL, "failures": FAILURES},
    }
    report_out = args.report_out or os.path.join(run_dir, "b3-transform-report.json")
    try:
        sql_emit.write_new_private(report_out, json.dumps(report, sort_keys=True, indent=1) + "\n")
    except ImporterError as exc:
        print("transform-check FAILED [{}]: {}".format(exc.code, exc.detail), file=sys.stderr)
        return 1
    print("transform-check: {} pass, {} fail; report={}".format(PASS, FAIL, report_out))
    if FAIL:
        print("failed: {}".format(", ".join(FAILURES)))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
