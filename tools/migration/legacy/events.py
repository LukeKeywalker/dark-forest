"""Pinned synthetic events for the M5-A legacy fixture.

Everything here is invented: UUIDs derived from small integers, 64-hex call
keys from repeated digits, offsets from the frozen clock. No production data.

Time model: every event `t = NOW - offset` (offsets 20..900 seconds before the
frozen now), so badge and run-time arithmetic against NOW is exact. `progress`
field values are timestamps of the same shape.

Event table (34 committed events; ingestion order = batch order; each batch is
one atomic legacy `ingest()` transaction):

B1 alpha-core (workspace oak; workspace stays visible and clean):
  al-run-1  canvas:A  off 500  outcome   running/conversation/workspace=oak/activity=tool/progress
  al-run-2  canvas:A  off 400  outcome   finished
  al-run-3  canvas:A  off  30  outcome   running/activity=tool/progress   <- clean badge, run_seconds 130
  al-source canvas:A  off  80  activity  reading + source_ref(conversation_id, src-alpha-1)
  al-read   canvas:A  off  60  activity  reading + source_ref(conversation_id, src-alpha-2)
  aw-1      session:alpha-work off 480 outcome running/parent=A/thinking/progress
  aw-2      session:alpha-work off  25 activity tool/progress
  aw-3      session:alpha-work off  20 outcome   running                   <- clean badge

B2 beta-hidden (workspace maple; native archive @700 hides canvas + whole subtree):
  be-run    canvas:B  off 900  outcome   finished/conversation/workspace=maple
  bw-1      session:beta-work off 880 outcome finished/parent=B
  bd-1      session:beta-deep off 860 outcome finished/parent=beta-work   <- grandchild hidden too
  be-arch   canvas:B  off 700  metadata  archived=true

B3 gamma-tombstone (workspace maple; delete is terminal):
  ga-run    canvas:G  off 890  outcome   finished/conversation/workspace=maple
  gw-1      session:gamma-work off 870 outcome finished/parent=G

B4 delta-tie (workspace maple; confirmed local action wins an exact timestamp tie):
  de-run    canvas:D  off 850  outcome   finished/conversation/workspace=maple
  de-arch   canvas:D  off 690  metadata  archived=true

B5 epsilon-strip (workspace maple; visible canvas whose parent is a hidden session):
  ep-run    canvas:E  off 840  outcome   finished/conversation/workspace=maple
  ep-link   canvas:E  off 830  metadata  parent=session:beta-work
  epw-1     session:epsilon-work off 820 outcome running/parent=E/tool/progress <- stale

B6 clocks-out-of-order (birth = min t; older t never displaces newer clocks;
  ancestry: session:clocks attaches to visible canvas A):
  cl-3      session:clocks off 700 outcome running/parent=A/thinking/progress (ingested FIRST)
  cl-1      session:clocks off 900 outcome finished
  cl-2      session:clocks off 800 outcome running

B7 clock-tie (same t: larger event id wins the field clock; sampled for the
  same-time history tie; ancestry: attaches to visible canvas D):
  ct-b      session:clock-tie off 850 metadata summary="b"/parent=D
  ct-a      session:clock-tie off 850 metadata summary="a"

B8 late-older (late arrival with older t keeps the newer state; stale-first badge;
  ancestry: attaches to visible canvas A):
  lt-2      session:late off 600 outcome running/parent=A/tool/progress
  lt-1      session:late off 900 outcome finished

B9 hang (recent contact, old progress -> possibly hung, not stale;
  ancestry: attaches to visible canvas D):
  hg-1      session:hang off 50 outcome running/parent=D/tool/progress=NOW-400

B10 failed-then-turn (TRUE turn supersedes an earlier failure: a kind="turn"
  event with state=running sets the _turn clock, so an older _failed does NOT
  override the newer turn; ancestry: attaches to visible canvas A):
  ft-1      session:failed-then-turn off 800 outcome failed/parent=A
  ft-2      session:failed-then-turn off 700 TURN    running/tool/progress

B11 turn-then-failed (newer _failed wins -> confirmed error; diagnostic merge;
  ancestry: attaches to visible canvas D):
  tf-1        session:turn-then-failed off 700 TURN    running/parent=D/tool/progress
  OUTCOME_X   session:turn-then-failed off 600 outcome failed          (id = f3*32, 64 hex)
  tf-3        session:turn-then-failed off 590 diagnostic rate_limit(outcome_id=OUTCOME_X)

B12 enrich (tool error under canvas A; later enriched with source + transcript):
  en-1      session:enrich off 590 tool error progress/activity_summary="first"/parent=A

B13 duplicate (exact replay must be a no-op; ancestry: attaches to visible canvas A;
  the queued.json sidecar repeats this exact committed input):
  dup-1     session:dup off 450 activity reading/progress/parent=A

Replays (separate ingest calls, each one transaction; replays repeat the
committed data IDENTICALLY, including any parent field):
  R0 dup-1 exact duplicate            -> INSERT OR IGNORE + merge no-op; no version bump
  R1 en-1 + source_ref(tool CALL_A) + empty transcript, same data
  R2 en-1 + same source_ref + full transcript + tool_label="Bash" (first-seen labels win)

Direct management reducer steps (record_action on the fixture connection):
  RA1 beta  active  off 650 event_id None   -> older than archive@700: loses (stays archived)
  RA2 gamma delete  off 680 event_id None   -> tombstone created
  RA3 gamma active  off 660 event_id "gw-late"   -> blocked by tombstone
  RA4 gamma archive off 650 event_id None   -> blocked by tombstone
  RA5 delta active  off 690 event_id None   -> exact tie with de-arch@690, NULL wins: visible

Explanation-job steps (frozen clock, deterministic uuid4):
  J1 request_job(start=True)               -> pending, run=uuid#1
  J2 simulate prior failure (direct SQL)   -> status='failed', next_check=NOW-10
  J3 request_job(start=True, retry=True)   -> re-queued pending, revision 2

Queued observer delivery recipe (queued.json sidecar — NOT mixed with the
backup; C drains it through BOTH the legacy and the new ingest to prove dedup):
  Q1 dup-1 exactly as committed (exact duplicate of committed input -> no-op)
  Q2 en-1 plain committed data (replay merge no-op; stored evidence untouched)
  Q3 queued-fresh-1 (fresh id, t pinned 60s AFTER the frozen now = post-cutover
     arrival; must be accepted exactly once by each side, dedup by event id)

Shared identity pins for the new-side staging (B/C; the legacy schema has no
membership/claim tables, so these are contract data, not fixture rows):
  forest "main"; workspaces: oak on canvas alpha, maple on the other canvases;
  ana: read+claim+plant, ben: read+claim, rae: read — granted on oak and maple.
"""

