// DarkForest M6 REAL-2 — deterministic synthetic REAL producer fixture
// (`e2e/m6/real-fixture.mjs`). [M6-REOPEN-REAL-20261225], r16 synthetic-only.
// Owner: this task (P REAL-2 corrects REAL-1). Owned path: THIS FILE ONLY.
//
// STATIC-ONLY authoring: NOT executed in this slot (no node — not even
// constant evaluation — no --check, no tests, no builds). The first live run
// belongs to the coordinator's exclusive M6-real slot.
//
// WHAT THIS IS
//   The single source of truth for the REAL 63-node synthetic forest ingested
//   through the ACTUAL producer wire (POST /dark-forest/ingest under the
//   synthetic DF_INGEST_TOKEN) into BOTH reducers that must agree:
//     * the real Scala server stack (darkforest.wire.ingest.ProducerJson ->
//       darkforest.core.ingest.Validate/RunIngest -> PgStore), and
//     * the ORIGINAL Python reducer (darkforest/web/ingestion.py::validate +
//       ::ingest).
//   Wire shapes were checked by static reading against server/m3-ingest.md §3,
//   core Validate.scala/Model.scala, ingestion.py, events/source.py,
//   events/event_replay.py, events/failure_details.py, snapshot.py,
//   observers/reporter.py and e2e/harness/{ingest.mjs,synthetic-reporter.py}.
//   NO M2 replay, NO DOM edits, NO fake server, NO simulation API: the events
//   array IS the producer record; every proof consumer reads it directly.
//
// EXPORTED INTERFACE (stable for F/J/K integration)
//   buildRealFixture({ seed = 20261224, nowSeconds = 1798104600.375 } = {})
//     -> {
//         seed, nowSeconds, frozenNowSeconds,  // ONE known frozen clock
//         workspace: "oak",                    // authorized oak scope
//         nodes: [ … 63 canonical node facts … ],
//         events: [ … EXACT producer wire array … ],
//         batches: [ … events chunked at 100 (<= 500 wire bound) … ],
//         batchSize: 100,
//         selectedId,                          // deterministic default pick
//         conversationId,                      // UUID suffix (wire `conversation`)
//         selectedCanonicalNodeId,             // canvas:<uuid> (SQL node id)
//         defaultSelectedNode(),
//         producerRecords(),                   // the EXACT events array
//         expected,                            // known facts for K
//       }
//   assertRealFixtureShape(fixture)            // fail-closed self-validation
//   legacyTitleFor(nodesById, nodeId)          // the state.js title ladder
//   Constants: REAL_FIXTURE_SEED, REAL_FROZEN_NOW_SECONDS, REAL_WORKSPACE,
//              OAK_CONVERSATION_ID, LEGACY_STATUS_TEXT.
//
// REAL-2 corrections over REAL-1 (all verified against the real sources):
//   1. assignment now rides the ACTUAL create event (agent:r1-a1 was dropped
//      before — the node record claimed an assignment no wire event carried);
//   2. canvas roots emit real activity events (the selected root ends on
//      "reading"; other roots carry their reported activity or none when
//      failed) — the r16 "coarse Not reported" mismatch had no producer cause;
//   3. the selected root carries 10 distinct rich history rows (create, turn,
//      6 activity events, metadata, final Finished outcome) at fixed
//      fractional instants (.375/.625/…/.125 multiples);
//   4. active (running/waiting) nodes — roots included — carry fresh
//      contact/progress INSIDE the frozen window (heartbeat + activity
//      events), so no stale/possibly-hung badge can fire under the frozen
//      clock (settings.py STALE 60 s / STALL 300 s);
//   5. the selected R1 root is COMPACT (root + 5 leaf children) so its card
//      stays centered for desktop/mobile tap; the displaced subtrees moved to
//      R2 (deep chain, 4 new depth-3 leaves) and R3 (wide root, 6 new
//      depth-2 grandchildren). 63 nodes kept; max depth 4 kept; widest >= 9
//      kept (R3 direct children unchanged);
//   6. claims are NOT producer data: no fabricated claim/owner/rev in events
//      or node records. The only grounded claim fact is F's real-server
//      management claim of selectedId as ana (free rev0 -> rev1), recorded in
//      expected.claims; all other identities stay unclaimed;
//   7. conversationId is the UUID suffix; the TRUE canonical node id on SQL
//      is canvas:<uuid> (selectedCanonicalNodeId);
//   8. the unused history-simulation API (historyFor/legacyHistoryFor/
//      fixtureEventIndex — including its ambiguous M2 clock labelling) was
//      REMOVED: actual data proofs consume `events` directly;
//   9. expected.perNode is now FOLDED FROM THE PRODUCER EVENTS with the exact
//      reducer clock rule (per field, greatest t wins; labels and the
//      used-with-input clock skip per ingestion.py::ingest), so idle/paused/
//      running finals reflect what BOTH reducers actually compute;
//  10. the first visible agent (agent:r1-a1) carries a NONTRIVIAL context
//      fill (42% of capacity used) via a deterministic usage override.
//  11. REAL-3 producer/fact parity: contact/progress are LIVENESS clocks and
//      are emitted ONLY for active (running/waiting) nodes (fresh contact =
//      frozenNow-5.25, progress = frozenNow-60.5); inactive nodes carry
//      NEITHER field on ANY event (including the tool error), so the folded
//      perNode.contact/progress facts are exactly undefined for them — the
//      r4-a2 "folded contact mismatch" class of failure is impossible by
//      construction. Emission instants stay strictly distinct per node and
//      the fold/order asserts remain explicit (never weakened).
//  12. REAL-5 branching under the selected root: r2's first real gate showed
//      R1's 5 bare leaves flatten ALL branching at default/130% (2 columns
//      where the layout needs 3). Two EXISTING R3 grandchild extras were
//      REPARENTED + RENAMED under session:r1-s3 (small fractional offsets):
//      agent:r1-s3-a1 (finished, explicit Unicode assignment leading
//      検証 🌲) and session:r1-s3-s1 (idle, no own assignment — inherits the
//      selected root canvas title). R1 keeps 5 direct children, exactly one
//      (r1-s3) with 2 nested children → 6 leaves, 8 subtree nodes; nested
//      siblings stay fully visible through default and 130% zoom. 63 nodes,
//      max depth 4, widest >= 9 all preserved. Also REAL-5: expected.perNode
//      reports the FAILED activity as the ACTUAL projected "idle" (Python
//      snapshot.py _failed rule sends idle; raw producer absence is fine).
//      No test/assertion was reduced.
//
// WIRE-EQUIVALENCE FACTS (both reducers), unchanged from REAL-1:
//   - canvas ids are canvas:<canonical-lowercase-uuid> with matching
//     `conversation` (ingestion.py validate + core ConversationShape);
//     workspace is the authorized synthetic "oak" (no maple scope).
//   - every t is finite, positive, and a binary-exact multiple of 1/8;
//     per-node event times are strictly distinct (deterministic clocks).
//   - `used` is never in the same event as `input` (ingestion.py clock skip +
//     snapshot.py pop); usage splits into two events per node.
//   - labels (tool_label/activity_summary) ride only activity/turn/tool
//     error steps, 1..240 code points (LabelKind / HISTORY_DETAILS parity).
//   - step events carry call-branch source_ref on NON-canvas nodes only.
//   - the failed root carries the closed {failure_code, failure_reason,
//     outcome_id} diagnostic (REASONS["timeout"] exact text; 64-hex digest).
//   - ids unique, 1..256 chars, charset [A-Za-z0-9._:-].
//   - canvas roots: turn{running} opens the run interval; closed roots
//     close it at outcome (run_seconds 3.625); the running root keeps it
//     open (run_seconds = frozenNow - turnT) per snapshot.py canvas_run_times.
import assert from "node:assert/strict";
import { createHash } from "node:crypto";

// ---------------------------------------------------------------------------
// Constants (deterministic; canonical lowercase UUIDs; frozen fractional clock).
// ---------------------------------------------------------------------------
export const REAL_FIXTURE_SEED = 20261224;
/** 2026-12-24T09:30:00.375Z — the ONE known frozen clock WITH a fractional
 *  component. Year 2026 — the r16 "year 58953" regression is a hard negative
 *  in expected.clock. */
