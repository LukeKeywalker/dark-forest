"""Hand-authored expectations, negative checks and bounded self-verification.

The expectations live in `events.py` (pinned constants) and are restated here
as comparisons against the fixture observation. Every negative check runs on a
SEPARATE throwaway database so rejected input can never touch the fixture
database; each one asserts the legacy reducer raised AND the committed state
is byte-for-byte unchanged around the failure (atomic batch rollback).

Synthetic data only.
"""

import sqlite3
from contextlib import closing

import events as fx


def _ok(name, passed, detail=""):
    return {"name": name, "passed": bool(passed), "detail": str(detail)}


def run_negative_checks(settings, setup, ingest, db_path):
    """Negative checks on an isolated database; returns a list of check dicts."""
    checks = []
    original_db = settings.DB
    settings.DB = db_path
    try:
        setup()
        ingest([fx.ev("en-1", fx.SESSION_ENRICH, 590, "tool error", dict(fx.EN_1_DATA))])

        def state():
            with closing(sqlite3.connect(settings.DB)) as db:
                return {
                    "events": db.execute("SELECT COUNT(*) FROM events").fetchone()[0],
                    "neg_fresh_node": db.execute(
                        "SELECT COUNT(*) FROM nodes WHERE node='session:neg-fresh'").fetchone()[0],
                    "cyc_a": db.execute(
                        "SELECT COUNT(*) FROM nodes WHERE node='session:cyc-a'").fetchone()[0],
                    "cyc_b": db.execute(
                        "SELECT COUNT(*) FROM nodes WHERE node='session:cyc-b'").fetchone()[0],
                }

        def rejects(name, batch, expect_message=None):
            before = state()
            try:
                ingest(batch)
            except ValueError as exc:
                after = state()
                unchanged = before == after
                message_ok = expect_message is None or str(exc) == expect_message
                return _ok(name, unchanged and message_ok,
                           f"raised ValueError({exc}); unchanged={unchanged}")
            except Exception as exc:  # any other exception type fails the check
                return _ok(name, False, f"unexpected {type(exc).__name__}: {exc}")
            return _ok(name, False, "no error raised")

        # 1. Conflicting replay plus a fresh valid event in the SAME batch:
        #    the whole batch must roll back (atomic ingest).
        conflict = fx.ev("en-1", fx.SESSION_ENRICH, 590, "tool error",
                         {**fx.EN_1_DATA, "progress": fx.t(1)})
        fresh = fx.ev("neg-fresh", "session:neg-fresh", 100, "activity",
                      {"activity": "reading", "progress": fx.t(100)})
        check = rejects("conflicting-replay-rolls-back-whole-batch", [fresh, conflict],
                        "conflicting replay")
        current = state()
        check["detail"] += f"; neg_fresh_node={current['neg_fresh_node']} events={current['events']}"
        if current["neg_fresh_node"] != 0 or current["events"] != 1:
            check["passed"] = False
        checks.append(check)

        # A legitimate enrichment first, so the conflicting-source check has a
        # stored ref to conflict with (replay path: event count stays 1).
        ingest([fx.ev("en-1", fx.SESSION_ENRICH, 590, "tool error", dict(fx.EN_1_DATA),
                      source_ref={"scope": "tool", "call_key": fx.CALL_A},
                      transcript=dict(fx.EMPTY_TRANSCRIPT))])

        # 2. Conflicting source ref on the same event id.
        checks.append(rejects("conflicting-source-rejected", [
            fx.ev("en-1", fx.SESSION_ENRICH, 590, "tool error", dict(fx.EN_1_DATA),
                 source_ref={"scope": "tool", "call_key": fx.CALL_B}),
        ], "conflicting source"))

        # 3. Parent cycle inside one batch (cyc-a first: ancestor unknown, no
        #    raise; cyc-b closes the cycle and the batch must roll back).
        check = rejects("parent-cycle-rejected", [
            fx.ev("cyc-a", "session:cyc-a", 200, "activity", {"parent": "session:cyc-b"}),
            fx.ev("cyc-b", "session:cyc-b", 190, "activity", {"parent": "session:cyc-a"}),
        ], "parent cycle")
        current = state()
        if current["cyc_a"] or current["cyc_b"]:
            check["passed"] = False
        checks.append(check)

        # 4. Non-positive event time.
        checks.append(rejects("nonpositive-time-rejected", [
            {"id": "neg-t", "node": "session:neg", "t": 0, "kind": "activity",
             "data": {"activity": "reading"}},
        ]))

        # 5. Unknown event kind.
        checks.append(rejects("unknown-kind-rejected", [
            {"id": "neg-k", "node": "session:neg", "t": fx.t(10), "kind": "bogus",
             "data": {}},
        ]))
    finally:
        settings.DB = original_db
    return checks