import uuid

NOW = 1767225600.0  # 2026-01-01T00:00:00Z (mirrors env.NOW; pinned for byte-stability)


def _cid(int_value: int) -> str:
    return str(uuid.UUID(int=int_value))


CID_ALPHA = _cid(101)
CID_BETA = _cid(102)
CID_GAMMA = _cid(103)
CID_DELTA = _cid(104)
CID_EPSILON = _cid(105)

CANVAS_ALPHA = "canvas:" + CID_ALPHA
CANVAS_BETA = "canvas:" + CID_BETA
CANVAS_GAMMA = "canvas:" + CID_GAMMA
CANVAS_DELTA = "canvas:" + CID_DELTA
CANVAS_EPSILON = "canvas:" + CID_EPSILON

SESSION_ALPHA_WORK = "session:alpha-work"
SESSION_BETA_WORK = "session:beta-work"
SESSION_BETA_DEEP = "session:beta-deep"
SESSION_GAMMA_WORK = "session:gamma-work"
SESSION_EPSILON_WORK = "session:epsilon-work"
SESSION_CLOCKS = "session:clocks"
SESSION_CLOCK_TIE = "session:clock-tie"
SESSION_LATE = "session:late"
SESSION_HANG = "session:hang"
SESSION_FAILED_THEN_TURN = "session:failed-then-turn"
SESSION_TURN_THEN_FAILED = "session:turn-then-failed"
SESSION_ENRICH = "session:enrich"
SESSION_DUP = "session:dup"

CALL_A = "a1" * 32
CALL_B = "b2" * 32
OUTCOME_X = "f3" * 32  # exactly 64 hex chars (legacy [a-f0-9]{64} digests)