export const REAL_FROZEN_NOW_SECONDS = 1798104600.375;
/** Authorized synthetic workspace (e2e M2 oak convention). */
export const REAL_WORKSPACE = "oak";
/** The canonical oak legacy root conversation from e2e/harness/ingest.mjs. */
export const OAK_CONVERSATION_ID = "3f2b7c9e-1a4d-4e8b-9c2f-6d8a1e3b5c7d";

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const NODE_ID_RE = /^(canvas|session|agent):[A-Za-z0-9._:-]{1,180}$/;
const EVENT_ID_RE = /^[A-Za-z0-9._:-]{1,256}$/;
const DIGEST_RE = /^[a-f0-9]{64}$/;

const digestOf = (ch) => ch.repeat(64);
const OUTCOME_DIGEST = "9e3779b97f4a7c15".repeat(4); // 64 lowercase hex chars

const KINDS = new Set([
  "step", "create", "turn", "outcome", "activity", "coordination", "wait timing",
  "heartbeat", "usage", "tool error", "tool diagnostic", "link", "metadata", "diagnostic",
]);
/** Kinds the reducers apply to the node clocks (ingestion.py::ingest skips
 *  step/diagnostic/tool diagnostic/wait timing BEFORE the node update). */
const NODE_CLOCK_KINDS = new Set([
  "create", "turn", "outcome", "activity", "coordination", "heartbeat", "usage",
  "tool error", "link", "metadata",
]);
const STATES = new Set(["running", "waiting", "finished", "failed", "idle", "paused"]);
const ACTIVITIES = new Set(["thinking", "tool", "writing", "reading", "web search", "waiting", "idle"]);
const STEP_KINDS = new Set(["user message", "agent response", "tool action", "tool result"]);
const METADATA_FIELDS = new Set([
  "model", "workspace", "branch", "worktree", "revision", "git_observed_at", "summary",
]);
const DATA_FIELDS = new Set([
  ...METADATA_FIELDS,
  "parent", "profile", "assignment", "state", "activity", "contact", "progress",
  "conversation", "archived", "input", "output", "used", "capacity",
  "read_seconds", "tokens_per_second",
]);
const LABEL_KINDS = new Set(["activity", "turn", "tool error"]);
const NUMERIC_FIELDS = new Set([
  "input", "output", "used", "capacity", "progress", "contact", "read_seconds",
  "tokens_per_second",
]);
const HISTORY_DETAILS = new Set(["activity_summary", "tool_label"]);

// Title-matrix assignments (legacy state.js context()/canvasTitleLabel/name()).
const HUMAN_ASSIGNMENT = "Re-check the pending changes and reviewer feedback before the next release";
const PREVIEW_ASSIGNMENT = "Replay the frozen-clock parity sweep across the deep chain and compare every recorded difference\u2026";
const UNICODE_ASSIGNMENT = "検証とリーゲーム \u{1F332} \u2014 Unicode キャンバスタイトル \u2014 検査カバレッジと長いタイトルのフォールバック";
const LONG_UNIT = "Long canvas title under parity review. "; // 39 code points
const LONG_ASSIGNMENT = LONG_UNIT.repeat(12) + "end"; // 471 code points (<= 500)
const SUMMARY_R1_S2 = "Verification suite completed with recorded synthetic evidence";
const AGENT_ASSIGNMENT_R1_A1 = "Triage the overnight ingest backlog and replan the failed batches";
// REAL-5 nested agent assignment: leading 検証 🌲, then the title.
const NESTED_AGENT_ASSIGNMENT = "検証 \u{1F332} Nested agent title \u2014 deep-branch coverage under the selected root";
const FAILED_DIAGNOSTIC = {
  failure_code: "timeout",
  // EXACT REASONS["timeout"] text from darkforest/events/failure_details.py.
  failure_reason: "The request timed out.",
  outcome_id: OUTCOME_DIGEST,
};

/** Legacy status strings (state.js `outcomes`) — the rendered card text. */
export const LEGACY_STATUS_TEXT = Object.freeze({
  finished: "Finished",
  running: "In progress",
  waiting: "Waiting for approval",
  paused: "Paused",
  idle: "Idle",
  failed: "Failed",
  unknown: "Not reported",
});

// ---------------------------------------------------------------------------
// Fixed instants (seconds after born; binary-exact multiples of 1/8; all
// distinct per node so every reducer clock resolves deterministically).
// ---------------------------------------------------------------------------
const T_CREATE = 0;
const T_TURN = 0.125;
const ACTIVITY_OFFSETS = [0.375, 0.625, 0.875, 1.125, 1.375, 1.625];
const T_HEARTBEAT_ROOT = 1.875;
const T_USAGE_A = 1.5;
const T_USAGE_B = 2.25;
const T_STEP_A = 2.75;
const T_STEP_B = 3.25;
const T_TOOL_ERROR = 3.9;
const T_OUTCOME = 3.75;
const T_METADATA = 4.0;
const T_METADATA_ROOT = 2.0;
const T_DIAGNOSTIC = 4.25;

// Selected root (r1) rich history: 6 activity events ending on "reading"
// (the card's reported activity), plus metadata; 10 distinct rows total.
const ROOT_ACTIVITY_SERIES = {
  r1: ["thinking", "tool", "writing", "web search", "idle", "reading"],
  r2: ["thinking"],
  r3: ["writing"],
  r4: [], // failed root: no reported activity (badge carries the failure)
  r5: ["tool"],
  r6: ["reading"],
};

// Nontrivial context fill for the FIRST VISIBLE agent (42% of capacity used).
const USAGE_OVERRIDES = {
  "agent:r1-a1": { capacity: 200000, used: 84000 },
};

// ---------------------------------------------------------------------------
// The fixed 63-node structural plan (hand-counted; fail-closed asserts).
// REAL-2: R1 (selected) is COMPACT — root + 5 LEAF children (6 nodes) so the
// card stays centered for desktop + mobile tap. The displaced subtrees moved
// to R2 (4 new depth-3 leaves under r2-d2) and R3 (6 new depth-2
// grandchildren under r3-c4/r3-c6/r3-c8).
//   roots: 6; descendants per root:
//   R1 oak (selected, human assignment, rich history):  7 descendants
//     (5 direct children — R1 retains them all; exactly one, r1-s3, carries
//      2 nested REAL-5 children; 6 leaves total in the subtree)
//   R2 deep chain (ellipsis preview) + moved leaves:   11 descendants
//   R3 wide root (NO assignment -> UUID fallbacks):    23 descendants
//     (9 direct children — widest branch; + 14 grandchildren after the
//      REAL-5 reparenting of r3-c9-a1 -> r1-s3-a1 and r3-c8-s1 -> r1-s3-s1)
//   R4 failed root (+ diagnostic):                      6 descendants
//   R5 running root (Unicode assignment):               5 descendants
//   R6 paused root (long assignment):                   5 descendants
//   total = 6 roots + 57 descendants = 63. Max depth 4 (R2 chain); widest
//   branch 9 (R3). Nested R1 children sit at depth 2 (max depth unchanged).
// `delta` = seconds after the parent's born (multiples of 1/8).
// ---------------------------------------------------------------------------
const ROOT_SPECS = [
  {
    slug: "r1", uuid: OAK_CONVERSATION_ID, age: 900.5,
    state: "finished", activity: "reading", assignment: HUMAN_ASSIGNMENT,
  },
  {
    slug: "r2", uuid: "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d", age: 2400.25,
    state: "finished", activity: "thinking", assignment: PREVIEW_ASSIGNMENT,
  },
  {
    slug: "r3", uuid: "b2c3d4e5-f6a7-4b8c-9d0e-1f2a3b4c5d6e", age: 5400.75,
    state: "finished", activity: "writing", assignment: null, // UUID fallback case
  },
  {
    slug: "r4", uuid: "c3d4e5f6-a7b8-4c9d-0e1f-2a3b4c5d6e7f", age: 12600.125,
    state: "failed", activity: null,
    assignment: "Prepare the rollback runbook dry run against staging data",
  },
  {
    slug: "r5", uuid: "d4e5f6a7-b8c9-4d0e-1f2a-3b4c5d6e7f80", age: 1800.625,
    state: "running", activity: "tool", assignment: UNICODE_ASSIGNMENT,
  },
  {
    slug: "r6", uuid: "e5f6a7b8-c9d0-4e1f-2a3b-4c5d6e7f8091", age: 3600.375,
    state: "paused", activity: "reading", assignment: LONG_ASSIGNMENT,
  },
];