def selfcheck(oracle, wal_proof, negatives, post_close_counts, validate):
    """Bounded self-verification: observation vs hand-authored expectations."""
    checks = []
    snap = oracle["snapshot"]
    nodes = {n["id"]: n for n in snap["nodes"]}
    vis = oracle["visibility"]
    counts = oracle["counts"]
    stored = oracle["stored"]
    hist = oracle["sampled_histories"]

    # Table counts (independent reads over the backup).
    for key, expected in fx.EXPECTED_COUNTS.items():
        checks.append(_ok(f"counts.{key}", counts.get(key) == expected,
                          f"expected {expected}, got {counts.get(key)}"))

    # Version counter: reducer value, hand-authored value and independent recompute.
    checks.append(_ok("version.reducer-matches-expectation",
                      snap["version"] == fx.EXPECTED_VERSION,
                      f"expected {fx.EXPECTED_VERSION}, got {snap['version']}"))
    checks.append(_ok("version.independent-recompute",
                      oracle["version_recompute"] == snap["version"],
                      f"recompute {oracle['version_recompute']} vs reducer {snap['version']}"))
    checks.append(_ok("duplicate-is-noop",
                      counts["events"] == 34 and counts["source_revision_version"] == 2
                      and snap["version"] == fx.EXPECTED_VERSION,
                      "exact duplicate added no row and no source revision"))

    # Tree ordering: raw birth order is NOT the UI tree order; both are pinned.
    checks.append(_ok("tree-order.raw-birth", oracle["tree_order"] == fx.EXPECTED_TREE_ORDER,
                      f"got {oracle['tree_order']}"))
    checks.append(_ok("ui-dfs-order.visible-legacy-ui",
                      oracle["ui_dfs_order"] == fx.EXPECTED_UI_DFS_ORDER,
                      f"got {oracle['ui_dfs_order']}"))

    # Ancestry: every session has a parent; every visible session hangs under a
    # visible canvas (the epsilon strip case keeps its hidden parent link).
    checks.append(_ok("ancestry.no-unparented-sessions",
                      oracle["unparented_sessions"] == 0,
                      f"unparented={oracle['unparented_sessions']}"))
    session_nodes = [n for n in snap["nodes"] if n["id"].startswith("session:")]
    checks.append(_ok("ancestry.visible-sessions-under-visible-canvas",
                      len(session_nodes) == 10 and all(
                          str(n.get("parent", "")).startswith("canvas:") for n in session_nodes),
                      f"{len(session_nodes)} visible sessions"))

    # Workspace + conversation pins on every canvas.
    checks.append(_ok("canvas-meta.workspaces",
                      {k: v["workspace"] for k, v in oracle["canvas_meta"].items()}
                      == fx.EXPECTED_WORKSPACES,
                      f"got {oracle['canvas_meta']}"))
    checks.append(_ok("canvas-meta.conversations",
                      {k: v["conversation"] for k, v in oracle["canvas_meta"].items()}
                      == fx.EXPECTED_CANVAS_CONVERSATIONS,
                      f"got {oracle['canvas_meta']}"))

    # Visibility: hidden canvases, nearest-Canvas descendants, counts.
    checks.append(_ok("visibility.hidden-canvases",
                      vis["hidden_canvases"] == fx.EXPECTED_HIDDEN_CANVASES,
                      f"got {vis['hidden_canvases']}"))
    checks.append(_ok("visibility.hidden-node-ids",
                      vis["hidden_node_ids"] == fx.EXPECTED_HIDDEN_NODE_IDS,
                      f"got {vis['hidden_node_ids']}"))
    expected_vis = {"node_rows": 18, "visible_nodes": 13, "hidden_nodes": 5,
                    "managed_rows": 3, "hidden_managed_rows": 2}
    checks.append(_ok("visibility.counts", vis["counts"] == expected_vis,
                      f"got {vis['counts']}"))

    # Management precedence: archive loses to nothing older, delete is terminal,
    # confirmed local action wins an exact timestamp tie.
    expected_managed = [list(row) for row in fx.EXPECTED_MANAGED]
    got_managed = [[r["conversation"], r["action"], r["changed"], r["event_id"]]
                   for r in vis["managed_rows"]]
    checks.append(_ok("managed.archive-precedence-tie-tombstone",
                      got_managed == expected_managed, f"got {got_managed}"))

    # Badges at the frozen clock (stale checked before possibly hung).
    got_badges = {nid: n.get("badge", "") for nid, n in nodes.items()}
    checks.append(_ok("badges", got_badges == fx.EXPECTED_BADGES,
                      f"got {got_badges}"))

    # Birth: min event t per node.
    bad_born = {nid: (nodes[nid]["born"], fx.t(off))
                for nid, off in fx.EXPECTED_BORN_OFFSETS.items()
                if nid in nodes and nodes[nid]["born"] != fx.t(off)}
    checks.append(_ok("birth.min-t", not bad_born and len(fx.EXPECTED_BORN_OFFSETS) == 8,
                      f"mismatches {bad_born}"))

    # Winning field clocks (independent read of nodes.fields).
    nc = oracle["node_clocks"]
    checks.append(_ok("clocks.out-of-order-winner",
                      nc[fx.SESSION_CLOCKS]["state"] == [fx.t(700), "cl-3", "running"]
                      and nc[fx.SESSION_CLOCKS]["activity"] == [fx.t(700), "cl-3", "thinking"],
                      f"got {nc[fx.SESSION_CLOCKS]}"))
    checks.append(_ok("clocks.id-tie-break",
                      nc[fx.SESSION_CLOCK_TIE]["summary"] == [fx.t(850), "ct-b", "b"],
                      f"got {nc[fx.SESSION_CLOCK_TIE]}"))
    checks.append(_ok("clocks.late-older-t-keeps-newer-state",
                      nc[fx.SESSION_LATE]["state"] == [fx.t(600), "lt-2", "running"],
                      f"got {nc[fx.SESSION_LATE]}"))
    checks.append(_ok("clocks.true-turn-sets-turn-clock",
                      nc[fx.SESSION_FAILED_THEN_TURN]["_turn"] == [fx.t(700), "ft-2", True]
                      and nc[fx.SESSION_FAILED_THEN_TURN]["_failed"] == [fx.t(800), "ft-1", True]
                      and nc[fx.SESSION_TURN_THEN_FAILED]["_turn"] == [fx.t(700), "tf-1", True]
                      and nc[fx.SESSION_TURN_THEN_FAILED]["_failed"] == [fx.t(600), fx.OUTCOME_X, True],
                      "kind=turn events set _turn so an older _failed cannot override"))
    checks.append(_ok("failure._failed-vs-_turn-precedence",
                      nodes[fx.SESSION_FAILED_THEN_TURN].get("state") == "running"
                      and nodes[fx.SESSION_TURN_THEN_FAILED].get("state") == "failed"
                      and nodes[fx.SESSION_TURN_THEN_FAILED].get("activity") == "idle",
                      "older _failed stays running after a newer turn; newer _failed wins"))

    # run_seconds accumulation on canvas A; zero on the quiet canvases.
    checks.append(_ok("run-seconds",
                      nodes[fx.CANVAS_ALPHA].get("run_seconds") == 130.0
                      and nodes[fx.CANVAS_DELTA].get("run_seconds") == 0
                      and nodes[fx.CANVAS_EPSILON].get("run_seconds") == 0,
                      f"alpha={nodes[fx.CANVAS_ALPHA].get('run_seconds')}"))

    # Parent strip for a visible canvas pointing at a hidden session.
    eps = nodes[fx.CANVAS_EPSILON]
    checks.append(_ok("visibility.parent-strip-topLevelCanvas",
                      "parent" not in eps and eps.get("topLevelCanvas") is True,
                      f"epsilon node keys {sorted(eps)}"))
    checks.append(_ok("visibility.visible-parent-kept",
                      nodes[fx.SESSION_ALPHA_WORK].get("parent") == fx.CANVAS_ALPHA,
                      f"got {nodes[fx.SESSION_ALPHA_WORK].get('parent')}"))

    # Sampled histories.
    checks.append(_ok("histories.hidden-refusal",
                      hist[fx.CANVAS_BETA] == [] and hist[fx.SESSION_BETA_WORK] == [],
                      "hidden canvas and its descendant refuse history with []"))
    checks.append(_ok("histories.newest-first",
                      [row[0] for row in hist[fx.SESSION_ALPHA_WORK]]
                      == [fx.t(20), fx.t(25), fx.t(480)],
                      f"got {[row[0] for row in hist[fx.SESSION_ALPHA_WORK]]}"))
    ct_rows = hist[fx.SESSION_CLOCK_TIE]
    checks.append(_ok("histories.same-time-tie",
                      len(ct_rows) == 2 and ct_rows[0][0] == ct_rows[1][0] == fx.t(850)
                      and ct_rows[0][2].get("summary") == "b"
                      and ct_rows[1][2].get("summary") == "a",
                      f"equal t ordered by id DESC: got {ct_rows}"))
    tf_rows = hist[fx.SESSION_TURN_THEN_FAILED]
    checks.append(_ok("histories.diagnostic-merge",
                      len(tf_rows) == 2 and tf_rows[0][0] == fx.t(600)
                      and tf_rows[0][2].get("state") == "failed"
                      and tf_rows[0][2].get("failure_code") == "rate_limit"
                      and tf_rows[0][2].get("failure_reason") == fx.RATE_LIMIT_REASON
                      and tf_rows[1][0] == fx.t(700),
                      f"got {tf_rows}"))
    en_rows = hist[fx.SESSION_ENRICH]
    meta = en_rows[0][3] if en_rows and len(en_rows[0]) > 3 else None
    checks.append(_ok("histories.source-evidence-and-pending-job-meta",
                      len(en_rows) == 1
                      and en_rows[0][2].get("activity_summary") == "first"
                      and en_rows[0][2].get("tool_label") == "Bash"
                      and meta is not None and meta.get("status") == "pending"
                      and meta["source_ref"].get("scope") == "transcript"
                      and meta["source_ref"].get("transcript_event") == "en-1"
                      and meta["source_ref"].get("conversation_id") == fx.CID_ALPHA,
                      f"got {en_rows}"))

    # Explanation jobs: one pending row, re-queued after the simulated failure.
    checks.append(_ok("jobs.pending-after-queued-retry",
                      len(oracle["jobs"]) == 1
                      and oracle["jobs"][0]["status"] == "pending"
                      and oracle["jobs"][0]["revision"] == 2
                      and oracle["jobs"][0]["conversation"] == fx.CID_ALPHA,
                      f"got {oracle['jobs']}"))

    # Stored enrichment: first-seen labels win, later evidence fills in.
    checks.append(_ok("enrich.stored-data-first-seen-labels-win",
                      stored["enrich_data"] == {**fx.EN_1_DATA, "tool_label": "Bash"},
                      f"got {stored['enrich_data']}"))
    src_by_event = {s["event"]: s for s in stored["event_sources"]}
    checks.append(_ok("source.canvas-and-tool-refs",
                      len(src_by_event) == 3
                      and src_by_event["en-1"]["call_key"] == fx.CALL_A
                      and src_by_event["en-1"]["ref"].get("scope") == "tool"
                      and src_by_event["al-source"]["conversation"] == fx.CID_ALPHA
                      and src_by_event["al-read"]["conversation"] == fx.CID_ALPHA
                      and src_by_event["al-source"]["ref"].get("event_id") == "src-alpha-1",
                      f"got {sorted(src_by_event)}"))
    tf = stored["transcript_failure"]
    checks.append(_ok("transcript.evidence-filled",
                      tf is not None and tf["node"] == fx.SESSION_ENRICH
                      and tf["evidence"]["input"] != ""
                      and tf["evidence"]["tool"] == "Bash"
                      and tf["evidence"]["call_key"] == fx.CALL_A,
                      f"got {tf}"))

    # Queued observer delivery recipe: valid producer events, exact duplicate
    # of committed input, fresh post-cutover id, never mixed into the backup.
    queued_valid, queued_reason = True, ""
    for event in fx.QUEUED_EVENTS:
        try:
            validate(event)
        except ValueError as exc:
            queued_valid, queued_reason = False, f"{event['id']}: {exc}"
    checks.append(_ok("queued.sidecar-valid-producer-events", queued_valid,
                      queued_reason or f"{len(fx.QUEUED_EVENTS)} events pass legacy validate"))
    checks.append(_ok("queued.exact-duplicate-of-committed",
                      stored["dup_committed"] == fx.QUEUED_EVENTS[0],
                      f"committed dup-1 vs queued: {stored['dup_committed']}"))
    checks.append(_ok("queued.not-mixed-with-backup",
                      oracle["queued_fresh_committed"] == 0 and counts["events"] == 34,
                      f"fresh committed={oracle['queued_fresh_committed']} events={counts['events']}"))

    # WAL proof: main-only sees the checkpointed schema but zero committed
    # events; the committed backup sees everything; integrity clean.
    checks.append(_ok("wal.main-only-misses-committed-content",
                      wal_proof["main_only_events_rows"] == 0,
                      f"main-only rows {wal_proof['main_only_events_rows']} "
                      f"(table present: {wal_proof['main_only_events_table_present']})"
                      f" vs committed {wal_proof['committed_events']}"))
    checks.append(_ok("wal.backup-sees-wal-commits",
                      wal_proof["backup_events_rows"] == 34
                      and wal_proof["committed_events"] == 34
                      and wal_proof["writer_was_open"] is True,
                      f"got {wal_proof}"))
    checks.append(_ok("wal.integrity",
                      wal_proof["backup_integrity"] == "ok"
                      and wal_proof["journal_mode_live"] == "wal"
                      and wal_proof["backup_journal_normalized"] == "delete",
                      f"backup={wal_proof['backup_integrity']} live={wal_proof['journal_mode_live']}"
                      f" backup_journal={wal_proof['backup_journal_normalized']}"))
    checks.append(_ok("wal.post-close-main-complete",
                      post_close_counts["events"] == 34,
                      f"main file after writer close: {post_close_counts['events']} events"))

    # Negative checks.
    for check in negatives:
        checks.append(_ok(f"negative.{check['name']}", check["passed"], check["detail"]))

    return checks


