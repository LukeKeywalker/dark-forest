// M6 deterministic synthetic fixture — ONE canonical multilevel-branching
// forest, projected IDENTICALLY onto both dashboard frontends.
//
// Owned by e2e/m6 (worker A, M6). No dependencies, no clocks, no randomness
// beyond the seeded PRNG: buildFixture({seed}) is a pure function of its
// arguments, so the same seed always yields byte-identical JSON on every
// machine. The frozen wall clock is part of the fixture contract (the legacy
// dashboard derives its rolling time bounds and run-time labels from
// snapshot.time + Date.now; the harness freezes both).
//
// Canonical node fields (frontend-neutral):
//   id, kind ("canvas"|"session"|"agent"), parent (null at a root),
//   born (epoch seconds), state, activity (nullable), badge (nullable),
//   assignment (nullable), summary (nullable), workspace (roots only),
//   conversation (roots only), claim ({owner, claimRev} roots only;
//   claimRev is a canonical decimal STRING per the wire contract).
//
// Enriched canonical fields (projected IDENTICALLY onto both frontends):
//   used, capacity, input, output — token usage/context Amounts for
//     NON-canvas runs only (null on canvases: both frontends show the
//     context meter for non-canvas runs only);
//   runSeconds — the canvas run-interval total for CANVAS roots only
//     (null elsewhere, per RunClockFacts.runSecondsTotal: None for
//     non-canvas nodes). Legacy projects it as `run_seconds`
//     (snapshot.py canvas_run_times is canvas-only); M2 projects the
//     whole ten-key M4ViewCodec `info` object.
//   History (historyFor): 12..24 deterministic mixed-vocabulary rows per
//     node, times bounded by [born, frozenNow], emitted NEWEST-FIRST.
//
// Projection rules (must mirror the frontends' own ordering rules):
//   legacy  (darkforest/web/static/js/forest.js compareBranches):
//     roots — canvases first, born DESC, id ASC;
//     children — branch priority (failed first), born ASC, id ASC.
//   rewrite (core ForestLayout.treeOrder): severity DESC, born DESC, id ASC
//     everywhere; DFS order becomes the M2 `slot`.
import assert from "node:assert/strict";