const CHILD_SPECS = {
  // COMPACT selected root: 5 leaf children (first visible session r1-s1,
  // first visible agent r1-a1 with the agent assignment + nontrivial fill;
  // recorded summary r1-s2; waiting r1-a2; inherited-title leaf r1-s3).
  r1: [
    { id: "r1-s1", kind: "session", delta: 120.5, state: "finished", activity: "thinking" },
    { id: "r1-a1", kind: "agent", delta: 110.25, state: "finished", activity: "tool",
      assignment: AGENT_ASSIGNMENT_R1_A1 },
    { id: "r1-s2", kind: "session", delta: 100.75, state: "finished", activity: "writing",
      summary: SUMMARY_R1_S2 },
    { id: "r1-a2", kind: "agent", delta: 90.5, state: "waiting", activity: "waiting" },
    {
      id: "r1-s3", kind: "session", delta: 80.125, state: "finished", activity: "reading",
      children: [
        // REAL-5: reparented + renamed from an R3 grandchild extra (was
        // r3-c9-a1). First nested agent: explicit Unicode assignment
        // (leading 検証 🌲), finished status, small fractional offset.
        { id: "r1-s3-a1", kind: "agent", delta: 40.25, state: "finished", activity: "reading",
          assignment: NESTED_AGENT_ASSIGNMENT },
        // REAL-5: reparented + renamed from an R3 grandchild extra (was
        // r3-c8-s1). Second nested session: idle status for variety; NO own
        // assignment — it inherits the selected root canvas title.
        { id: "r1-s3-s1", kind: "session", delta: 44.5, state: "idle", activity: "idle" },
      ],
    },
  ],
  r2: [
    {
      id: "r2-d1", kind: "session", delta: 120.25, state: "finished", activity: "thinking",
      children: [
        {
          id: "r2-d2", kind: "agent", delta: 180.5, state: "finished", activity: "reading",
          children: [
            { id: "r2-d2-a1", kind: "session", delta: 80.5, state: "finished", activity: "writing" },
            // Moved from the old R1 subtree (REAL-2 compaction).
            { id: "r2-d2-s2", kind: "session", delta: 84.25, state: "finished", activity: "reading" },
            { id: "r2-d2-a2", kind: "agent", delta: 88.125, state: "finished", activity: "thinking" },
            { id: "r2-d2-s3", kind: "session", delta: 92.375, state: "idle", activity: "idle" },
            { id: "r2-d2-a3", kind: "agent", delta: 96.5, state: "finished", activity: "writing" },
            {
              id: "r2-d3", kind: "session", delta: 240.75, state: "finished", activity: "tool",
              children: [
                { id: "r2-d3-a1", kind: "agent", delta: 90.125, state: "finished", activity: "reading" },
                { id: "r2-d3-s1", kind: "session", delta: 95.25, state: "finished", activity: "thinking" },
                { id: "r2-d4", kind: "agent", delta: 300.125, state: "paused", activity: null },
              ],
            },
          ],
        },
      ],
    },
  ],
  r3: [
    {
      id: "r3-c1", kind: "session", delta: 190.5, state: "finished", activity: "thinking",
      children: [
        { id: "r3-c1-a1", kind: "agent", delta: 60.25, state: "finished", activity: "reading" },
        { id: "r3-c1-s1", kind: "session", delta: 64.5, state: "finished", activity: "writing" },
        { id: "r3-c1-a2", kind: "agent", delta: 68.75, state: "finished", activity: "tool" },
      ],
    },
    {
      id: "r3-c2", kind: "session", delta: 180.25, state: "finished", activity: "writing",
      children: [
        { id: "r3-c2-a1", kind: "agent", delta: 55.125, state: "finished", activity: "reading" },
        { id: "r3-c2-s1", kind: "session", delta: 58.375, state: "idle", activity: "idle" },
      ],
    },
    {
      id: "r3-c3", kind: "session", delta: 170.625, state: "finished", activity: "reading",
      children: [
        { id: "r3-c3-a1", kind: "agent", delta: 50.5, state: "finished", activity: "thinking" },
        { id: "r3-c3-s1", kind: "session", delta: 52.75, state: "finished", activity: "web search" },
      ],
    },
    {
      id: "r3-c4", kind: "agent", delta: 160.875, state: "finished", activity: "tool",
      children: [
        // Moved from the old R1 subtree (REAL-2 compaction).
        { id: "r3-c4-a1", kind: "agent", delta: 48.25, state: "finished", activity: "reading" },
        { id: "r3-c4-s1", kind: "session", delta: 51.5, state: "finished", activity: "writing" },
      ],
    },
    { id: "r3-c5", kind: "session", delta: 150.5, state: "finished", activity: "thinking",
      children: [
        { id: "r3-c5-a1", kind: "agent", delta: 47.25, state: "finished", activity: "reading" },
      ],
    },
    {
      id: "r3-c6", kind: "agent", delta: 140.25, state: "finished", activity: "reading",
      children: [
        // Moved from the old R1 subtree (REAL-2 compaction).
        { id: "r3-c6-a1", kind: "agent", delta: 44.125, state: "idle", activity: "idle" },
        { id: "r3-c6-s1", kind: "session", delta: 46.875, state: "finished", activity: "thinking" },
      ],
    },
    {
      id: "r3-c7", kind: "session", delta: 130.75, state: "finished", activity: "writing",
      children: [
        { id: "r3-c7-a1", kind: "agent", delta: 45.125, state: "finished", activity: "tool" },
      ],
    },
    {
      id: "r3-c8", kind: "agent", delta: 120.375, state: "finished", activity: "thinking",
      children: [
        // Moved from the old R1 subtree (REAL-2 compaction). REAL-5:
        // r3-c8-s1 was reparented + renamed under session:r1-s3.
        { id: "r3-c8-a1", kind: "agent", delta: 42.5, state: "paused", activity: null },
      ],
    },
    // REAL-5: r3-c9 is a leaf again — r3-c9-a1 was reparented + renamed
    // under session:r1-s3 (agent:r1-s3-a1). Depth/widest invariants hold.
    { id: "r3-c9", kind: "session", delta: 110.125, state: "finished", activity: "reading" },
  ],
  r4: [
    {
      id: "r4-s1", kind: "session", delta: 150.25, state: "finished", activity: "tool",
      toolError: true, steps: 1,
      children: [
        { id: "r4-s1-a1", kind: "agent", delta: 60.5, state: "finished", activity: "reading" },
        { id: "r4-s1-s1", kind: "session", delta: 66.75, state: "finished", activity: "writing" },
      ],
    },
    { id: "r4-a1", kind: "agent", delta: 140.5, state: "finished", activity: "thinking" },
    { id: "r4-s2", kind: "session", delta: 130.125, state: "finished", activity: "reading" },
    { id: "r4-a2", kind: "agent", delta: 120.875, state: "idle", activity: "idle" },
  ],
  r5: [
    { id: "r5-s1", kind: "session", delta: 120.5, state: "running", activity: "reading" },
    {
      id: "r5-a1", kind: "agent", delta: 110.25, state: "waiting", activity: "waiting",
      children: [
        { id: "r5-a1-s1", kind: "session", delta: 55.5, state: "idle", activity: "idle" },
        { id: "r5-a1-a1", kind: "agent", delta: 58.75, state: "running", activity: "thinking" },
      ],
    },
    { id: "r5-s2", kind: "session", delta: 100.125, state: "finished", activity: "writing" },
  ],
  r6: [
    {
      id: "r6-s1", kind: "session", delta: 110.5, state: "finished", activity: "thinking",
      children: [
        { id: "r6-s1-a1", kind: "agent", delta: 50.25, state: "finished", activity: "reading" },
        { id: "r6-s1-s1", kind: "session", delta: 54.625, state: "finished", activity: "tool" },
      ],
    },
    {
      id: "r6-a1", kind: "agent", delta: 100.125, state: "idle", activity: "idle",
      children: [
        { id: "r6-a1-a1", kind: "session", delta: 45.375, state: "finished", activity: "writing" },
      ],
    },
  ],
};