RATE_LIMIT_REASON = "The provider rate-limited the request."


def t(offset):
    """Event/progress timestamp `offset` seconds before the frozen now."""
    return NOW - offset


def ev(event_id, node, offset, kind, data=None, source_ref=None, transcript=None):
    event = {"id": event_id, "node": node, "t": t(offset), "kind": kind}
    if data is not None:
        event["data"] = data
    if source_ref is not None:
        event["source_ref"] = source_ref
    if transcript is not None:
        event["transcript"] = transcript
    return event


EN_1_DATA = {"progress": t(590), "activity_summary": "first", "parent": CANVAS_ALPHA}

BATCHES = [
    ("alpha-core", [
        ev("al-run-1", CANVAS_ALPHA, 500, "outcome",
           {"state": "running", "conversation": CID_ALPHA, "workspace": "oak",
            "activity": "tool", "progress": t(500)}),
        ev("al-run-2", CANVAS_ALPHA, 400, "outcome", {"state": "finished"}),
        ev("al-run-3", CANVAS_ALPHA, 30, "outcome",
           {"state": "running", "activity": "tool", "progress": t(30)}),
        ev("al-source", CANVAS_ALPHA, 80, "activity",
           {"activity": "reading", "progress": t(80)},
           source_ref={"conversation_id": CID_ALPHA, "event_id": "src-alpha-1"}),
        ev("al-read", CANVAS_ALPHA, 60, "activity",
           {"activity": "reading", "progress": t(60)},
           source_ref={"conversation_id": CID_ALPHA, "event_id": "src-alpha-2"}),
        ev("aw-1", SESSION_ALPHA_WORK, 480, "outcome",
           {"state": "running", "parent": CANVAS_ALPHA, "activity": "thinking", "progress": t(480)}),
        ev("aw-2", SESSION_ALPHA_WORK, 25, "activity",
           {"activity": "tool", "progress": t(25)}),
        ev("aw-3", SESSION_ALPHA_WORK, 20, "outcome", {"state": "running"}),
    ]),
    ("beta-hidden", [
        ev("be-run", CANVAS_BETA, 900, "outcome",
           {"state": "finished", "conversation": CID_BETA, "workspace": "maple"}),
        ev("bw-1", SESSION_BETA_WORK, 880, "outcome",
           {"state": "finished", "parent": CANVAS_BETA}),
        ev("bd-1", SESSION_BETA_DEEP, 860, "outcome",
           {"state": "finished", "parent": SESSION_BETA_WORK}),
        ev("be-arch", CANVAS_BETA, 700, "metadata", {"archived": True}),
    ]),
    ("gamma-tombstone", [
        ev("ga-run", CANVAS_GAMMA, 890, "outcome",
           {"state": "finished", "conversation": CID_GAMMA, "workspace": "maple"}),
        ev("gw-1", SESSION_GAMMA_WORK, 870, "outcome", {"state": "finished", "parent": CANVAS_GAMMA}),
    ]),
    ("delta-tie", [
        ev("de-run", CANVAS_DELTA, 850, "outcome",
           {"state": "finished", "conversation": CID_DELTA, "workspace": "maple"}),
        ev("de-arch", CANVAS_DELTA, 690, "metadata", {"archived": True}),
    ]),
    ("epsilon-strip", [
        ev("ep-run", CANVAS_EPSILON, 840, "outcome",
           {"state": "finished", "conversation": CID_EPSILON, "workspace": "maple"}),
        ev("ep-link", CANVAS_EPSILON, 830, "metadata", {"parent": SESSION_BETA_WORK}),
        ev("epw-1", SESSION_EPSILON_WORK, 820, "outcome",
           {"state": "running", "parent": CANVAS_EPSILON, "activity": "tool", "progress": t(820)}),
    ]),
    ("clocks-out-of-order", [
        ev("cl-3", SESSION_CLOCKS, 700, "outcome",
           {"state": "running", "parent": CANVAS_ALPHA, "activity": "thinking",
            "progress": t(700)}),
        ev("cl-1", SESSION_CLOCKS, 900, "outcome", {"state": "finished"}),
        ev("cl-2", SESSION_CLOCKS, 800, "outcome", {"state": "running"}),
    ]),
    ("clock-tie", [
        ev("ct-b", SESSION_CLOCK_TIE, 850, "metadata", {"summary": "b", "parent": CANVAS_DELTA}),
        ev("ct-a", SESSION_CLOCK_TIE, 850, "metadata", {"summary": "a"}),
    ]),
    ("late-older", [
        ev("lt-2", SESSION_LATE, 600, "outcome",
           {"state": "running", "parent": CANVAS_ALPHA, "activity": "tool",
            "progress": t(600)}),
        ev("lt-1", SESSION_LATE, 900, "outcome", {"state": "finished"}),
    ]),
    ("hang", [
        ev("hg-1", SESSION_HANG, 50, "outcome",
           {"state": "running", "parent": CANVAS_DELTA, "activity": "tool",
            "progress": t(400)}),
    ]),
    ("failed-then-turn", [
        ev("ft-1", SESSION_FAILED_THEN_TURN, 800, "outcome",
           {"state": "failed", "parent": CANVAS_ALPHA}),
        ev("ft-2", SESSION_FAILED_THEN_TURN, 700, "turn",
           {"state": "running", "activity": "tool", "progress": t(700)}),
    ]),
    ("turn-then-failed", [
        ev("tf-1", SESSION_TURN_THEN_FAILED, 700, "turn",
           {"state": "running", "parent": CANVAS_DELTA, "activity": "tool",
            "progress": t(700)}),
        ev(OUTCOME_X, SESSION_TURN_THEN_FAILED, 600, "outcome", {"state": "failed"}),
        ev("tf-3", SESSION_TURN_THEN_FAILED, 590, "diagnostic",
           {"failure_code": "rate_limit", "failure_reason": RATE_LIMIT_REASON,
            "outcome_id": OUTCOME_X}),
    ]),
    ("enrich", [
        ev("en-1", SESSION_ENRICH, 590, "tool error", dict(EN_1_DATA)),
    ]),
    ("duplicate", [
        ev("dup-1", SESSION_DUP, 450, "activity",
           {"activity": "reading", "progress": t(450), "parent": CANVAS_ALPHA}),
    ]),
]