/** mulberry32 — small, fast, deterministic across platforms. */
export function prng(seed) {
  let a = seed >>> 0;
  return function next() {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** Frozen synthetic wall clock: 2026-12-24T09:30:00Z (epoch seconds). */
export const FROZEN_NOW_SECONDS = Date.parse("2026-12-24T09:30:00Z") / 1000;

const ASSIGNMENTS = [
  "Re-check the pending changes and reviewer feedback before the next release",
  "Triage the overnight ingest backlog and replan the failed batches",
  "Summarize the migration rehearsal results for the cutover review",
  "Verify the claim race evidence and file the audit note",
  "Prepare the rollback runbook dry run against staging data",
  "Compare frozen-clock projections and explain every difference",
];
const SESSION_TASKS = [
  "Run the verification suite", "Collect branch severity counts", "Replay the event journal",
  "Check journal coverage", "Diff the window plans", "Reconcile field clocks",
  "Scan the failure history", "Audit the outbox queue", "Summarize tool activity",
  "Probe the snapshot race", "Validate child ordering", "Measure window latency",
];
const ACTIVITIES = ["thinking", "tool", "writing", "reading", "web search", "idle"];
/** Closed RunActivity wire vocabulary (core RunActivity) + the waiting
 *  activity; the history surface reuses it for `activity` rows. */
const ACTIVITY_VOCAB = [...ACTIVITIES, "waiting"];
/** RunInfo.NonHungActivities — a running node in one of these activities
 *  is never "possibly hung" (snapshot.py STALL rule). */
const NON_HUNG_ACTIVITIES = new Set(["idle", "waiting", "subagent wait"]);
/** Closed step vocabulary (core StepKind wire strings). */
const STEP_KINDS = ["user message", "agent response", "tool action", "tool result"];
/** Realistic tool labels (history-events.js tool_label rendering). */
const TOOL_LABELS = ["Read", "Edit", "Write", "Bash", "Search"];
/** Realistic token context windows (wire Amounts stay integers). */
const CAPACITIES = [128000, 200000, 400000, 1000000];
/** One closed failure diagnostic pair (core FailureCode.Timeout wire text;
 *  both history frontends render `failure_reason`). */
const FAILURE_DIAGNOSTIC = { failure_code: "timeout", failure_reason: "The request timed out." };

/** Deterministic integer in [lo, hi] inclusive from a PRNG stream. */
function pick(next, lo, hi) { return lo + Math.floor(next() * (hi - lo + 1)); }
function chance(next, p) { return next() < p; }

/**
 * Build the canonical fixture. Pure: no Date, no ambient state.
 * Shape (fixed structure, PRNG-jittered timings/labels):
 *   6 roots; `birch-signal` carries the DEEP chain (4 levels below the root);
 *   `cedar-relay` is the WIDE root (9 direct children); the rest 1..5
 *   children each with optional grandchildren (and rare great-grandchildren).
 */
export function buildFixture({ seed = 20261224, nowSeconds = FROZEN_NOW_SECONDS } = {}) {
  assert.ok(Number.isInteger(seed) && seed >= 0, "seed must be a non-negative integer");
  assert.ok(Number.isFinite(nowSeconds) && nowSeconds > 0, "nowSeconds must be finite and positive");
  const next = prng(seed);
  const nodes = [];

  const slugs = ["oak-atlas", "maple-bridge", "birch-signal", "cedar-relay", "ash-ledger", "elm-compass"];
  const rootBaseAges = [150, 900, 2400, 5400, 9000, 12600]; // seconds before now
  // Fixed, realistic outcome mix (order of `slugs`): finished, running,
  // finished (deep), finished (wide), failed, finished.
  const rootStates = ["finished", "running", "finished", "finished", "failed", "finished"];
  const rootClaims = [
    { owner: "ana", claimRev: "7" },
    { owner: "ben", claimRev: "3" },
    { owner: null, claimRev: "2" },
    { owner: null, claimRev: "5" },
    { owner: null, claimRev: "1" },
    { owner: null, claimRev: "4" },
  ];

  // Enrichment stream: SEPARATE from the structural `next` stream so the
  // fixed tree shape (ids, counts, depths, slots) stays bit-identical to
  // the pre-enrichment fixture while activity/usage/run-seconds are added.
  const enrich = prng((seed ^ 0x9e3779b9) >>> 0);
  const rootIds = [];
  slugs.forEach((slug, i) => {
    const id = `canvas:${slug}`;
    rootIds.push(id);
    const born = nowSeconds - (rootBaseAges[i] + pick(next, 0, 120));
    nodes.push({
      id, kind: "canvas", parent: null, born,
      state: rootStates[i],
      // RunInfo passes the REPORTED activity through (only the failure-
      // marker rule forces "idle"); a finished canvas keeps its last
      // reported activity, a failed canvas carries none here.
      activity: rootStates[i] === "running" ? "tool"
        : rootStates[i] === "failed" ? null
        : ACTIVITIES[pick(enrich, 0, ACTIVITIES.length - 1)],
      // RunInfo badge ladder: failed -> "confirmed error" (snapshot.py and
      // RunInfo.build agree); healthy roots stay unbadged.
      badge: rootStates[i] === "failed" ? "confirmed error" : null,
      assignment: ASSIGNMENTS[i],
      summary: null,
      workspace: "forest-demo",
      conversation: slug,
      claim: { ...rootClaims[i] },
      topLevelCanvas: true,
      // Canvas nodes: run interval total (snapshot.py canvas_run_times /
      // RunClockFacts.runSecondsTotal) and NO token usage — both
      // frontends show the context meter for non-canvas runs only.
      used: null, capacity: null, input: null, output: null,
      runSeconds: Math.max(1, Math.round((nowSeconds - born) * (0.2 + 0.7 * enrich()))),
    });
  });

  let sessionCounter = 0;
  let agentCounter = 0;

  function addChildren(parentId, parentBorn, depth, count, slug) {
    for (let k = 0; k < count; k++) {
      const isAgent = depth >= 2 && chance(next, 0.5);
      const childId = isAgent
        ? `agent:${slug}-${++agentCounter}`
        : `session:${slug}-${++sessionCounter}`;
      const kind = isAgent ? "agent" : "session";
      // Deterministic birth inside the frozen window with STRICT
      // parent->child ordering: the increment is bounded by half of the
      // remaining budget to `nowSeconds - 30`, so descendants can never
      // collide with the snapshot clock or with each other's ordering.
      const remaining = nowSeconds - 30 - parentBorn;
      const increment = Math.min(
        pick(next, 30, 600) + k * pick(next, 5, 60),
        Math.max(1, Math.floor(remaining / 2)),
      );
      const childBorn = parentBorn + increment;
      // Deterministic outcome mix for descendants: mostly finished, a few
      // running/waiting, an occasional failure deeper down.
      let state = "finished";
      let activity = null;
      let badge = null;
      const roll = next();
      if (roll < 0.12) { state = "running"; activity = ACTIVITIES[pick(next, 0, ACTIVITIES.length - 1)]; }
      else if (roll < 0.2) { state = "waiting"; activity = "waiting"; }
      else if (roll < 0.26 && depth >= 2) { state = "failed"; }
      else { activity = ACTIVITIES[pick(enrich, 0, ACTIVITIES.length - 1)]; }
      if (state === "running" && chance(next, 0.15)) {
        badge = chance(next, 0.5) ? "stale" : "possibly hung";
        // RunInfo.NonHungActivities: idle/waiting runs are never "hung"
        // (STALE wins the ladder, mirroring the snapshot.py elif order).
        if (badge === "possibly hung" && NON_HUNG_ACTIVITIES.has(activity)) badge = "stale";
      }
      if (state === "failed") badge = "confirmed error";
      const capacity = CAPACITIES[pick(enrich, 0, CAPACITIES.length - 1)];
      const node = {
        id: childId, kind, parent: parentId,
        born: childBorn,
        state,
        activity,
        badge,
        assignment: SESSION_TASKS[pick(next, 0, SESSION_TASKS.length - 1)],
        summary: chance(next, 0.3) ? SESSION_TASKS[pick(next, 0, SESSION_TASKS.length - 1)] + " completed" : null,
        workspace: null, conversation: null, claim: null, topLevelCanvas: false,
        // Token usage/context for every non-canvas run (the legacy card
        // context meter + the M6 inspector token block); run seconds are
        // canvas-only per RunClockFacts.
        used: pick(enrich, 5000, capacity),
        capacity,
        input: pick(enrich, 2000, 120000),
        output: pick(enrich, 200, 15000),
        runSeconds: null,
      };
      nodes.push(node);
      // Grandchildren (and rarely great-grandchildren) under sessions.
      // Children are added one level below `depth`, so recursing while
      // depth < 3 bounds descendants at 4 levels below the root.
      if (kind === "session" && depth < 3) {
        const grandchildren = chance(next, 0.6) ? pick(next, 1, 2) : 0;
        addChildren(childId, childBorn, depth + 1, grandchildren, slug);
      }
    }
  }

  // Fixed structural plan (deterministic shape; PRNG only fills details):
  const plan = {
    "oak-atlas": () => pick(next, 1, 4),
    "maple-bridge": () => pick(next, 1, 4),
    // DEEP branch: an explicit chain of 4 levels below the root.
    "birch-signal": () => 2,
    // WIDE branch: 9 direct children.
    "cedar-relay": () => 9,
    "ash-ledger": () => pick(next, 1, 3),
    "elm-compass": () => pick(next, 1, 4),
  };
  for (const [slug, countFn] of Object.entries(plan)) {
    const root = nodes.find((n) => n.id === `canvas:${slug}`);
    addChildren(root.id, root.born, 0, countFn(), slug);
  }
  // Replace the birch-signal generic subtree with the deterministic deep
  // chain: remove the ENTIRE subtree (children AND their descendants) first.
  const birchSubtree = new Set(["canvas:birch-signal"]);
  let grew = true;
  while (grew) {
    grew = false;
    for (const n of nodes) {
      if (n.parent !== null && birchSubtree.has(n.parent) && !birchSubtree.has(n.id)) {
        birchSubtree.add(n.id); grew = true;
      }
    }
  }
  const birchRootBorn = nodes.find((n) => n.id === "canvas:birch-signal").born;
  for (let i = nodes.length - 1; i >= 0; i--) {
    // Keep the root itself; remove only its descendants.
    if (birchSubtree.has(nodes[i].id) && nodes[i].id !== "canvas:birch-signal") nodes.splice(i, 1);
  }
  sessionCounter = 0; agentCounter = 0;
  let parent = "canvas:birch-signal";
  let parentBorn = birchRootBorn;
  const chain = [
    { kind: "session", id: "session:birch-signal-1" },
    { kind: "agent", id: "agent:birch-signal-1" },
    { kind: "session", id: "session:birch-signal-2" },
    { kind: "agent", id: "agent:birch-signal-2" },
  ];
  for (const link of chain) {
    const remaining = nowSeconds - 30 - parentBorn;
    const born = parentBorn + Math.min(pick(next, 60, 240), Math.max(1, Math.floor(remaining / 2)));
    const capacity = CAPACITIES[pick(enrich, 0, CAPACITIES.length - 1)];
    nodes.push({
      id: link.id, kind: link.kind, parent, born,
      state: "finished",
      activity: ACTIVITIES[pick(enrich, 0, ACTIVITIES.length - 1)],
      badge: null,
      assignment: SESSION_TASKS[pick(next, 0, SESSION_TASKS.length - 1)],
      summary: null, workspace: null, conversation: null, claim: null,
      topLevelCanvas: false,
      used: pick(enrich, 5000, capacity),
      capacity,
      input: pick(enrich, 2000, 120000),
      output: pick(enrich, 200, 15000),
      runSeconds: null,
    });
    parent = link.id; parentBorn = born;
  }

  nodes.sort((a, b) => a.born - b.born || a.id.localeCompare(b.id));
  return { seed, frozenNowSeconds: nowSeconds, workspace: "forest-demo", nodes };
}

/** Canonical validation — shared by tests and the compare run (fail-closed). */
export function assertFixtureShape(fixture) {
  const { nodes } = fixture;
  assert.ok(nodes.length >= 40 && nodes.length <= 128,
    `fixture size ${nodes.length} outside the 40..128 design bound (one M2 part <= 128 nodes)`);
  const ids = new Set();
  const idRe = /^[A-Za-z0-9._:-]{1,180}$/;
  for (const n of nodes) {
    assert.ok(idRe.test(n.id), `bad id ${n.id}`);
    assert.ok(!ids.has(n.id), `duplicate id ${n.id}`);
    ids.add(n.id);
    assert.ok(["canvas", "session", "agent"].includes(n.kind), `bad kind ${n.kind}`);
    assert.ok(["finished", "failed", "running", "waiting", "paused", "idle"].includes(n.state),
      `bad state ${n.state}`);
    assert.ok(Number.isFinite(n.born), `non-finite born ${n.id}`);
    assert.ok(n.born > 0 && n.born <= fixture.frozenNowSeconds,
      `born outside the frozen window: ${n.id}`);
    assert.equal(n.id.split(":")[0], n.kind, `id prefix/kind mismatch: ${n.id}`);
    // Enriched canonical fields (fail-closed): activity vocabulary, badge
    // ladder, token usage bounds, canvas-only run seconds.
    if (n.activity !== null && n.activity !== undefined) {
      assert.ok(ACTIVITY_VOCAB.includes(n.activity), `bad activity ${n.activity} on ${n.id}`);
    }
    assert.ok(n.badge === null || ["stale", "possibly hung", "confirmed error"].includes(n.badge),
      `bad badge ${n.badge} on ${n.id}`);
    if (n.state === "failed") {
      assert.equal(n.badge, "confirmed error", `failed node without the confirmed-error badge: ${n.id}`);
    }
    if (n.kind === "canvas") {
      for (const key of ["used", "capacity", "input", "output"]) {
        assert.equal(n[key], null, `canvas ${n.id} must not carry ${key}`);
      }
      assert.ok(Number.isFinite(n.runSeconds) && n.runSeconds >= 0,
        `canvas ${n.id} missing a finite runSeconds`);
      assert.ok(n.runSeconds <= fixture.frozenNowSeconds - n.born,
        `runSeconds exceeds the node lifetime: ${n.id}`);
    } else {
      assert.equal(n.runSeconds, null, `non-canvas ${n.id} must not carry runSeconds (RunClockFacts)`);
      for (const key of ["used", "capacity", "input", "output"]) {
        assert.ok(Number.isFinite(n[key]) && n[key] >= 0, `bad ${key} on ${n.id}`);
      }
      assert.ok(n.used <= n.capacity, `used exceeds capacity on ${n.id}`);
    }
    if (n.kind === "canvas") {
      assert.equal(n.parent, null);
      assert.equal(typeof n.conversation, "string");
      assert.equal(n.topLevelCanvas, true);
      assert.ok(n.claim && (n.claim.owner === null || typeof n.claim.owner === "string"));
      assert.match(n.claim.claimRev, /^\d+$/, "claimRev must be a canonical decimal string");
    } else {
      assert.ok(n.parent !== null, `non-root without parent: ${n.id}`);
      assert.equal(n.topLevelCanvas, false);
    }
  }
  for (const n of nodes) {
    if (n.parent !== null) assert.ok(ids.has(n.parent), `orphan child ${n.id} -> ${n.parent}`);
  }
  // Depth bound: at most 5 levels (root + 4).
  const depthOf = (n) => {
    let d = 0, cur = n, seen = new Set();
    while (cur.parent !== null) {
      assert.ok(!seen.has(cur.id), `cycle at ${cur.id}`);
      seen.add(cur.id);
      d += 1;
      cur = nodes.find((x) => x.id === cur.parent);
      assert.ok(d < 10, `depth runaway at ${cur.id}`);
    }
    return d;
  };
  let maxDepth = 0;
  for (const n of nodes) maxDepth = Math.max(maxDepth, depthOf(n));
  assert.ok(maxDepth <= 4, `max depth ${maxDepth} exceeds the 4-below-root design bound`);
  assert.ok(maxDepth >= 4, "fixture must exercise the deep branch (max depth >= 4)");
  const roots = nodes.filter((n) => n.kind === "canvas");
  assert.equal(roots.length, 6, "fixture must have exactly 6 roots");
  const widest = Math.max(...roots.map((r) => nodes.filter((n) => n.parent === r.id).length));
  assert.ok(widest >= 9, "fixture must exercise the wide root (>= 9 direct children)");
  return { nodeCount: nodes.length, rootCount: roots.length, maxDepth, widestBranch: widest };
}

/** Sort key shared by the REWRITE ordering (ForestLayout.treeOrder). */
function rewriteOrder(a, b) {
  return (b.born - a.born) || a.id.localeCompare(b.id);
}

/** DFS row order + M2 node records (slot/depth/severity) for the fake server. */
// ---- EXPLICIT time-unit contract (M6 REAL-1/REAL-2) ----
// Canonical/producer unit: epoch SECONDS (fixture `born`, `frozenNowSeconds`,
// legacy history rows `[t, kind, data, evidence]`, `runSeconds` durations).
// WIRE M2 unit: epoch MILLISECONDS for INSTANTS (`M2NodeRecord.born`,
// `HistoryRow.t`) — the storage unit the real server propagates
// (`IngestProjection.millisOf` at ingest); converted EXACTLY ONCE, here,
// via `toWireMillis`. DURATION fields stay SECONDS; the legacy snapshot
// stays SECONDS (legacy JS multiplies by 1000 at display time).
export const toWireMillis = (producerSeconds) => Math.round(producerSeconds * 1000);

/** C-REAL-2/REAL-2 effective heading (original state.js `context()`
 *  precedence): own recorded summary > the agent's OWN assignment > the
 *  NEAREST CANVAS assignment (sessions included) > absent (null). A parent
 *  SESSION's summary is NEVER a child's heading, and no ancestor SUMMARY
 *  walk exists. The server pre-resolves this into the existing `assignment`
 *  wire field; absent headings stay absent so frontends fall back to their
 *  own name vocabulary (never a bare UUID). */
export function m2Assignment(node, byId) {
  const own = (v) => (typeof v === "string" && v.length > 0 ? v : null);
  if (own(node.summary) !== null) return own(node.summary);
  if (node.kind === "agent" && own(node.assignment) !== null) return own(node.assignment);
  let cur = node;
  const seen = new Set([node.id]);
  while (cur.kind !== "canvas" && cur.parent !== null && !seen.has(cur.parent)) {
    cur = byId.get(cur.parent);
    if (cur === undefined) break;
    seen.add(cur.id);
  }
  if (cur.kind === "canvas" && own(cur.assignment) !== null) return own(cur.assignment);
  return null;
}

export function toM2Records(fixture) {
  const byId = new Map(fixture.nodes.map((n) => [n.id, n]));
  const childrenOf = new Map();
  const roots = [];
  for (const n of fixture.nodes) {
    if (n.parent === null) roots.push(n);
    else {
      if (!childrenOf.has(n.parent)) childrenOf.set(n.parent, []);
      childrenOf.get(n.parent).push(n);
    }
  }
  roots.sort(rewriteOrder);
  for (const list of childrenOf.values()) list.sort(rewriteOrder);
  const rows = [];
  // DFS over the whole forest (roots are siblings at depth 0).
  (function walk(list, depth) {
    for (const n of list) {
      rows.push({ node: n, depth });
      walk(childrenOf.get(n.id) ?? [], depth + 1);
    }
  })(roots, 0);
  return rows.map(({ node: n, depth }, slot) => {
    const rec = {
      id: n.id,
      born: toWireMillis(n.born),
      state: n.state,
      depth,
      severity: 0,
      slot,
      folded: false,
      topLevelCanvas: n.kind === "canvas" ? true : false,
    };
    if (n.parent !== null) rec.parent = n.parent;
    if (n.kind === "canvas") {
      rec.conversation = n.conversation;
      rec.claim = { owner: n.claim.owner, claimRev: n.claim.claimRev };
    }
    // C-REAL-2: `assignment` carries the SERVER-PRE-RESOLVED EFFECTIVE
    // heading (original state.js precedence, see m2Assignment); absent
    // headings stay ABSENT on the wire.
    const heading = m2Assignment(n, byId);
    if (heading !== null) rec.assignment = heading;
    if (n.badge) rec.badge = n.badge;
    // M4-F2 additive bounded public run summary (M2NodeRecord.info): EXACTLY
    // the ten frozen M4ViewCodec wire keys in the encoder's key order — all
    // required, null optionals explicit (decodeInfo rejects unknown keys and
    // missing keys alike). Values mirror toLegacySnapshot 1:1; workspace is
    // the authorized registered workspace for roots and the closed empty
    // DefaultWorkspace elsewhere (RunInfo.workspace is never read from the
    // record itself).
    rec.info = {
      workspace: n.kind === "canvas" ? n.workspace : "",
      state: n.state,
      activity: n.activity ?? null,
      badge: n.badge ?? "",
      used: n.used ?? null,
      capacity: n.capacity ?? null,
      input: n.input ?? null,
      output: n.output ?? null,
      runSeconds: n.runSeconds ?? null,
      waitUntil: null,
    };
    return rec;
  });
}

/** Legacy snapshot projection (darkforest/web/static contract: {time, version, nodes}). */
export function toLegacySnapshot(fixture) {
  return {
    time: fixture.frozenNowSeconds,
    version: 1,
    // capabilities deliberately ABSENT: no planner, no management controls —
    // the same minimal authorized surface on both frontends.
    nodes: fixture.nodes.map((n) => {
      const out = { id: n.id, born: n.born, state: n.state };
      if (n.parent !== null) out.parent = n.parent;
      if (n.kind === "canvas") {
        out.conversation = n.conversation;
        out.topLevelCanvas = true;
        out.workspace = n.workspace;
        // Canvas-only run interval total (snapshot.py sets run_seconds for
        // `canvas:*` nodes only; forest.js canvasRunTime reads it for
        // canvases only). Same value as the M2 info.runSeconds.
        out.run_seconds = n.runSeconds;
      } else {
        // Token usage/context Amounts (snapshot.py passes the reported
        // props through; forest.js contextRemaining reads used/capacity).
        // Same values as the M2 info.used/capacity/input/output.
        out.used = n.used;
        out.capacity = n.capacity;
        out.input = n.input;
        out.output = n.output;
      }
      if (n.assignment) out.assignment = n.assignment;
      if (n.summary) out.summary = n.summary;
      if (n.activity) out.activity = n.activity;
      if (n.badge) out.badge = n.badge;
      return out;
    }),
  };
}

/** Per-node synthetic history rows for BOTH history surfaces.
 *  Legacy shape: [[t, kind, data, evidence], ...]; M2 shape: {t, kind, data}
 *  with data a JSON OBJECT (M2Codec requirement).
 *
 *  REALISTIC MIX, not a uniform step run: 12..24 deterministic rows drawn
 *  from the closed history vocabulary both frontends render (create, turn,
 *  activity, step, usage, metadata, link; failed runs additionally carry a
 *  `tool error` and a `diagnostic` pair). Every timestamp is bounded by the
 *  node's own [born, frozenNowSeconds] window and rows are emitted
 *  NEWEST-FIRST (the legacy frontend re-sorts by t descending itself; the
 *  M2 history page renders in arrival order). Pure function of
 *  (seed, nodeId): the same node always yields byte-identical rows. */
export function historyFor(fixture, nodeId) {
  const next = prng((fixture.seed ^ hashId(nodeId)) >>> 0);
  const node = fixture.nodes.find((n) => n.id === nodeId);
  assert.ok(node, `history requested for unknown node ${nodeId}`);
  const count = 12 + (hashId(nodeId) % 13); // 12..24 deterministic rows
  const window = fixture.frozenNowSeconds - node.born;
  assert.ok(window > 0, `history window must be positive for ${nodeId}`);
  // Strictly increasing chronological timestamps inside [born, frozen]:
  // window >= 29s and count <= 24 keep the spacing >= 1s, so 3-decimal
  // rounding can never collide or reorder.
  const spacing = window / (count + 1);
  const round3 = (v) => Math.round(v * 1000) / 1000;

  // Chronological kind plan (oldest -> newest): create, turn, mixed middle,
  // outcome. Failed runs end with the failure pair before the outcome.
  const midCount = count - 3;
  const plan = [];
  for (let i = 0; i < midCount; i++) {
    const r = next();
    plan.push(r < 0.3 ? "activity" : r < 0.62 ? "step" : r < 0.78 ? "usage"
      : r < 0.9 ? "metadata" : "link");
  }
  if (node.state === "failed") {
    plan[midCount - 2] = "tool error";
    plan[midCount - 1] = "diagnostic";
  }
  const kinds = ["create", "turn", ...plan, "outcome"];
  const rows = kinds.map((kind, k) => [
    round3(node.born + spacing * (k + 1)),
    kind,
    historyData(kind, node, next),
    {
      id: `m6-evt-${nodeId.replace(/[^A-Za-z0-9._-]/g, "-")}-${k}`,
      status: "available",
      source_ref: { scope: "event" },
    },
  ]);
  // NEWEST-FIRST output (ties are impossible by construction; the sort is
  // stable regardless).
  return rows.sort((a, b) => b[0] - a[0]);
}

/** Bounded public data object for one history row (both frontends render
 *  scalars only; never a raw dump). Usage totals mirror the node's own
 *  canonical usage — no invented differences between surfaces. */
function historyData(kind, node, next) {
  switch (kind) {
    case "create":
      return { state: node.state };
    case "turn":
      return { state: "running" };
    case "outcome":
      return { state: node.state };
    case "activity":
      return node.state === "waiting"
        ? { state: "waiting", activity: "waiting" }
        : { activity: ACTIVITY_VOCAB[pick(next, 0, ACTIVITY_VOCAB.length - 1)] };
    case "step": {
      const step = STEP_KINDS[pick(next, 0, STEP_KINDS.length - 1)];
      const data = { step };
      if (step === "tool action" || step === "tool result") {
        data.tool_label = TOOL_LABELS[pick(next, 0, TOOL_LABELS.length - 1)];
      }
      return data;
    }
    case "usage": {
      const capacity = node.capacity ?? CAPACITIES[pick(next, 0, CAPACITIES.length - 1)];
      return {
        input: node.input ?? pick(next, 2000, 120000),
        output: node.output ?? pick(next, 200, 15000),
        used: node.used ?? pick(next, 5000, capacity),
        capacity,
        tokens_per_second: pick(next, 20, 120),
        read_seconds: pick(next, 1, 600),
      };
    }
    case "metadata":
      return {};
    case "link":
      return {};
    case "tool error":
      return { tool_label: "Bash", exit_code: 1, tool_reason: "The command returned a nonzero exit code." };
    case "diagnostic":
      return { ...FAILURE_DIAGNOSTIC };
    default:
      throw new Error(`unknown history kind ${kind}`);
  }
}

export function m2HistoryRows(fixture, nodeId) {
  // M2 HistoryRow wire shape: {t, kind, data} where data is a JSON OBJECT
  // (M2Codec.decodeHistoryRow renders it back to a string; a string data
  // value is a NotObject violation — verified against the real bundle).
  // `t` is epoch MILLISECONDS (toWireMillis — the ONE wire conversion);
  // the legacy rows stay in producer seconds.
  return historyFor(fixture, nodeId).map(([t, kind, data]) => {
    // OBJECT DATA GATE: non-object data is a wire-contract violation and
    // must fail loudly HERE (synthetic fixture discipline), never silently
    // stringify (the opt-in fake fault mode is the ONLY string emitter).
    if (data === null || typeof data !== "object" || Array.isArray(data)) {
      throw new Error(`history row ${kind} carries non-object data`);
    }
    return { t: toWireMillis(t), kind, data };
  });
}

function hashId(id) {
  let h = 2166136261;
  for (let i = 0; i < id.length; i++) {
    h ^= id.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return h >>> 0;
}

/** Deterministic default selected node for the paired baseline: the newest
 *  root with a claim by `ana` (rich badge on the rewrite side, plain card on
 *  the legacy side — same node id both sides). */
export function defaultSelectedNode(fixture) {
  const roots = fixture.nodes.filter((n) => n.kind === "canvas");
  const claimed = roots.find((n) => n.claim && n.claim.owner === "ana");
  return (claimed ?? roots[0]).id;
}