// ---------------------------------------------------------------------------
// Event builder (deterministic; unique ids; strictly distinct per-node times).
// ---------------------------------------------------------------------------
let eventSeq = 0;
function ev(node, t, kind, data, extra = {}) {
  eventSeq += 1;
  const id = `m6real-e${String(eventSeq).padStart(4, "0")}-${kind.replace(/ /g, "-")}`;
  assert.ok(EVENT_ID_RE.test(id) && id.length <= 256, `bad synthetic event id ${id}`);
  assert.ok(KINDS.has(kind), `unknown kind ${kind}`);
  assert.ok(Number.isFinite(t) && t > 0, `bad t ${t} on ${node}`);
  return { id, node, t, kind, data, ...extra };
}

/** Usage values: deterministic integer facts keyed by node index. */
function usageFor(idx) {
  const capacity = [128000, 200000, 400000, 1000000][idx % 4];
  return {
    input: 2000 + ((idx * 997) % 118000),
    output: 200 + ((idx * 131) % 14800),
    used: 5000 + ((idx * 7919) % (capacity - 5000)),
    capacity,
    tokens_per_second: 20 + (idx % 100),
    read_seconds: 1 + ((idx * 37) % 600),
  };
}

function emitRootEvents(node, rspec) {
  const events = [];
  const frozenNow = node.frozenNow;
  const active = rspec.state === "running" || rspec.state === "waiting";
  const createData = { conversation: rspec.uuid, workspace: REAL_WORKSPACE };
  if (rspec.assignment !== null && rspec.assignment !== undefined) {
    createData.assignment = rspec.assignment;
  }
  events.push(ev(node.id, node.born + T_CREATE, "create", createData));
  events.push(ev(node.id, node.born + T_TURN, "turn", { state: "running" }));
  // REAL-2/REAL-3: roots emit REAL activity events. The selected root ends
  // on "reading"; progress is a LIVENESS clock and rides ONLY active roots
  // (running/waiting) — inactive roots carry activity without progress, so
  // the folded facts stay exactly undefined for them.
  const series = ROOT_ACTIVITY_SERIES[rspec.slug] ?? [];
  series.forEach((activity, i) => {
    const offset = ACTIVITY_OFFSETS[i];
    const activityData = { activity };
    if (active) activityData.progress = frozenNow - 60.5;
    events.push(ev(node.id, node.born + offset, "activity", activityData));
  });
  // REAL-2: active roots carry a fresh contact heartbeat (STALE guard);
  // inactive roots carry NO contact clock at all.
  if (active) {
    events.push(ev(node.id, node.born + T_HEARTBEAT_ROOT, "heartbeat", {
      contact: frozenNow - 5.25,
    }));
  }
  // Selected root rich history: one metadata row before the final outcome.
  if (rspec.slug === "r1") {
    events.push(ev(node.id, node.born + T_METADATA_ROOT, "metadata", {
      model: "synthetic-model", branch: "synthetic-branch",
    }));
  }
  // The RUNNING root keeps its run interval open (no outcome): snapshot.py
  // canvas_run_times leaves it running until `now`.
  if (rspec.state !== "running") {
    events.push(ev(node.id, node.born + T_OUTCOME, "outcome", { state: rspec.state }));
  }
  if (rspec.state === "failed") {
    events.push(ev(node.id, node.born + T_DIAGNOSTIC, "diagnostic", { ...FAILED_DIAGNOSTIC }));
  }
  return events;
}

function emitNodeEvents(node, spec, usage) {
  const events = [];
  const frozenNow = node.frozenNow;
  const active = spec.state === "running" || spec.state === "waiting";
  const activity = spec.activity ?? null;

  // REAL-3 producer/fact parity: contact/progress are LIVENESS clocks and
  // are emitted ONLY for active (running/waiting) nodes, inside the frozen
  // window (STALE 60 s / STALL 300 s). Inactive nodes carry NEITHER field,
  // so the folded facts (perNode.contact/progress) are exactly undefined.
  const usageAData = { input: usage.input, output: usage.output };
  if (active) usageAData.contact = frozenNow - 5.25;
  const activityData = { activity };
  if (active) activityData.progress = frozenNow - 60.5;

  // REAL-2: the assignment rides the ACTUAL create event (REAL-1 dropped it).
  const createData = { parent: spec.parent };
  if (spec.assignment !== undefined && spec.assignment !== null) {
    createData.assignment = spec.assignment;
  }
  events.push(ev(node.id, node.born + T_CREATE, "create", createData));
  events.push(ev(node.id, node.born + T_TURN, "turn", { state: "running" }));
  if (activity !== null) {
    events.push(ev(node.id, node.born + T_CREATE + 0.375, "activity", { ...activityData }));
  }
  events.push(ev(node.id, node.born + T_USAGE_A, "usage", usageAData));
  events.push(ev(node.id, node.born + T_USAGE_B, "usage", {
    used: usage.used, capacity: usage.capacity,
    tokens_per_second: usage.tokens_per_second, read_seconds: usage.read_seconds,
  }));
  const steps = spec.steps ?? 0;
  for (let s = 0; s < steps; s++) {
    events.push(ev(node.id, node.born + (s === 0 ? T_STEP_A : T_STEP_B), "step", {
      step: "tool action", tool_label: "Bash",
    }, {
      // Call-branch source_ref: NON-canvas node only; 64-hex call key.
      source_ref: { scope: "tool", call_key: digestOf(s === 0 ? "a" : "b") },
    }));
  }
  if (spec.toolError) {
    // REAL-3: no progress clock on a finished node — the tool error carries
    // the label only (liveness fields stay active-only).
    events.push(ev(node.id, node.born + T_TOOL_ERROR, "tool error", {
      tool_label: "Bash",
    }));
  }
  events.push(ev(node.id, node.born + T_OUTCOME, "outcome", { state: spec.state }));
  if (spec.summary !== undefined && spec.summary !== null) {
    events.push(ev(node.id, node.born + T_METADATA, "metadata", { summary: spec.summary }));
  }
  return events;
}

// ---------------------------------------------------------------------------
// Legacy title matrix (darkforest/web/static/js/state.js context()/name()).
// Reproduced here so expected carries the EXACT facts K must see rendered.
// ---------------------------------------------------------------------------
const TYPES = { canvas: "Canvas", session: "Session", agent: "Agent" };
function legacyName(node) {
  return TYPES[node.kind] + " \u00b7 " + node.id.split(":").pop().slice(0, 12);
}
function canvasTitleLabel(title) {
  return /(?:\.{3}|\u2026)\s*$/.test(title) ? "Canvas title preview" : "Canvas title";
}
function ownerCanvas(nodesById, node) {
  const seen = new Set();
  let cur = node;
  while (cur && !seen.has(cur.id)) {
    seen.add(cur.id);
    if (cur.kind === "canvas") return cur;
    cur = nodesById.get(cur.parent);
  }
  return null;
}
/** context(n).summary (state.js): the card title ladder. */
export function legacyTitleFor(nodesById, nodeId) {
  const n = nodesById.get(nodeId);
  assert.ok(n, `unknown node ${nodeId}`);
  const canvas = ownerCanvas(nodesById, n);
  let label; let text; let source;
  if (n.summary) {
    label = "Recorded summary"; text = n.summary; source = "recorded-summary";
  } else if (n.assignment && n.kind === "agent") {
    label = "Agent assignment"; text = n.assignment; source = "agent-assignment";
  } else if (canvas && canvas.assignment) {
    label = canvasTitleLabel(canvas.assignment); text = canvas.assignment;
    source = label === "Canvas title preview" ? "canvas-title-preview" : "canvas-title";
  } else {
    label = "Summary"; text = null; source = "unavailable";
  }
  // forest.js: title = summary[1] === "Unavailable" ? name(n) : summary[1]
  const cardTitle = source === "unavailable" ? legacyName(n) : text;
  return { label, text, source, cardTitle, fallbackName: legacyName(n) };
}
// ---------------------------------------------------------------------------
// Reducer clock fold: the EXACT rule both reducers apply (ingestion.py
// ::ingest / core IngestProjection): per field, the event with the greatest
// t carrying that field wins; HISTORY_DETAILS labels never enter clocks;
// `used` is skipped when `input` is present in the SAME event; node-clock
// kinds only (step/diagnostic/tool diagnostic/wait timing are skipped).
// Per-node times are strictly distinct, so there are never ties.
// ---------------------------------------------------------------------------
function foldNodeClocks(nodeEvents) {
  const props = new Map(); // field -> { t, value }
  let born = null;
  for (const e of nodeEvents) {
    if (!NODE_CLOCK_KINDS.has(e.kind)) continue;
    if (born === null || e.t < born) born = e.t;
    for (const [key, value] of Object.entries(e.data)) {
      if (HISTORY_DETAILS.has(key)) continue;
      if (key === "used" && Object.prototype.hasOwnProperty.call(e.data, "input")) continue;
      const prev = props.get(key);
      if (!prev || e.t > prev.t) props.set(key, { t: e.t, value });
    }
  }
  return { born, props };
}