def expectations_document():
    """The hand-authored expectations exactly as written (for expectations.json)."""
    return {
        "schema_version": 1,
        "constants": {
            "now": fx.NOW,
            "stale": 60.0,
            "stall": 300.0,
            "cid_alpha": fx.CID_ALPHA,
            "cid_beta": fx.CID_BETA,
            "cid_gamma": fx.CID_GAMMA,
            "cid_delta": fx.CID_DELTA,
            "cid_epsilon": fx.CID_EPSILON,
            "call_a": fx.CALL_A,
            "call_b": fx.CALL_B,
            "outcome_x": fx.OUTCOME_X,
        },
        "counts": dict(fx.EXPECTED_COUNTS),
        "version": fx.EXPECTED_VERSION,
        "tree_order": list(fx.EXPECTED_TREE_ORDER),
        "badges": dict(fx.EXPECTED_BADGES),
        "born_offsets": dict(fx.EXPECTED_BORN_OFFSETS),
        "managed": [list(row) for row in fx.EXPECTED_MANAGED],
        "hidden": {
            "canvases": list(fx.EXPECTED_HIDDEN_CANVASES),
            "node_ids": list(fx.EXPECTED_HIDDEN_NODE_IDS),
        },
        "node_fields": {node: dict(spec) for node, spec in fx.EXPECTED_NODE_FIELDS.items()},
        "run_seconds": dict(fx.EXPECTED_RUN_SECONDS),
        "negatives": list(fx.NEGATIVE_CHECK_NAMES),
        "identities": dict(fx.EXPECTED_IDENTITIES),
        "workspaces": dict(fx.EXPECTED_WORKSPACES),
        "ui_dfs_order": list(fx.EXPECTED_UI_DFS_ORDER),
        "queued": {
            "ids": [e["id"] for e in fx.QUEUED_EVENTS],
            "fresh_id": fx.QUEUED_FRESH_ID,
            "note": "valid producer-event array; C drains it through the legacy AND the"
                    " new ingest; dedup by event id; never committed to the backup",
        },
        "notes": {
            "time_model": "every event t = NOW - offset (offsets 20..900 seconds ago)",
            "version": "34 max rowid + 2 hidden canvases + 2 source revisions + 2 explanation revisions",
            "run_seconds": "canvas alpha: running 100s (offset 500->400) + 30s until the frozen now",
            "badges": "stale is checked before possibly hung (legacy snapshot order)",
            "managed_order": "rows listed sorted by conversation id",
            "tree_vs_ui": "tree_order is the raw ORDER BY born,node over all rows;"
                          " ui_dfs_order is the true visible legacy UI render order"
                          " (forest.js priorityRank/compareBranches) — they differ by design",
            "turn": "ft-2/tf-1 are kind=turn so _turn supersedes an older _failed clock",
            "queued_fresh_time": "queued-fresh-1 t = NOW + 60 (post-cutover arrival pin)",
        },
    }