# Replays of already-committed events (each a separate ingest transaction).
EMPTY_TRANSCRIPT = {"call_key": CALL_A, "input": "", "output": "", "tool": "",
                    "findings": [], "is_command": False}
FULL_TRANSCRIPT = {"call_key": CALL_A, "input": "ls -la /synthetic/only",
                   "output": "exit 0", "tool": "Bash", "findings": [], "is_command": True}

REPLAYS = [
    ("duplicate-exact", [
        ev("dup-1", SESSION_DUP, 450, "activity",
           {"activity": "reading", "progress": t(450), "parent": CANVAS_ALPHA}),
    ]),
    ("enrich-source-and-empty-transcript", [
        ev("en-1", SESSION_ENRICH, 590, "tool error", dict(EN_1_DATA),
           source_ref={"scope": "tool", "call_key": CALL_A},
           transcript=dict(EMPTY_TRANSCRIPT)),
    ]),
    ("enrich-full-transcript-and-label", [
        ev("en-1", SESSION_ENRICH, 590, "tool error",
           {**EN_1_DATA, "tool_label": "Bash"},
           source_ref={"scope": "tool", "call_key": CALL_A},
           transcript=dict(FULL_TRANSCRIPT)),
    ]),
]

# (conversation, action, offset, event_id) — direct record_action reducer steps.
# NOTE the offset direction: t = NOW - offset, so a LARGER offset is an OLDER
# timestamp. beta's archive sits at offset 700 (t = NOW-700); the losing
# "active" attempt must be older, hence offset 750 (t = NOW-750 < NOW-700).
DIRECT_ACTIONS = [
    (CID_BETA, "active", 750, None),        # older than the archive: loses
    (CID_GAMMA, "delete", 680, None),       # tombstone
    (CID_GAMMA, "active", 660, "gw-late"),  # blocked by the tombstone
    (CID_GAMMA, "archive", 650, None),      # blocked by the tombstone
    (CID_DELTA, "active", 690, None),       # exact tie with de-arch@690, NULL wins
]