function foldedValue(fold, key) {
  const hit = fold.props.get(key);
  return hit ? hit.value : undefined;
}

// ---------------------------------------------------------------------------
// buildRealFixture — pure function of ({seed, nowSeconds}).
// ---------------------------------------------------------------------------
export function buildRealFixture({ seed = REAL_FIXTURE_SEED, nowSeconds = REAL_FROZEN_NOW_SECONDS } = {}) {
  assert.ok(Number.isInteger(seed) && seed >= 0, "seed must be a non-negative integer");
  assert.ok(Number.isFinite(nowSeconds) && nowSeconds > 0, "nowSeconds must be finite and positive");
  eventSeq = 0;

  const nodes = [];
  const events = [];

  // Roots first (structural order; born sorting happens at the end).
  ROOT_SPECS.forEach((rspec) => {
    const node = {
      id: `canvas:${rspec.uuid}`, kind: "canvas", parent: null, born: nowSeconds - rspec.age,
      state: rspec.state,
      activity: rspec.activity,
      badge: rspec.state === "failed" ? "confirmed error" : null,
      assignment: rspec.assignment,
      summary: null,
      workspace: REAL_WORKSPACE,
      conversation: rspec.uuid,
      // Claims are NOT producer data (REAL-2): no claim/owner/rev on the
      // wire; the only grounded claim is F's real-server management claim,
      // recorded in expected.claims.
      claim: null,
      topLevelCanvas: true,
      used: null, capacity: null, input: null, output: null,
      tokens_per_second: null, read_seconds: null,
      runSeconds: null, // filled below (canvas-only, RunClockFacts)
      depth: 0,
      frozenNow: nowSeconds,
    };
    nodes.push(node);
    events.push(...emitRootEvents(node, rspec));
  });

  // Descendants (depth-first through the nested spec tree).
  function walk(parentNode, parentBorn, childSpecs, depth) {
    for (const childSpec of childSpecs) {
      const id = `${childSpec.kind}:${childSpec.id}`;
      const born = parentBorn + childSpec.delta;
      assert.ok(born > parentBorn && born <= nowSeconds - 30,
        `child born outside the strict window: ${id}`);
      const idx = nodes.length;
      const usage = usageFor(idx);
      const override = USAGE_OVERRIDES[id];
      if (override) {
        usage.capacity = override.capacity;
        usage.used = override.used;
      }
      const node = {
        id, kind: childSpec.kind, parent: parentNode.id, born,
        state: childSpec.state,
        activity: childSpec.activity ?? null,
        badge: childSpec.state === "failed" ? "confirmed error" : null,
        assignment: childSpec.assignment ?? null,
        summary: childSpec.summary ?? null,
        workspace: null, conversation: null, claim: null, topLevelCanvas: false,
        used: usage.used, capacity: usage.capacity,
        input: usage.input, output: usage.output,
        tokens_per_second: usage.tokens_per_second, read_seconds: usage.read_seconds,
        runSeconds: null,
        depth,
        frozenNow: nowSeconds,
      };
      nodes.push(node);
      events.push(...emitNodeEvents(node, { ...childSpec, parent: parentNode.id, frozenNow: nowSeconds }, usage));
      walk(node, born, childSpec.children ?? [], depth + 1);
    }
  }
  for (const rspec of ROOT_SPECS) {
    walk(nodes.find((n) => n.id === `canvas:${rspec.uuid}`),
      nowSeconds - rspec.age, CHILD_SPECS[rspec.slug] ?? [], 1);
  }

  // Canvas run-interval facts (snapshot.py canvas_run_times): closed roots
  // run turn->outcome = T_OUTCOME - T_TURN = 3.625 s; the running root keeps
  // the interval open until the frozen clock.
  for (const n of nodes) {
    if (n.kind !== "canvas") continue;
    if (n.state === "running") n.runSeconds = nowSeconds - (n.born + T_TURN);
    else n.runSeconds = T_OUTCOME - T_TURN;
  }

  // Deterministic sort: born asc, id asc (fixture.mjs convention).
  nodes.sort((a, b) => a.born - b.born || a.id.localeCompare(b.id));
  const nodesById = new Map(nodes.map((n) => [n.id, n]));
  // The canonical node facts must NOT leak the build-only frozenNow field.
  for (const n of nodes) delete n.frozenNow;

  // Per-node event index (fold source; NOT a simulation API — expected and
  // asserts read it, proofs consume `events` directly).
  const eventsByNode = new Map();
  for (const e of events) {
    if (!eventsByNode.has(e.node)) eventsByNode.set(e.node, []);
    eventsByNode.get(e.node).push(e);
  }

  // Selected root: R1 (oak) — the newest-born root (all severities equal),
  // so it is the deterministic FIRST VISIBLE canvas on both frontends; its
  // newest child is a session (r1-s1) and the next an agent (r1-a1).
  const selectedId = `canvas:${OAK_CONVERSATION_ID}`;
  const conversationId = OAK_CONVERSATION_ID;
  const selectedCanonicalNodeId = selectedId; // canvas:<uuid> — SQL node id
  assert.ok(nodesById.has(selectedId), "selected root missing");
  const r1Children = nodes.filter((n) => n.parent === selectedId)
    .sort((a, b) => b.born - a.born || a.id.localeCompare(b.id));
  const firstVisibleSession = r1Children.find((n) => n.kind === "session");
  const firstVisibleAgent = r1Children.find((n) => n.kind === "agent");
  assert.equal(r1Children.length, 5, "selected root must keep exactly 5 direct children (REAL-5)");
  const nestedParent = r1Children.find((c) => nodes.some((n) => n.parent === c.id));
  assert.equal(nestedParent?.id, "session:r1-s3",
    "exactly one direct child (r1-s3) may carry children (REAL-5)");
  const nestedKids = nodes.filter((n) => n.parent === "session:r1-s3");
  assert.equal(nestedKids.length, 2, "r1-s3 must carry exactly 2 nested children (REAL-5)");
  const r1LeafCount = r1Children.filter((c) => c.id !== "session:r1-s3").length + nestedKids.length;
  assert.equal(r1LeafCount, 6, "selected subtree must have exactly 6 leaves (REAL-5)");

  // Rewrite DFS order (severity DESC, born DESC, id ASC) slot 0 fact.
  const childrenOf = new Map();
  for (const n of nodes) {
    if (n.parent !== null) {
      if (!childrenOf.has(n.parent)) childrenOf.set(n.parent, []);
      childrenOf.get(n.parent).push(n);
    }
  }
  const rewriteOrder = (a, b) => (b.born - a.born) || a.id.localeCompare(b.id);
  const roots = nodes.filter((n) => n.kind === "canvas").sort(rewriteOrder);
  for (const list of childrenOf.values()) list.sort(rewriteOrder);
  let firstSlot = null;
  (function walkOrder(list) {
    for (const n of list) {
      if (firstSlot === null) firstSlot = n.id;
      walkOrder(childrenOf.get(n.id) ?? []);
    }
  })(roots);
  assert.equal(firstSlot, selectedId, "the newest root must be the first visible slot");

  // Expected per-node facts FOLDED FROM THE PRODUCER EVENTS (REAL-2): every
  // fact below is what BOTH reducers compute from `events` — never a spec
  // claim. Fail-closed: the fold must agree with the canonical node record.
  const perNode = {};
  for (const n of nodes) {
    const nodeEvents = eventsByNode.get(n.id) ?? [];
    const fold = foldNodeClocks(nodeEvents);
    const foldedState = foldedValue(fold, "state") ?? "idle"; // snapshot.py default
    const foldedActivity = foldedValue(fold, "activity") ?? null;
    assert.equal(foldedState, n.state, `folded state mismatch on ${n.id}`);
    assert.equal(foldedActivity, n.activity, `folded activity mismatch on ${n.id}`);
    assert.equal(fold.born, n.born, `folded born mismatch on ${n.id}`);
    assert.equal(foldedValue(fold, "parent") ?? null, n.parent, `folded parent mismatch on ${n.id}`);
    if (n.kind === "canvas") {
      assert.equal(foldedValue(fold, "conversation"), n.conversation);
      assert.equal(foldedValue(fold, "workspace"), n.workspace);
      assert.equal(foldedValue(fold, "assignment"), n.assignment ?? undefined);
    } else {
      assert.equal(foldedValue(fold, "assignment"), n.assignment ?? undefined);
      assert.equal(foldedValue(fold, "summary"), n.summary ?? undefined);
      for (const key of ["input", "output", "used", "capacity",
        "tokens_per_second", "read_seconds"]) {
        assert.equal(foldedValue(fold, key), n[key], `folded ${key} mismatch on ${n.id}`);
      }
    }
    assert.equal(foldedValue(fold, "contact"),
      (n.state === "running" || n.state === "waiting") ? nowSeconds - 5.25 : undefined,
      `folded contact mismatch on ${n.id}`);
    // REAL-5 failed projection: Python snapshot.py applies
    // d.update(state="failed", activity="idle") via the _failed rule (our
    // failed outcome clock is newer than the turn clock), so the ACTUAL
    // projected activity of a failed node is "idle" even though the producer
    // never sends an activity event (raw absence is fine; real Python sends
    // idle). expected.perNode reports the PROJECTED value.
    const failedProjection = n.state === "failed";
    const projectedActivity = failedProjection ? "idle" : n.activity;
    if (failedProjection) {
      assert.equal(n.activity, null, `failed node must not report a raw activity: ${n.id}`);
      assert.equal(projectedActivity, "idle", `failed projection must be idle: ${n.id}`);
    }
    const title = legacyTitleFor(nodesById, n.id);
    perNode[n.id] = {
      kind: n.kind, parent: n.parent, born: n.born, depth: n.depth,
      state: n.state, activity: projectedActivity, rawActivity: n.activity,
      activitySource: failedProjection ? "projected-idle (snapshot.py _failed rule)" : "reported",
      badge: n.badge,
      legacyStatusText: LEGACY_STATUS_TEXT[n.state] ?? LEGACY_STATUS_TEXT.unknown,
      contact: foldedValue(fold, "contact") ?? null,
      progress: foldedValue(fold, "progress") ?? null,
      title,
      usage: n.kind === "canvas" ? null : {
        input: n.input, output: n.output, used: n.used, capacity: n.capacity,
        tokens_per_second: n.tokens_per_second, read_seconds: n.read_seconds,
      },
      runSeconds: n.runSeconds,
      eventCount: nodeEvents.length,
    };
  }

  const stateIds = (state) => nodes.filter((n) => n.state === state).map((n) => n.id).sort();
  const eventsSha = createHash("sha256").update(JSON.stringify(events), "utf8").digest("hex");
  const nodesSha = createHash("sha256").update(JSON.stringify(nodes), "utf8").digest("hex");
  const runningRootAge = ROOT_SPECS.find((rs) => rs.state === "running").age;
  const selectedRows = (eventsByNode.get(selectedId) ?? []).length;

  const expected = {
    structure: {
      nodeCount: nodes.length,
      rootCount: ROOT_SPECS.length,
      maxDepth: 4,
      deepestBranch: "r2-d1 -> r2-d2 -> r2-d3 -> r2-d4 (4 levels below the root)",
      widestBranch: 9,
      widestRoot: `canvas:${ROOT_SPECS[2].uuid}`,
      compactSelectedRoot: {
        node: selectedId, directChildren: 5,
        nestedBranch: {
          parent: "session:r1-s3",
          children: ["agent:r1-s3-a1", "session:r1-s3-s1"],
          statuses: { "agent:r1-s3-a1": "finished", "session:r1-s3-s1": "idle" },
        },
        leaves: 6,
        subtreeNodes: 8,
        nestedSiblingVisibility: "fully visible at default AND 130% zoom (REAL-5: 2 nested siblings under r1-s3 restore branching)",
        note: "center-in-viewport + mobile tap (REAL-2 compaction); REAL-5 keeps 5 direct children with exactly one nested branch",
      },
    },
    clock: {
      frozenNowSeconds: nowSeconds,
      fractional: true,
      yearAtNow: new Date(nowSeconds * 1000).getUTCFullYear(), // 2026 (NOT 58953)
      utcIso: "2026-12-24T09:30:00.375Z",
      // Every event t is a multiple of 1/8 (binary-exact): identical JSON
      // round-trip on the strict Scala decoder and Python json.
      allClocksFractional: true,
    },
    workspace: REAL_WORKSPACE,
    selectedId,
    conversationId, // the UUID suffix — the wire `conversation` value
    selectedCanonicalNodeId, // canvas:<uuid> — the TRUE SQL node id
    conversationIdNote: "conversationId is the canonical UUID suffix; on SQL the node id is canvas:<uuid> (selectedCanonicalNodeId)",
    firstVisible: {
      rewriteSlot0: firstSlot, // === selectedId (newest root, severity 0)
      session: firstVisibleSession?.id ?? null,
      agent: firstVisibleAgent?.id ?? null,
    },
    selectedRootHistory: {
      rowCount: selectedRows, // 10 >= the 8..12+ design bound
      minimumRequired: 8,
      finalState: "finished", // last row by t is the Finished outcome
      finalActivity: "reading",
    },
    states: {
      finished: stateIds("finished"),
      running: stateIds("running"),
      waiting: stateIds("waiting"),
      paused: stateIds("paused"),
      idle: stateIds("idle"),
      failed: stateIds("failed"),
      legacyStatusText: { ...LEGACY_STATUS_TEXT },
    },
    titleCases: {
      humanAssignmentCanvas: {
        node: selectedId, label: "Canvas title", text: HUMAN_ASSIGNMENT,
        inheritedByDescendants: true,
      },
      previewEllipsisCanvas: {
        node: `canvas:${ROOT_SPECS[1].uuid}`,
        label: "Canvas title preview", text: PREVIEW_ASSIGNMENT,
      },
      missingAssignmentCanvas: {
        node: `canvas:${ROOT_SPECS[2].uuid}`,
        label: "Summary",
        cardTitle: legacyName(nodesById.get(`canvas:${ROOT_SPECS[2].uuid}`)),
        note: "UUID-prefix fallback name (the r16 'UUID title' negative applies when an assignment EXISTS)",
      },
      unicodeCanvas: {
        node: `canvas:${ROOT_SPECS[4].uuid}`,
        label: "Canvas title", text: UNICODE_ASSIGNMENT,
      },
      longCanvas: {
        node: `canvas:${ROOT_SPECS[5].uuid}`,
        label: "Canvas title", text: LONG_ASSIGNMENT,
        codePointLength: [...LONG_ASSIGNMENT].length,
      },
      recordedSummary: {
        node: "session:r1-s2", label: "Recorded summary", text: SUMMARY_R1_S2,
      },
      agentAssignment: {
        node: "agent:r1-a1", label: "Agent assignment", text: AGENT_ASSIGNMENT_R1_A1,
        onWire: "create event data.assignment (REAL-2 fix)",
      },
      inheritedCanvasTitleSession: {
        node: "session:r1-s3", label: "Canvas title", text: HUMAN_ASSIGNMENT,
        note: "state.js context(): a session's title falls back to the ROOT canvas assignment",
      },
      nestedAgentUnicode: {
        node: "agent:r1-s3-a1", label: "Agent assignment", text: NESTED_AGENT_ASSIGNMENT,
        state: "finished",
        note: "REAL-5: reparented + renamed from an R3 grandchild extra; explicit assignment leading 検証 \u{1F332}",
      },
      nestedSessionInherits: {
        node: "session:r1-s3-s1", label: "Canvas title", text: HUMAN_ASSIGNMENT,
        state: "idle",
        note: "REAL-5: reparented + renamed from an R3 grandchild extra; no own assignment — inherits the selected root canvas title",
      },
      fallbackName: {
        node: "session:r3-c2", cardTitle: legacyName(nodesById.get("session:r3-c2")),
        note: "no summary, no own assignment, root without assignment -> name(n)",
      },
    },
    timeFacts: {
      runSecondsClosedRoots: T_OUTCOME - T_TURN, // 3.625 for every closed root
      runSecondsRunningRoot: runningRootAge - T_TURN, // 1800.5 by construction
      diagnostic: { ...FAILED_DIAGNOSTIC },
      staleGuard: "no stale/possibly-hung badges: active (running/waiting) nodes carry contact = frozenNow-5.25 (heartbeat/usage) and progress = frozenNow-60.5 (activity) — inside STALE 60 s / STALL 300 s (settings.py); inactive nodes carry NO contact/progress clock on any event (REAL-3 parity)",
    },
    // Claims are NOT producer data (REAL-2): nothing on the wire claims any
    // identity. The ONLY grounded claim fact: F claims selectedId as ana on
    // the REAL server through the management path (free rev0 -> rev1).
    claims: {
      producerCarriesClaims: false,
      grounded: [{
        node: selectedId, owner: "ana", claimRev: "1",
        note: "F's real-server management claim of selectedId (free rev0 -> rev1); NOT producer data; all other roots stay unclaimed — no other identities",
      }],
    },
    wire: {
      eventCount: events.length,
      batchSize: 100,
      batchCount: Math.ceil(events.length / 100),
      eventsSha256: eventsSha,
      nodesSha256: nodesSha,
      uniqueEventIds: new Set(events.map((e) => e.id)).size === events.length,
      perNodeDistinctTimes: true, // enforced by assertRealFixtureShape
    },
    perNode,
  };

  // Batches: chunked at the real reporter's batch size (<= the 500 wire bound).
  const batches = [];
  for (let i = 0; i < events.length; i += 100) batches.push(events.slice(i, i + 100));

  const fixture = {
    seed,
    nowSeconds,
    frozenNowSeconds: nowSeconds,
    workspace: REAL_WORKSPACE,
    nodes,
    events,
    batches,
    batchSize: 100,
    selectedId,
    conversationId,
    selectedCanonicalNodeId,
    defaultSelectedNode: () => selectedId,
    producerRecords: () => events,
    expected,
  };
  assertRealFixtureShape(fixture);
  return fixture;
}
// ---------------------------------------------------------------------------
// Fail-closed self-validation (runs inside buildRealFixture; both reducers'
// key rules re-checked statically here — no external execution needed).
// ---------------------------------------------------------------------------
export function assertRealFixtureShape(fixture) {
  const { nodes, events, batches, frozenNowSeconds, selectedId } = fixture;
  assert.equal(nodes.length, 63, `fixture must have exactly 63 nodes (got ${nodes.length})`);
  assert.equal(new Set(nodes.map((n) => n.id)).size, 63, "duplicate node ids");
  const ids = new Set(nodes.map((n) => n.id));
  const byId = new Map(nodes.map((n) => [n.id, n]));

  // Per-node event index (local to this check; proofs consume `events`).
  const eventsByNode = new Map();
  for (const e of events) {
    if (!eventsByNode.has(e.node)) eventsByNode.set(e.node, []);
    eventsByNode.get(e.node).push(e);
  }

  for (const n of nodes) {
    assert.ok(NODE_ID_RE.test(n.id), `bad node id ${n.id}`);
    assert.ok(n.born > 0 && n.born <= frozenNowSeconds - 30, `born window: ${n.id}`);
    assert.ok(STATES.has(n.state), `bad state ${n.state} on ${n.id}`);
    if (n.activity !== null) assert.ok(ACTIVITIES.has(n.activity), `bad activity ${n.activity} on ${n.id}`);
    if (n.parent !== null) assert.ok(ids.has(n.parent), `orphan ${n.id}`);
    assert.equal(n.claim, null, `claims are NOT producer data: ${n.id}`);
    if (n.kind === "canvas") {
      assert.equal(n.parent, null);
      assert.ok(UUID_RE.test(n.conversation), `non-canonical uuid ${n.id}`);
      assert.equal(n.id, `canvas:${n.conversation}`, `conversation/node mismatch ${n.id}`);
      assert.equal(n.workspace, REAL_WORKSPACE);
      for (const key of ["used", "capacity", "input", "output"]) {
        assert.equal(n[key], null, `canvas ${n.id} must not carry ${key}`);
      }
      assert.ok(Number.isFinite(n.runSeconds) && n.runSeconds >= 0, `runSeconds ${n.id}`);
      assert.ok(n.runSeconds <= frozenNowSeconds - n.born, `runSeconds exceeds lifetime ${n.id}`);
    } else {
      assert.equal(n.runSeconds, null, `non-canvas ${n.id} must not carry runSeconds`);
      for (const key of ["input", "output", "used", "capacity"]) {
        assert.ok(Number.isFinite(n[key]) && n[key] >= 0, `bad ${key} on ${n.id}`);
      }
      assert.ok(n.used <= n.capacity, `used > capacity on ${n.id}`);
    }
    if (n.state === "failed") assert.equal(n.badge, "confirmed error", `failed badge ${n.id}`);
    if (typeof n.assignment === "string") {
      assert.ok([...n.assignment].length <= 500, `assignment length ${n.id}`);
    }
  }

  // REAL-2/REAL-5 facts: compact selected root (5 direct children; exactly
  // one — r1-s3 — with 2 nested children; 6 leaves), rich selected history,
  // nontrivial context fill on the first visible agent, nested-agent
  // Unicode assignment, nested-session inheritance.
  const r1Kids = nodes.filter((n) => n.parent === selectedId);
  assert.equal(r1Kids.length, 5, "selected root must have exactly 5 direct children");
  const r1WithKids = r1Kids.filter((kid) => nodes.some((n) => n.parent === kid.id));
  assert.equal(r1WithKids.length, 1, "exactly one direct child may carry children (REAL-5)");
  assert.equal(r1WithKids[0].id, "session:r1-s3", "r1-s3 is the nested parent");
  const r1Nested = nodes.filter((n) => n.parent === "session:r1-s3")
    .sort((a, b) => a.id.localeCompare(b.id));
  assert.equal(r1Nested.length, 2, "r1-s3 must have exactly 2 nested children (REAL-5)");
  assert.equal(r1Kids.filter((k) => k.id !== "session:r1-s3").length + r1Nested.length, 6,
    "selected subtree must have exactly 6 leaves (REAL-5)");
  const nestedAgent = byId.get("agent:r1-s3-a1");
  assert.ok(nestedAgent && nestedAgent.kind === "agent" && nestedAgent.state === "finished",
    "nested agent must exist and be finished (REAL-5)");
  assert.ok(typeof nestedAgent?.assignment === "string"
    && nestedAgent.assignment.startsWith("検証 \u{1F332}"),
    "nested agent assignment must lead with 検証 🌲 (REAL-6: String.startsWith — REAL-5 spread-array bug)");
  const nestedSession = byId.get("session:r1-s3-s1");
  assert.ok(nestedSession && nestedSession.kind === "session"
    && (nestedSession.state === "idle" || nestedSession.state === "paused"),
    "nested session must exist and be idle/paused for status variety (REAL-5)");
  assert.equal(nestedSession?.assignment, null,
    "nested session must have NO own assignment (inherits the root title)");
  const nestedAgentCreate = (eventsByNode.get("agent:r1-s3-a1") ?? [])
    .find((e) => e.kind === "create");
  assert.ok(nestedAgentCreate && nestedAgentCreate.data.assignment === NESTED_AGENT_ASSIGNMENT,
    "the nested agent assignment must ride the ACTUAL create event (REAL-5)");
  const selectedRows = eventsByNode.get(selectedId) ?? [];
  assert.ok(selectedRows.length >= 8, `selected root needs >= 8 history rows (got ${selectedRows.length})`);
  const selectedOutcome = selectedRows.filter((e) => e.kind === "outcome");
  assert.equal(selectedOutcome.length, 1, "selected root must close with exactly one outcome");
  assert.equal(selectedOutcome[0].data.state, "finished", "selected root final state Finished");
  assert.ok(selectedOutcome[0].t === Math.max(...selectedRows.map((e) => e.t)),
    "the Finished outcome must be the LAST selected-root row by t");
  const firstAgent = byId.get("agent:r1-a1");
  assert.ok(firstAgent, "first visible agent missing");
  assert.ok(firstAgent.used > 0 && firstAgent.used < firstAgent.capacity,
    "first visible agent needs a nontrivial context fill");
  assert.ok(firstAgent.used / firstAgent.capacity <= 0.6,
    "first visible agent context fill must stay nontrivial (<= 60% used)");
  const agentCreate = (eventsByNode.get("agent:r1-a1") ?? [])
    .find((e) => e.kind === "create");
  assert.ok(agentCreate && agentCreate.data.assignment === AGENT_ASSIGNMENT_R1_A1,
    "the agent assignment must ride the ACTUAL create event");

  // Depth bound + wide/deep branch + state coverage facts.
  const depthOf = (node) => {
    let d = 0; let cur = node; const seen = new Set();
    while (cur.parent !== null) {
      assert.ok(!seen.has(cur.id), `cycle at ${cur.id}`);
      seen.add(cur.id); d += 1; cur = byId.get(cur.parent);
      assert.ok(d < 10, "depth runaway");
    }
    return d;
  };
  const maxDepth = Math.max(...nodes.map(depthOf));
  assert.equal(maxDepth, 4, `max depth must be 4 (got ${maxDepth})`);
  const widest = Math.max(...ROOT_SPECS.map(
    (rs) => nodes.filter((n) => n.parent === `canvas:${rs.uuid}`).length));
  assert.ok(widest >= 9, `widest branch must be >= 9 (got ${widest})`);
  const stateSet = new Set(nodes.map((n) => n.state));
  for (const s of ["finished", "running", "waiting", "paused", "idle", "failed"]) {
    assert.ok(stateSet.has(s), `state coverage missing: ${s}`);
  }
  assert.equal(fixture.expected.firstVisible.rewriteSlot0, fixture.selectedId,
    "first visible slot must be the selected root");

  // Wire-shape checks (both reducers' rules; fail-closed at build time).
  const seenIds = new Set();
  const perNodeTimes = new Map();
  for (const e of events) {
    assert.ok(!seenIds.has(e.id), `duplicate event id ${e.id}`);
    seenIds.add(e.id);
    assert.ok(EVENT_ID_RE.test(e.id), `event id charset ${e.id}`);
    assert.ok(KINDS.has(e.kind), `kind ${e.kind}`);
    assert.ok(NODE_ID_RE.test(e.node), `node ${e.node}`);
    assert.ok(Number.isFinite(e.t) && e.t > 0, `t ${e.t}`);
    const times = perNodeTimes.get(e.node) ?? new Set();
    assert.ok(!times.has(e.t), `duplicate per-node clock t on ${e.node} (${e.id})`);
    times.add(e.t);
    perNodeTimes.set(e.node, times);

    const d = e.data;
    assert.ok(d && typeof d === "object" && !Array.isArray(d), `data shape ${e.id}`);
    for (const key of Object.keys(e)) {
      assert.ok(["id", "node", "t", "kind", "data", "source_ref", "transcript"].includes(key),
        `unexpected top-level key ${key} on ${e.id}`);
    }
    // Claims are NOT producer data: no claim/owner/rev keys anywhere.
    for (const key of Object.keys(d)) {
      assert.ok(!["claim", "owner", "claimRev", "claim_rev"].includes(key),
        `claim-like key on the wire ${key} (${e.id})`);
    }
    if (e.source_ref !== undefined) {
      const ref = e.source_ref;
      assert.ok(ref && typeof ref === "object" && !Array.isArray(ref), `source_ref shape ${e.id}`);
      if (ref.scope !== undefined) {
        // Call branch: exactly {scope, call_key(, helper_key)}; non-canvas.
        assert.ok(["tool", "helper"].includes(ref.scope), `scope ${ref.scope}`);
        assert.ok(!e.node.startsWith("canvas:"), `call source on canvas ${e.id}`);
        assert.ok(DIGEST_RE.test(ref.call_key), `call_key ${e.id}`);
        const keys = Object.keys(ref).sort();
        assert.deepEqual(keys, ["call_key", "scope"], `call ref keys ${e.id}`);
        if (ref.helper_key !== undefined) assert.ok(DIGEST_RE.test(ref.helper_key), `helper_key ${e.id}`);
      }
    }
    if (e.kind === "step") {
      assert.ok(e.source_ref !== undefined, `step without source_ref ${e.id}`);
      const stripped = { ...d };
      delete stripped.activity_summary; delete stripped.tool_label;
      assert.deepEqual(Object.keys(stripped), ["step"], `step shape ${e.id}`);
      assert.ok(STEP_KINDS.has(stripped.step), `step kind ${e.id}`);
      continue;
    }
    if (e.kind === "diagnostic") {
      assert.deepEqual(Object.keys(d).sort(), ["failure_code", "failure_reason", "outcome_id"].sort());
      assert.equal(d.failure_reason, FAILED_DIAGNOSTIC.failure_reason);
      assert.ok(DIGEST_RE.test(d.outcome_id), `outcome_id ${e.id}`);
      assert.ok(e.node.startsWith("canvas:") || e.node.startsWith("session:"), `diagnostic node ${e.id}`);
      continue;
    }
    // Fields kinds: closed field set + labels only on the four label kinds.
    for (const [key, value] of Object.entries(d)) {
      const isLabel = HISTORY_DETAILS.has(key);
      if (isLabel) {
        assert.ok(LABEL_KINDS.has(e.kind), `label ${key} on kind ${e.kind} (${e.id})`);
        const len = [...value].length; // code points
        assert.ok(len >= 1 && len <= 240, `label length ${key} (${e.id})`);
        continue;
      }
      assert.ok(DATA_FIELDS.has(key), `field ${key} on ${e.id}`);
      if (key === "parent") {
        assert.ok(NODE_ID_RE.test(value) && value !== e.node, `parent ${e.id}`);
      } else if (key === "conversation") {
        assert.equal(e.node, `canvas:${value}`, `conversation coupling ${e.id}`);
        assert.ok(UUID_RE.test(value), `uuid ${e.id}`);
      } else if (key === "state") {
        assert.ok(STATES.has(value), `state ${value} (${e.id})`);
      } else if (key === "activity") {
        assert.ok(ACTIVITIES.has(value), `activity ${value} (${e.id})`);
      } else if (METADATA_FIELDS.has(key)) {
        assert.ok(typeof value === "string" && [...value].length >= 1 && [...value].length <= 4096,
          `metadata ${key} (${e.id})`);
      } else if (key === "assignment" || key === "profile") {
        assert.ok(typeof value === "string" && [...value].length <= 500, `string ${key} (${e.id})`);
      } else if (NUMERIC_FIELDS.has(key)) {
        assert.ok(typeof value === "number" && Number.isFinite(value) && value >= 0,
          `numeric ${key} (${e.id})`);
      } else {
        assert.fail(`unhandled field ${key} on ${e.id}`);
      }
    }
    // The used/input split rule (ingestion.py::ingest clock skip +
    // snapshot.py pop): never in the same event.
    assert.ok(!(d.used !== undefined && d.input !== undefined), `used+input in one event ${e.id}`);
  }

  // Every node has at least one node-clock-kind event (node rows exist on
  // both reducers: skipped kinds never create/update a node row).
  for (const n of nodes) {
    const rows = (eventsByNode.get(n.id) ?? []).filter((e) => NODE_CLOCK_KINDS.has(e.kind));
    assert.ok(rows.length > 0, `node without clock events: ${n.id}`);
  }
  // Batch bounds (server/m3-ingest.md §3.3 rule 7).
  assert.ok(batches.length >= 1);
  for (const b of batches) {
    assert.ok(b.length >= 1 && b.length <= 500, "batch bound");
  }
  assert.equal(batches.flat().length, events.length, "batch coverage");
  return { nodeCount: nodes.length, eventCount: events.length, maxDepth, widestBranch: widest };
}