# Hand-computed expected version counter: 34 max rowid + 2 hidden + 2 source
# revision + 2 explanation revision = 40.
EXPECTED_VERSION = 40

# Offsets (seconds before NOW) pinned for the birth/field-clock self-checks.
EXPECTED_BORN_OFFSETS = {
    SESSION_CLOCKS: 900,
    SESSION_LATE: 900,
    SESSION_CLOCK_TIE: 850,
    SESSION_HANG: 50,
    SESSION_ENRICH: 590,
    CANVAS_ALPHA: 500,
    SESSION_ALPHA_WORK: 480,
    SESSION_DUP: 450,
}

# (born offset, node id) ascending; ties broken by node id — the legacy
# `ORDER BY born, node` over ALL nodes rows, before visibility filtering.
EXPECTED_TREE_ORDER = [
    CANVAS_BETA,            # born NOW-900
    SESSION_CLOCKS,         # born NOW-900
    SESSION_LATE,           # born NOW-900
    CANVAS_GAMMA,           # born NOW-890
    SESSION_BETA_WORK,      # born NOW-880
    SESSION_GAMMA_WORK,     # born NOW-870
    SESSION_BETA_DEEP,      # born NOW-860
    CANVAS_DELTA,           # born NOW-850
    SESSION_CLOCK_TIE,      # born NOW-850
    CANVAS_EPSILON,         # born NOW-840
    SESSION_EPSILON_WORK,   # born NOW-820
    SESSION_FAILED_THEN_TURN,  # born NOW-800
    SESSION_TURN_THEN_FAILED,  # born NOW-700
    SESSION_ENRICH,         # born NOW-590
    CANVAS_ALPHA,           # born NOW-500
    SESSION_ALPHA_WORK,     # born NOW-480
    SESSION_DUP,            # born NOW-450
    SESSION_HANG,           # born NOW-50
]

# Badge per VISIBLE node at the frozen clock (stale checked before possibly hung).
EXPECTED_BADGES = {
    CANVAS_ALPHA: "",
    SESSION_ALPHA_WORK: "",
    CANVAS_DELTA: "",
    CANVAS_EPSILON: "",
    SESSION_CLOCK_TIE: "",
    SESSION_ENRICH: "",
    SESSION_DUP: "",
    SESSION_CLOCKS: "stale",
    SESSION_LATE: "stale",
    SESSION_FAILED_THEN_TURN: "stale",
    SESSION_EPSILON_WORK: "stale",
    SESSION_HANG: "possibly hung",
    SESSION_TURN_THEN_FAILED: "confirmed error",
}

EXPECTED_HIDDEN_CANVASES = [CANVAS_BETA, CANVAS_GAMMA]
EXPECTED_HIDDEN_NODE_IDS = sorted([
    CANVAS_BETA, CANVAS_GAMMA,
    SESSION_BETA_WORK, SESSION_BETA_DEEP, SESSION_GAMMA_WORK,
])

EXPECTED_MANAGED = [
    (CID_BETA, "archive", t(700), "be-arch"),
    (CID_GAMMA, "delete", t(680), None),
    (CID_DELTA, "active", t(690), None),
]

EXPECTED_COUNTS = {
    "events": 34,
    "nodes": 18,
    "managed": 3,
    "event_sources": 3,
    "transcript_failures": 1,
    "explanations": 1,
    "source_revision_version": 2,
}

EXPECTED_NODE_FIELDS = {
    SESSION_CLOCKS: {"born_offset": 900, "state": "running", "state_event": "cl-3",
                     "activity": "thinking"},
    SESSION_CLOCK_TIE: {"summary": "b", "summary_event": "ct-b"},
    SESSION_LATE: {"state": "running", "state_event": "lt-2"},
    SESSION_FAILED_THEN_TURN: {"shown_state": "running"},
    SESSION_TURN_THEN_FAILED: {"shown_state": "failed", "shown_activity": "idle"},
}

EXPECTED_RUN_SECONDS = {CANVAS_ALPHA: 130.0}  # running 100s + 30s until the frozen now

NEGATIVE_CHECK_NAMES = [
    "conflicting-replay-rolls-back-whole-batch",
    "conflicting-source-rejected",
    "parent-cycle-rejected",
    "nonpositive-time-rejected",
    "unknown-kind-rejected",
]

# Workspace pin: oak lives on canvas alpha, maple on every other canvas.
EXPECTED_WORKSPACES = {
    CANVAS_ALPHA: "oak",
    CANVAS_BETA: "maple",
    CANVAS_GAMMA: "maple",
    CANVAS_DELTA: "maple",
    CANVAS_EPSILON: "maple",
}

# Every canvas must carry its conversation uuid.
EXPECTED_CANVAS_CONVERSATIONS = {
    CANVAS_ALPHA: CID_ALPHA,
    CANVAS_BETA: CID_BETA,
    CANVAS_GAMMA: CID_GAMMA,
    CANVAS_DELTA: CID_DELTA,
    CANVAS_EPSILON: CID_EPSILON,
}

# Shared identity pins for the NEW-side staging (B/C). The legacy schema has
# no membership/claim tables, so these are contract data, not fixture rows.
EXPECTED_IDENTITIES = {
    "forest": "main",
    "workspaces": {"oak": CANVAS_ALPHA, "maple": [CANVAS_BETA, CANVAS_GAMMA,
                                                  CANVAS_DELTA, CANVAS_EPSILON]},
    "users": {
        "ana": ["read", "claim", "plant"],
        "ben": ["read", "claim"],
        "rae": ["read"],
    },
    "granted_on": ["oak", "maple"],
    "note": "legacy side carries no membership/claim tables; B/C seed these on "
            "the PostgreSQL staging side and compare projections, not rows",
}

# Queued observer delivery recipe (queued.json): a valid producer-event array
# drained by C through BOTH the legacy and the new ingest. Q1/Q2 are exact
# replays of committed input (must dedup to a no-op); Q3 is a fresh id with t
# pinned 60s AFTER the frozen now (post-cutover arrival, accepted exactly once
# per side, dedup by event id). Never committed to the fixture database.
QUEUED_EVENTS = [
    {"id": "dup-1", "node": SESSION_DUP, "t": t(450), "kind": "activity",
     "data": {"activity": "reading", "progress": t(450), "parent": CANVAS_ALPHA}},
    {"id": "en-1", "node": SESSION_ENRICH, "t": t(590), "kind": "tool error",
     "data": dict(EN_1_DATA)},
    {"id": "queued-fresh-1", "node": SESSION_DUP, "t": NOW + 60.0, "kind": "activity",
     "data": {"activity": "reading", "progress": NOW + 60.0}},
]
QUEUED_FRESH_ID = "queued-fresh-1"

# Hand-pinned TRUE visible legacy UI DFS render order, mirroring
# darkforest/web/static/js/forest.js (priorityRank + compareBranches) and
# state.js/filters.js (outcome/health) at default filters. Offset direction:
# t = NOW - offset, so a LARGER born is NEWER; canvas roots sort born DESC
# (newest root first: alpha born NOW-500 is newer than epsilon NOW-840 and
# delta NOW-850), then id. Sessions sort by propagated severity rank
# (failed=0, warning badge=1, waiting/paused=2, running=3, other=4), then
# born ASC (older first), then id. This is NOT the raw SQL birth order.
EXPECTED_UI_DFS_ORDER = [
    CANVAS_ALPHA,               # newest canvas root (born NOW-500)
    SESSION_CLOCKS,             # rank 1 (stale), oldest born under alpha
    SESSION_LATE,               # rank 1 (stale), same born as clocks, id tie
    SESSION_FAILED_THEN_TURN,   # rank 1 (stale) under alpha
    SESSION_ALPHA_WORK,         # rank 3 (running) under alpha
    SESSION_ENRICH,             # rank 4 under alpha
    SESSION_DUP,                # rank 4 under alpha
    CANVAS_EPSILON,             # canvas root (born NOW-840)
    SESSION_EPSILON_WORK,       # rank 1 under epsilon
    CANVAS_DELTA,               # oldest canvas root (born NOW-850)
    SESSION_TURN_THEN_FAILED,   # rank 0 (confirmed error) under delta
    SESSION_HANG,               # rank 1 (possibly hung) under delta
    SESSION_CLOCK_TIE,          # rank 4 under delta
]
