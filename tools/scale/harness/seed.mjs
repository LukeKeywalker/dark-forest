// DarkForest scale harness — bulk seed + independent SQL validation.
//
// Follows the A0.4 bulk-seed contract (tools/engine/m2-reads.md amendment),
// with the scale runner's JRE-only constraint honoured:
//   1. forest/workspace/grants/conversations first, then nodes and node_events
//      as set-based generate_series inserts (ONE script; no per-row client
//      loop, no giant heap — PostgreSQL streams the inserts);
//   2. the projection is built by BOUNDED-BATCH set-based SQL in BOTH phases
//      (the installed Java 21 runtime has NO javac, so there is no JVM launcher;
//      the SQL mirrors the PUBLISHED ProjectionOps.computeAll semantics exactly
//      and is compared against an independent expected order/aggregate — any
//      mismatch is rejected, never laundered);
//   3. planner statistics (ANALYZE) exactly as after any bulk load.
//
// All SQL is generated from integer constants in config.mjs — there is no
// string interpolation of external input anywhere (no injection surface).
// Synthetic data only; the lifecycle script is the only PG path.
import * as C from "./config.mjs";
import { overscanRows } from "./windowcheck.mjs";

const F = C.FOREST;
const WS = C.SCALE_WS;

function grantsSql() {
  // READ ONLY is ENFORCED IN THE SEEDED GRANTS themselves (not merely by
  // refraining from sending commands): 'rae' is a READER and receives ONLY
  // 'Read' — NEVER 'Claim'/'Plant'. 'ana' (the claimer) and 'ben' (the observer
  // browser) keep Read+Claim+Plant. The exact per-actor grants are verified
  // live by buildClaimEligibilityPreflight (named SQL checks) at both phase
  // boundaries.
  const rows = [];
  for (const a of ["ana", "ben", "rae"]) {
    const perms = a === "rae" ? ["Read"] : ["Read", "Claim", "Plant"];
    for (const p of perms) rows.push(`('${F}', '${a}', '${WS}', '${p}')`);
  }
  return `INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES\n  ${rows.join(",\n  ")}\nON CONFLICT DO NOTHING;`;
}

/** Phase-1 base fixture: 100,000 nodes + conversations + grants (set-based). */
export function buildSeedScript() {
  const b = C.births();
  const fx = C.FIXTURE;
  const parts = [];

  parts.push(`-- scale phase-1 seed (deterministic; synthetic only)
INSERT INTO forests (forest_id, head) VALUES ('${F}', 0) ON CONFLICT DO NOTHING;
INSERT INTO workspaces (forest_id, workspace_id) VALUES ('${F}', '${WS}') ON CONFLICT DO NOTHING;
${grantsSql()}`);

  // --- conversations (roots only; runs share their root's conversation) ---
  // CLAIM ELIGIBILITY (core/Policy.scala:50): Intent.Claim is eligible ONLY when the
  // conversation status is Failed (a Growing/Settled/Archived conversation yields
  // IneligibleLifecycle -> Reply.Blocked, the live "claim outcome must be 'claimed',
  // got 'blocked'" defect). The badge-check targets MUST therefore be seeded
  // Failed+Unclaimed (owner_id NULL, claim_rev 0) so the real claim/release cycle
  // is eligible from rev 0. This mirrors the production synthetic seed
  // (core/SyntheticSeed.scala:42: claim target = ConversationStatus.Failed) and the
  // failed-root sparse-predicate fixture below. Claim/release effects (Decision.scala
  // effect()) mutate ONLY owner_id/claim_rev — NEVER status — so a Failed claim target
  // stays eligible across the whole claim/release/reclaim/release cycle.
  parts.push(`-- claim roots (newest; own conversations; the badge-check targets)
-- status 'Failed' is REQUIRED for claim eligibility (Policy.scala:50); NOT Growing.
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
SELECT '${"conv-scale-claim-"}' || i, '${F}', '${WS}', 'Failed', false, false, NULL, 0
FROM generate_series(0, ${fx.claimRoots - 1}) i
ON CONFLICT DO NOTHING;

-- wide + deep + dense roots (Growing)
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
SELECT 'conv-scale-wide-root', '${F}', '${WS}', 'Growing', false, false, NULL, 0;
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
SELECT 'conv-scale-deep-root', '${F}', '${WS}', 'Growing', false, false, NULL, 0;
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
SELECT 'conv-scale-dense-' || i, '${F}', '${WS}', 'Growing', false, false, NULL, 0
FROM generate_series(0, ${fx.denseRoots - 1}) i
ON CONFLICT DO NOTHING;

-- failed roots (Failed + Unclaimed: the sparse-predicate fixture)
INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
SELECT 'conv-scale-failed-' || i, '${F}', '${WS}', 'Failed', false, false, NULL, 0
FROM generate_series(0, ${fx.failedRoots - 1}) i
ON CONFLICT DO NOTHING;`);

  // --- nodes (ONE transaction: roots, wide children, deep chain, dense runs) ---
  parts.push(`BEGIN;

-- claim roots
-- node status mirrors the conversation status ('Failed') so the sparse Failed
-- read-predicate stays row-accurate (PgStore ReadPredicate.Failed matches a Root
-- node whose conversation is Failed); claim eligibility is driven by the
-- CONVERSATION status (Policy.scala:50), the node status keeps the predicate true.
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-claim-' || i, '${F}', '${WS}', 'conv-scale-claim-' || i, 'Root', NULL, 'Failed', false, false, ${b.claim[0]} - i, 0
FROM generate_series(0, ${fx.claimRoots - 1}) i
ON CONFLICT DO NOTHING;

-- wide root + children (severity DESC => child 0 first; birth tie-break)
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-wide-root', '${F}', '${WS}', 'conv-scale-wide-root', 'Root', NULL, 'Growing', false, false, ${b.wideRoot}, 0
ON CONFLICT DO NOTHING;
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-wide-' || i, '${F}', '${WS}', 'conv-scale-wide-root', 'Run', 'n-scale-wide-root', 'Growing', false, false,
       ${b.wideRoot} + 1, ${fx.wideChildren} - i
FROM generate_series(0, ${fx.wideChildren - 1}) i
ON CONFLICT DO NOTHING;

-- deep root + 40-deep chain (each node its own parent link; depth grows by 1)
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-deep-root', '${F}', '${WS}', 'conv-scale-deep-root', 'Root', NULL, 'Growing', false, false, ${b.deepRoot}, 0
ON CONFLICT DO NOTHING;
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-deep-' || d, '${F}', '${WS}', 'conv-scale-deep-root', 'Run',
       CASE WHEN d = 1 THEN 'n-scale-deep-root' ELSE 'n-scale-deep-' || (d - 1) END,
       'Growing', false, false, ${b.deepRoot} + d, ${fx.deepDepth} - d
FROM generate_series(1, ${fx.deepDepth}) d
ON CONFLICT DO NOTHING;

-- failed roots + one run each
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-failed-' || i, '${F}', '${WS}', 'conv-scale-failed-' || i, 'Root', NULL, 'Failed', false, false, ${b.failed[0]} - i * 10, 0
FROM generate_series(0, ${fx.failedRoots - 1}) i
ON CONFLICT DO NOTHING;
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-failed-' || i || '-run', '${F}', '${WS}', 'conv-scale-failed-' || i, 'Run', 'n-scale-failed-' || i,
       'Failed', false, false, ${b.failed[0]} - i * 10 + 1, 0
FROM generate_series(0, ${fx.failedRoots - 1}) i
ON CONFLICT DO NOTHING;

-- dense roots + runs (each root its own conversation)
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-dense-' || i, '${F}', '${WS}', 'conv-scale-dense-' || i, 'Root', NULL, 'Growing', false, false, ${b.dense[0]} - i * 10, 0
FROM generate_series(0, ${fx.denseRoots - 1}) i
ON CONFLICT DO NOTHING;
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
SELECT 'n-scale-dense-' || i || '-run-' || r, '${F}', '${WS}', 'conv-scale-dense-' || i, 'Run', 'n-scale-dense-' || i,
       'Growing', false, false, ${b.dense[0]} - i * 10 + r, ${fx.denseRunsPerRoot} - r
FROM generate_series(0, ${fx.denseRoots - 1}) i, generate_series(1, ${fx.denseRunsPerRoot}) r
ON CONFLICT DO NOTHING;

COMMIT;`);

  // --- events: deterministic set-based distribution (no seq assertions) ---
  parts.push(buildEventScript(C.EVENT_TARGET));
  return parts.join("\n\n");
}

/** 1,000,000 events over the scale nodes: generate_series + ordinal join. */
export function buildEventScript(eventTarget, { scaleNodeCount = C.FIXTURE_NODE_TOTAL } = {}) {
  return `-- scale events (set-based; seq is BIGSERIAL — assertions are on payload, never seq)
CREATE TEMP TABLE scale_ord AS
SELECT node_id, row_number() OVER (ORDER BY node_id) - 1 AS i
FROM nodes WHERE forest_id = '${F}' AND node_id LIKE 'n-scale-%';
INSERT INTO node_events (node_id, source_time, kind, data)
SELECT o.node_id, 10000 + ((g.n::bigint * 7919) % 800000), 'observer', '${SEED_EVENT_DATA}'
FROM generate_series(1, ${eventTarget}) g(n)
JOIN scale_ord o ON o.i = (g.n - 1) % ${scaleNodeCount};
DROP TABLE scale_ord;`;
}

// Event payload literals (single source of truth: seed + validation + the
// post-hold gates; load.mjs writes LOAD_EVENT_DATA via buildBatchSql).
export const SEED_EVENT_DATA = '{"synthetic":true}';
export const LOAD_EVENT_DATA = '{"synthetic":"load"}';

/**
 * INDEPENDENT scale-event summary (ONE line `seed|total|unexpected`):
 *   - seed     = events on scale ids with the seed payload (MUST be exactly
 *                the 1,000,000 target in BOTH phases);
 *   - total    = ALL events on scale ids REGARDLESS of payload — the seeded
 *                1M PLUS the paced-load additions (the run-level
 *                event-growth-exact gate compares this against base seed +
 *                measured base ingest; filtering to the seed payload alone
 *                would silently break that equality);
 *   - unexpected = events on scale ids with ANY OTHER payload (MUST be 0 —
 *                only the seed and load payloads are ever legitimate).
 * M1-fixture events are excluded by the scale-id scope; nothing is
 * manufactured — every number is a live SQL count.
 */
export function scaleEventsSummarySql() {
  return `SELECT count(*) FILTER (WHERE e.data = '${SEED_EVENT_DATA}')::text || '|'
       || count(*)::text || '|'
       || count(*) FILTER (WHERE e.data NOT IN ('${SEED_EVENT_DATA}', '${LOAD_EVENT_DATA}'))::text AS summary
FROM node_events e
JOIN nodes n ON n.node_id = e.node_id
WHERE n.forest_id = '${F}' AND n.node_id LIKE 'n-scale-%';`;
}

/** 10x repeat phase: 900,000 ADDITIONAL offscreen roots (oldest births) — ONE
 *  COMBINED server-side statement PER bounded batch: seed the extra
 *  conversations + nodes AND project their node_flat rows in a SINGLE
 *  transaction, reusing the TRUE inserted source flags from the
 *  INSERT ... RETURNING columns instead of re-probing the 900k-row base
 *  tables. (The previous split re-read ~900k nodes + ~900k conversations —
 *  2x900k PK probes — in a separate projection pass purely to recompute the
 *  very values the seed inserts.)
 *
 *  Per batch (explicit BEGIN/COMMIT):
 *    WITH ins_c AS (INSERT conversations ... RETURNING real ids/scope/hidden),
 *         ins_n AS (INSERT nodes ... SAME bounded range ... RETURNING real ...)
 *    INSERT INTO node_flat SELECT ... FROM ins_n n JOIN ins_c c ON the EXACT
 *    forest/workspace/conversation — the derived flags (hidden / chain_hidden)
 *    come from the REAL RETURNING columns, NOT a base-table re-read.
 *
 *  There is NO foreign key on nodes.conversation_id (V2 schema), so the two
 *  data-modifying CTEs carry no ordering constraint; the main query reads only
 *  their RETURNING output. NO DELETE / DROP / ALTER, NO index/schema/policy
 *  change, NO per-batch base-table join: the 100k base fixture (and its live
 *  ingest activity) is untouched; ONLY the 900k fresh extra leaves are added.
 *
 *  PLAIN INSERT (no conflict-handling clause): the extra-root family is a
 *  GUARANTEED-FRESH addition (a DISTINCT id family, seeded ONLY here, one-shot
 *  per fresh run-owned fixture — the base seed never writes n-scale-extra-* /
 *  conv-scale-extra-*), so a duplicate is a REAL bug that must FAIL LOUD
 *  (roll the batch transaction back), never be silently skipped. The PK
 *  constraints still enforce uniqueness.
 *
 *  BOUNDED BATCHES of REPEAT_BATCH rows/transaction: bounded per-commit
 *  WAL/snapshot pressure + failure isolation instead of ONE 1.8M-row
 *  transaction. The rows/births/ids/truth are IDENTICAL to the previous
 *  seed-then-project split. */
export const REPEAT_BATCH = 50_000; // bounded rows per repeat combined transaction

export function buildRepeatScript() {
  const extra = C.REPEAT.extraRoots;
  const batches = [];
  for (let start = 0; start < extra; start += REPEAT_BATCH) {
    const end = Math.min(start + REPEAT_BATCH, extra); // id range [start, end)
    batches.push(`-- batch [${start}, ${end}) of ${extra}: seed conversations + nodes, project node_flat
BEGIN;
WITH ins_c AS (
  INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
  SELECT 'conv-scale-extra-' || i, '${F}', '${WS}', 'Growing', false, false, NULL, 0
  FROM generate_series(${start}, ${end - 1}) i
  RETURNING conversation_id, forest_id, workspace_id, hidden
), ins_n AS (
  INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
  SELECT 'n-scale-extra-' || i, '${F}', '${WS}', 'conv-scale-extra-' || i, 'Root', NULL, 'Growing', false, false,
         ${C.BASE_BIRTH - 1000} - i, 0
  FROM generate_series(${start}, ${end - 1}) i
  RETURNING node_id, forest_id, workspace_id, conversation_id, kind, status, archived, hidden, birth, severity
)
INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
                        conversation_id, kind, parent_id, depth, sibling_rank, path,
                        path_ids, hidden, chain_hidden, birth, severity, status,
                        archived, vdc, latest_activity)
SELECT n.forest_id, n.node_id, n.node_id, -n.birth, n.workspace_id, n.conversation_id,
       n.kind, NULL, 0, 1, '', n.node_id,
       n.hidden OR c.hidden,
       n.hidden OR c.hidden,
       n.birth, n.severity, n.status, n.archived, 0, 0
FROM ins_n n
JOIN ins_c c ON n.conversation_id = c.conversation_id
     AND n.forest_id = c.forest_id AND n.workspace_id = c.workspace_id;
COMMIT;`);
  }
  return `-- scale phase-2 (10x repeat): offscreen roots only — SAME viewport, far below it.
-- Births start one below the M1-seed era floor so every extra root sorts BELOW
-- the entire base fixture (offscreen at the top viewport).
-- ONE COMBINED STATEMENT per bounded batch (${REPEAT_BATCH} rows/transaction, ${batches.length}
-- commits): seed conversations + nodes AND project node_flat in ONE transaction
-- via INSERT ... RETURNING CTEs — the derived flags reuse the TRUE inserted
-- source columns; NO 2x900k base-table re-read; NO DELETE / DROP / ALTER; the
-- 100k base fixture is untouched. PLAIN INSERT — a duplicate FAILS LOUD.
${batches.join("\n\n")}`;
}

/** Planner statistics exactly as after any bulk load (no hints/settings). */
export function buildAnalyzeScript() {
  return `ANALYZE nodes;
ANALYZE conversations;
ANALYZE membership_grants;
ANALYZE node_flat;
ANALYZE node_events;`;
}

// ---------------------------------------------------------------------------
// Bounded-batch SQL projection builder (BOTH phases).
//
// The installed Java 21 runtime is a JRE (no javac) and ProjectionOps.rebuild
// would load the entire forest model into the JVM heap (an OOM risk at 1M
// nodes), so the projection is built by EQUIVALENT set-based SQL in bounded
// batches, mirroring the PUBLISHED ProjectionOps.computeAll semantics exactly:
//   - root: depth 0, rank 1, path '', path_ids = own id, root_sort_key = -birth,
//     hidden = node.hidden OR conversation.hidden, chain_hidden = hidden;
//   - child: depth = parent+1, rank 1-based among siblings (severity DESC,
//     birth ASC, node_id ASC), path = parent '' ? pad9(rank) : parent + '.' + pad9,
//     path_ids = parent.path_ids + '/' + id, hidden = own hidden, chain_hidden =
//     parent.chain OR own;
//   - aggregates (hidden-aware, children before parents): vdc = sum over
//     VISIBLE children of (1 + child.vdc) (a hidden parent still sums its
//     visible children); latest_activity = hidden ? 0 :
//     max(own eventMax, visible children's latest_activity).
// The result is validated against the INDEPENDENT expected order/aggregates
// (validateSeed spot checks + the server-window equivalence comparison in
// main.mjs/windowcheck.mjs) — any mismatch is a hard failure.
// ---------------------------------------------------------------------------

const DENSE_BATCH_ROOTS = 500; // dense-root batch size (~4k rows per batch)

/**
 * One batch: membership temp table + level-iterative inserts + aggregate pass.
 * PERFORMANCE (first-live defect): the per-node event maxima are materialized
 * ONCE per batch (`df_scale_ev`, one indexed join over node_events) and every
 * level's aggregate pass reuses that temp table — the previous script
 * recomputed the SAME max(source_time) scan over the 1M seeded events at
 * EVERY level (41x for the deep-chain batch alone). Parent/child staging goes
 * through the indexed nodes/parent lookups (idx_nodes_children) and the
 * level rank staging through a bounded per-level temp table; there are no
 * full-forest scans anywhere.
 */
function projectionBatchSql(rootIds, maxDepth) {
  const idList = rootIds.map((id) => `'${id}'`).join(",");
  const parts = [
    `BEGIN;`,
    `DROP TABLE IF EXISTS df_scale_bf;`,
    `CREATE TEMP TABLE df_scale_bf AS
WITH RECURSIVE sub AS (
  SELECT n.node_id, n.parent_id, n.workspace_id, n.conversation_id, n.kind, n.birth, n.severity,
         n.status, n.archived, n.hidden, 0 AS lvl
  FROM nodes n
  WHERE n.forest_id = '${C.FOREST}' AND n.node_id IN (${idList})
  UNION ALL
  SELECT c.node_id, c.parent_id, c.workspace_id, c.conversation_id, c.kind, c.birth, c.severity,
         c.status, c.archived, c.hidden, sub.lvl + 1
  FROM nodes c JOIN sub ON c.parent_id = sub.node_id
  WHERE c.forest_id = '${C.FOREST}'
)
SELECT * FROM sub;`,
    // Event maxima materialized ONCE per batch (single indexed scan of the
    // family's events; every level's aggregate reuses this temp table).
    `DROP TABLE IF EXISTS df_scale_ev;
CREATE TEMP TABLE df_scale_ev AS
SELECT e.node_id, max(e.source_time) AS m
FROM node_events e
JOIN df_scale_bf s ON s.node_id = e.node_id
GROUP BY e.node_id;`,
    // Level 0 (roots).
    `INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
                            conversation_id, kind, parent_id, depth, sibling_rank, path,
                            path_ids, hidden, chain_hidden, birth, severity, status,
                            archived, vdc, latest_activity)
SELECT '${C.FOREST}', s.node_id, s.node_id, -s.birth, s.workspace_id, s.conversation_id,
       s.kind, s.parent_id, 0, 1, '', s.node_id,
       s.hidden OR coalesce(c.hidden, false),
       s.hidden OR coalesce(c.hidden, false),
       s.birth, s.severity, s.status, s.archived, 0, 0
FROM df_scale_bf s
LEFT JOIN conversations c ON c.conversation_id = s.conversation_id AND c.forest_id = '${C.FOREST}'
WHERE s.lvl = 0
ON CONFLICT (forest_id, node_id) DO NOTHING;`,
  ];
  for (let d = 1; d <= maxDepth; d++) {
    parts.push(
      `DROP TABLE IF EXISTS df_scale_rank;
CREATE TEMP TABLE df_scale_rank AS
SELECT s.node_id,
       row_number() OVER (
         PARTITION BY s.parent_id ORDER BY s.severity DESC, s.birth ASC, s.node_id) AS rk
FROM df_scale_bf s
WHERE s.lvl = ${d};`,
      `INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
                              conversation_id, kind, parent_id, depth, sibling_rank, path,
                              path_ids, hidden, chain_hidden, birth, severity, status,
                              archived, vdc, latest_activity)
SELECT '${C.FOREST}', s.node_id, p.root_id, p.root_sort_key, s.workspace_id, s.conversation_id,
       s.kind, s.parent_id, s.lvl, r.rk,
       CASE WHEN p.path = '' THEN lpad(r.rk::text, 9, '0')
            ELSE p.path || '.' || lpad(r.rk::text, 9, '0') END,
       p.path_ids || '/' || s.node_id,
       s.hidden,
       p.chain_hidden OR s.hidden,
       s.birth, s.severity, s.status, s.archived, 0, 0
FROM df_scale_bf s
JOIN df_scale_rank r ON r.node_id = s.node_id
JOIN node_flat p ON p.forest_id = '${C.FOREST}' AND p.node_id = s.parent_id
ON CONFLICT (forest_id, node_id) DO NOTHING;`);
  }
  // Hidden-aware aggregates, children before parents (bottom-up per level).
  // The event maxima come from the ONCE-materialized df_scale_ev temp table
  // (never re-scanned per level); child lookups use idx_node_flat_parent.
  for (let d = maxDepth; d >= 0; d--) {
    parts.push(
      `WITH agg AS (
  SELECT p.node_id,
         coalesce(sum(CASE WHEN NOT ch.hidden THEN 1 + ch.vdc ELSE 0 END), 0) AS v,
         CASE WHEN p.hidden THEN 0 ELSE
           greatest(coalesce(max(CASE WHEN NOT ch.hidden THEN ch.latest_activity END), 0),
                    coalesce(ev.m, 0))
         END AS a
  FROM node_flat p
  JOIN df_scale_bf s ON s.node_id = p.node_id AND s.lvl = ${d}
  LEFT JOIN node_flat ch ON ch.forest_id = '${C.FOREST}' AND ch.parent_id = p.node_id
  LEFT JOIN df_scale_ev ev ON ev.node_id = p.node_id
  WHERE p.forest_id = '${C.FOREST}'
  GROUP BY p.node_id, p.hidden, ev.m
)
UPDATE node_flat nf
SET vdc = agg.v, latest_activity = agg.a
FROM agg
WHERE nf.forest_id = '${C.FOREST}' AND nf.node_id = agg.node_id;`);
  }
  parts.push(
    `DROP TABLE IF EXISTS df_scale_rank;`,
    `DROP TABLE IF EXISTS df_scale_ev;`,
    `DROP TABLE IF EXISTS df_scale_bf;`,
    `COMMIT;`);
  return parts.join("\n\n");
}

// (The 10x repeat's extra-root projection is now ONE combined statement per
//  bounded batch inside buildRepeatScript — it seeds the extra conversations
//  + nodes AND projects node_flat together via INSERT ... RETURNING CTEs,
//  reusing the TRUE inserted source flags. The former separate
//  extraRootBatchSql / repeat-projection pass is removed — no dormant
//  duplicate repeat code, no 2x900k base-table re-read.)

/**
 * The BASE projection build in bounded batches: the base fixture families
 * (claim/wide/deep/failed/dense) — 22 committed batches; the scale family's
 * projection rows are deleted ONCE up front (scoped to n-scale-% so the
 * server's M1 production rows survive) because this is the family's FIRST
 * build. Per-batch transactions keep WAL bounded inside the ephemeral tmpfs.
 * Deterministic id lists from config.
 *
 * The 10x REPEAT phase is NOT here: its 900,000 extra offscreen roots are
 * seeded AND projected by ONE combined statement per bounded batch in
 * buildRepeatScript (INSERT ... RETURNING CTEs), so there is no separate
 * repeat-projection pass and no dormant duplicate repeat code.
 */
export function buildSqlProjectionScript({ phase = "base" } = {}) {
  if (phase !== "base") {
    throw new Error(
      `buildSqlProjectionScript is base-only; the repeat phase uses the COMBINED ` +
      `buildRepeatScript (seed + node_flat project in ONE statement per batch)`);
  }
  const fx = C.FIXTURE;
  const batches = [];
  // Claim roots (depth 0).
  batches.push(projectionBatchSql([0, 1, 2].map((i) => C.claimRootId(i)), 0));
  // Wide root + 30k children (depth 1).
  batches.push(projectionBatchSql([C.wideRootId()], 1));
  // Deep root + 40-deep chain (depth 40).
  batches.push(projectionBatchSql([C.deepRootId()], fx.deepDepth));
  // Failed roots + runs (depth 1).
  batches.push(projectionBatchSql([0, 1, 2, 3, 4].map((i) => C.failedRootId(i)), 1));
  // Dense roots in chunks (depth 1).
  for (let start = 0; start < fx.denseRoots; start += DENSE_BATCH_ROOTS) {
    const chunk = [];
    for (let i = start; i < Math.min(start + DENSE_BATCH_ROOTS, fx.denseRoots); i++) chunk.push(C.denseRootId(i));
    batches.push(projectionBatchSql(chunk, 1));
  }
  // SCOPE: the server seeds the M1 production fixture (SyntheticSeed +
  // ProjectionOps.rebuild) into this SAME forest on first start — those rows
  // are STILL in the DB. The rebuild therefore deletes ONLY the scale family's
  // projection rows (n-scale-%) and rebuilds only the scale roots; the M1
  // projection rows are preserved (the forest-wide projection stays complete
  // and the flat-vs-src count validation holds over the WHOLE forest).
  return `-- scale projection (${phase}): bounded-batch SQL equivalent of ProjectionOps.rebuild\nDELETE FROM node_flat WHERE forest_id = '${C.FOREST}' AND node_id LIKE 'n-scale-%';\n\n${batches.join("\n\n")}`;
}

// --- independent SQL validation ---------------------------------------------------

/** Expected totals for the base phase (exact counts; gate inputs). */
export function expectedBaseCounts() {
  return {
    nodes: C.FIXTURE_NODE_TOTAL,
    conversations:
      C.FIXTURE.claimRoots + 2 + C.FIXTURE.failedRoots + C.FIXTURE.denseRoots,
    events: C.EVENT_TARGET,
  };
}

export function expectedRepeatCounts() {
  const base = expectedBaseCounts();
  return {
    nodes: base.nodes + C.REPEAT.extraRoots,
    conversations: base.conversations + C.REPEAT.extraRoots,
    events: C.EVENT_TARGET, // events are NOT multiplied by the repeat
  };
}

/**
 * Independent SQL validation over the run-owned fixture (synthetic only):
 * exact counts, projection consistency (node_flat rows == source rows, V3
 * ancestor ordinals: depth/path/vdc spot checks, root sort key), and the
 * deterministic top-of-forest window order computed INDEPENDENTLY from
 * `nodes`/`conversations` (the server socket comparison happens in main.mjs).
 */
/**
 * BOUNDED validation-output discipline: EVERY independent check returns ONE
 * summary line `mismatchCount|sampleIds` (sample = at most
 * VALIDATION_SAMPLE_LIMIT ids, alphabetically first) — never a massive row
 * dump (the branching check can legitimately see 30k+ rows on a failure).
 */
export const VALIDATION_SAMPLE_LIMIT = 5;

/**
 * The REQUIRED named independent validation checks (single source of truth:
 * trueDfsChecks + visibilityGrantsChecks below, and the seed-validation gate
 * in budgets.mjs — the gate requires EVERY named check present, not merely a
 * count of entries).
 */
export const REQUIRED_VALIDATION_CHECK_IDS = [
  "true-dfs-deep-chain", "true-dfs-branching",
  "grants-read-eligible", "visibility-flags", "chain-hidden-recursive",
];

/** Wrap a mismatch-row query into the bounded `count|sample` summary form. */
function summaryWrap(innerMismatchSql) {
  return `WITH bad AS (${innerMismatchSql}),
sampled AS (
  SELECT node_id FROM bad ORDER BY node_id LIMIT ${VALIDATION_SAMPLE_LIMIT}
)
SELECT (SELECT count(*) FROM bad)::text || '|'
       || coalesce((SELECT string_agg(node_id, ',' ORDER BY node_id) FROM sampled), '')
       || '' AS summary;`;
}

/**
 * CLAIM-ELIGIBILITY LIVE PREFLIGHT — a SEPARATE, independent set of named
 * checks. It does NOT touch, edit, or reuse the repeat-projection / validation
 * functions (by design; use-separate-functions). Returns `{ id, sql }` checks;
 * each `sql` yields the bounded `count|sample` summary (count = mismatches,
 * MUST be 0 — fail closed). The scale harness runs these at BOTH phase
 * boundaries (before each phase's claim cycles) via `pg.sql`.
 *
 *   claim-conversation-state-exact — every claim-target conversation exists and
 *     is Failed + unarchived + non-hidden (the exact production-policy targets).
 *   claim-root-node-state-exact — every claim-target ROOT node exists, is
 *     kind=Root + Failed + unarchived + non-hidden, and is linked to its
 *     conversation (the sparse Failed read-predicate stays row-accurate).
 *   claim-grants-exact — 'rae' is READ ONLY (has Read, NEVER Claim/Plant); EVERY
 *     OTHER configured actor (claimer 'ana', observer 'ben') holds Claim (actual
 *     config actor IDs; exact per-actor grants).
 *   claim-owner-free — every claim-target conversation has owner_id NULL (the
 *     owner is FREE at the phase boundary). The revision is NOT constrained: after
 *     successful full cycles the rev has ADVANCED (phase 2 rev NOT necessarily 0).
 */
export function buildClaimEligibilityPreflight() {
  const F = C.FOREST;
  const WS = C.SCALE_WS;
  // ACTUAL actor IDs straight from config (never loose literals that could
  // drift from the seeded policy): 'rae' is the READ ONLY reader (NEVER
  // Claim/Plant); EVERY OTHER configured actor (claimer 'ana' + observer
  // 'ben') must hold Claim. This mirrors grantsSql() EXACTLY.
  const actors = C.LOAD.actors;
  const readOnlyReader = "rae";
  const claimers = actors.filter((a) => a !== readOnlyReader);
  const readerLit = `'${readOnlyReader}'`;
  const claimerValues = claimers.map((a) => `('${a}')`).join(",");
  const convValues = [0, 1, 2].map((i) => `('${C.claimConvId(i)}')`).join(",");
  const nodeConvValues = [0, 1, 2]
    .map((i) => `('${C.claimRootId(i)}', '${C.claimConvId(i)}')`).join(",");
  const convList = [0, 1, 2].map((i) => `'${C.claimConvId(i)}'`).join(",");
  // Self-contained bounded `count|sample` wrapper (sample <= VALIDATION_SAMPLE_LIMIT).
  const wrap = (badCte) =>
    `WITH bad AS (${badCte}),
sampled AS (
  SELECT node_id FROM bad ORDER BY node_id LIMIT ${VALIDATION_SAMPLE_LIMIT}
)
SELECT (SELECT count(*) FROM bad)::text || '|'
       || coalesce((SELECT string_agg(node_id, ',' ORDER BY node_id) FROM sampled), '')
       || '' AS summary;`;
  return [
    {
      id: "claim-conversation-state-exact",
      sql: wrap(`SELECT e.conv_id AS node_id
  FROM (VALUES ${convValues}) AS e(conv_id)
  LEFT JOIN conversations c ON c.conversation_id = e.conv_id AND c.forest_id = '${F}' AND c.workspace_id = '${WS}'
  WHERE c.conversation_id IS NULL OR c.status <> 'Failed' OR c.archived OR c.hidden`),
    },
    {
      id: "claim-root-node-state-exact",
      sql: wrap(`SELECT e.node_id
  FROM (VALUES ${nodeConvValues}) AS e(node_id, conv_id)
  LEFT JOIN nodes n ON n.node_id = e.node_id AND n.forest_id = '${F}' AND n.workspace_id = '${WS}'
  WHERE n.node_id IS NULL OR n.kind <> 'Root' OR n.status <> 'Failed'
     OR n.archived OR n.hidden OR n.conversation_id <> e.conv_id`),
    },
    {
      id: "claim-grants-exact",
      sql: wrap(`SELECT g.actor_id || ':' || g.permission || ':reader-not-readonly' AS node_id
  FROM membership_grants g
  WHERE g.forest_id = '${F}' AND g.workspace_id = '${WS}'
    AND g.actor_id = ${readerLit} AND g.permission <> 'Read'
  UNION ALL
  SELECT '${readOnlyReader}:missing-Read' AS node_id
  WHERE NOT EXISTS (SELECT 1 FROM membership_grants
    WHERE forest_id = '${F}' AND workspace_id = '${WS}'
      AND actor_id = ${readerLit} AND permission = 'Read')
  UNION ALL
  SELECT c.actor_id || ':missing-Claim' AS node_id
  FROM (VALUES ${claimerValues}) AS c(actor_id)
  WHERE NOT EXISTS (SELECT 1 FROM membership_grants
    WHERE forest_id = '${F}' AND workspace_id = '${WS}'
      AND actor_id = c.actor_id AND permission = 'Claim')`),
    },
    {
      id: "claim-owner-free",
      sql: wrap(`SELECT c.conversation_id AS node_id
  FROM conversations c
  WHERE c.forest_id = '${F}' AND c.workspace_id = '${WS}' AND c.conversation_id IN (${convList})
    AND c.owner_id IS NOT NULL`),
    },
  ];
}

/**
 * CHEAP BOUNDED TRUE-DFS VALIDATION: independent recursive SQL over the
 * SOURCE tables (nodes — never node_flat as the EXPECTED side) recomputes the
 * projection shape (depth, path, path_ids, root attribution, sibling rank)
 * for a bounded sample of every family. Each check yields the bounded
 * `count|sample` summary; ANY count > 0 fails (fail closed).
 *   (1) deep chain: linear 40-level recursion (rank always 1) — full
 *       depth/path/path_ids/root equality via row-value comparison.
 *   (2) branching families: wide-root children (full set, indexed joins),
 *       dense roots 0-2 + runs, claim roots, [+ extra roots on repeat] —
 *       recursion + source-table sibling window (severity DESC, birth ASC,
 *       node_id ASC); roots expected rank 1 / path '' / path_ids self.
 */
export function trueDfsChecks({ repeat = false } = {}) {
  const F = C.FOREST;
  const checks = [];
  checks.push({
    id: "true-dfs-deep-chain",
    sql: summaryWrap(`WITH RECURSIVE chain AS (
  SELECT n.node_id, 0 AS depth, ''::text AS path, n.node_id::text AS path_ids, n.node_id AS root_id
  FROM nodes n WHERE n.forest_id = '${F}' AND n.node_id = '${C.deepRootId()}'
  UNION ALL
  SELECT c.node_id, ch.depth + 1,
         CASE WHEN ch.depth = 0 THEN '000000001' ELSE ch.path || '.000000001' END,
         ch.path_ids || '/' || c.node_id, ch.root_id
  FROM nodes c JOIN chain ch ON c.parent_id = ch.node_id
  WHERE c.forest_id = '${F}' AND ch.depth < ${C.FIXTURE.deepDepth + 16}
)
SELECT c.node_id
FROM chain c
LEFT JOIN node_flat nf ON nf.forest_id = '${F}' AND nf.node_id = c.node_id
WHERE nf.node_id IS NULL
   OR (nf.depth, nf.path, nf.path_ids, nf.root_id) <> (c.depth, c.path, c.path_ids, c.root_id)`),
  });
  const branchRoots = [
    C.wideRootId(), C.denseRootId(0), C.denseRootId(1), C.denseRootId(2),
    C.claimRootId(0), C.claimRootId(1), C.claimRootId(2),
  ];
  if (repeat) branchRoots.push(C.extraRootId(0), C.extraRootId(1));
  const rootList = branchRoots.map((id) => `'${id}'`).join(",");
  checks.push({
    id: "true-dfs-branching",
    sql: summaryWrap(`WITH RECURSIVE src AS (
  SELECT n.node_id, n.parent_id, n.birth, n.severity, 0 AS depth, n.node_id AS root_id
  FROM nodes n WHERE n.forest_id = '${F}' AND n.node_id IN (${rootList})
  UNION ALL
  SELECT c.node_id, c.parent_id, c.birth, c.severity, s.depth + 1, s.root_id
  FROM nodes c JOIN src s ON c.parent_id = s.node_id
  WHERE c.forest_id = '${F}' AND s.depth < ${C.FIXTURE.deepDepth + 16}
),
ranked AS (
  SELECT s.node_id, s.parent_id, s.depth, s.root_id, s.birth,
         CASE WHEN s.parent_id IS NULL THEN 1
              ELSE row_number() OVER (PARTITION BY s.parent_id
                    ORDER BY s.severity DESC, s.birth ASC, s.node_id)
         END AS r
  FROM src s
)
SELECT r.node_id
FROM ranked r
LEFT JOIN node_flat nf ON nf.forest_id = '${F}' AND nf.node_id = r.node_id
WHERE nf.node_id IS NULL
   OR nf.depth <> r.depth
   OR nf.root_id <> r.root_id
   OR nf.sibling_rank <> r.r
   OR (r.depth = 0 AND (nf.path <> '' OR nf.path_ids <> r.node_id
                        OR nf.root_sort_key <> -r.birth))
   OR (r.depth = 1 AND (nf.path <> lpad(r.r::text, 9, '0')
                        OR nf.path_ids <> r.root_id || '/' || r.node_id))`),
  });
  return checks;
}

/**
 * INDEPENDENT GRANTS + VISIBILITY VALIDATION (all set/recursive, source-table
 * driven — node_flat is only ever the COMPARISON side; every check returns
 * the bounded `count|sample` summary):
 *   (1) grants-read-eligible: every scale projection row must be readable by
 *       EVERY synthetic actor in LOAD.actors (the fixture grants Read on the
 *       row's OWN workspace — ws-scale — to ana/ben/rae; the actor list and
 *       the 'Read' literal come from config/fixture, never a guess) — any row
 *       missing a grant is a mismatch;
 *   (2) visibility-flags: node_flat.hidden must EQUAL the source truth
 *       (nodes.hidden OR conversations.hidden — the V5 per-row resolvedHidden)
 *       for every scale row;
 *   (3) chain-hidden-recursive: an independent recursive walk over the SOURCE
 *       nodes recomputes chain_hidden for the ENTIRE scale family and compares
 *       it with node_flat. V5 SEMANTICS (darkforest_conversation_visibility_
 *       refresh): chain_hidden(n) is the OR of the LIVE resolvedHidden
 *       (nodes.hidden OR conversations.hidden) over n's WHOLE ancestry — the
 *       recursive term therefore emits the CHILD id (n.node_id, NEVER the
 *       parent k.node_id — emitting the parent repeats the walk forever) and
 *       includes the CURRENT CHILD's conversation hidden at EVERY level.
 *       BOUNDED TWO-CLASS DESIGN (1M-node performance): the walk reads ONE
 *       MATERIALIZED base-only subset (base_src: the base family in a single
 *       bounded scan, extras EXCLUDED) WITH THE CONVERSATIONS JOIN FOLDED IN
 *       EXACTLY ONCE — the forest-scoped resolved hidden flag AND the
 *       exact-identity scope_ok flag are computed per base row inside
 *       base_src, so the anchor/STEP read flags SOLELY from the materialized
 *       subset and the recursion NEVER joins conversations per depth (the
 *       repeat-phase conversations table — 908,752 rows — can no longer be
 *       re-scanned per walk level). The anchor enumerates the base root
 *       families from config counts against it, the recursive STEP probes
 *       children against it and EXCLUDES the extra family TOO (a corrupted
 *       extra-with-parent must fall into the coverage class, never the walk),
 *       and the coverage anti-join REUSES it: whatever the planner does per
 *       depth, it can NEVER repeat a million-row nodes scan (the recursion is
 *       structurally restricted to the 100k base subset). A depth guard
 *       (fixture depth + margin) caps every walk (a cycle runs to the guard
 *       and is caught by the duplicate-visit class). The 900k EXTRA leaf
 *       roots are ISOLATED from the walk: ONE extra-family scan (extra_split)
 *       feeds ALL extra classes — childless leaves (flat set-based
 *       resolvedHidden comparison), parented extras (coverage corruption),
 *       and the scope_ok flag.
 *       SCOPE FAILS CLOSED EXPLICITLY — and a LEFT + forest-only join with
 *       coalesce(false) does NOT prove it (coalesce(NULL,false)=false can
 *       EQUAL a visible projection row: a vacuous pass). Instead a dedicated
 *       SCOPE-INVALID class requires EVERY scale node's conversation to
 *       resolve by EXACT identity in the node's OWN forest AND workspace
 *       (wrong forest, wrong workspace, or missing => NOT scope_ok =>
 *       mismatch), emitted INDEPENDENTLY of the walk and of chain_hidden
 *       values, for EVERY node (base_src carries the folded scope_ok for
 *       every base node — walked or orphan, every child; extra_split carries
 *       scope_ok for every extra). The walk's resolved flag is the
 *       forest-scoped fold inside base_src, so the chain comparison mirrors
 *       the projection's source truth EXACTLY on clean data. `visits` is
 *       MATERIALIZED exactly once and carries the walk's
 *       count (cycle duplicates) AND the per-node chain value forward via
 *       bool_or — NOT max: PostgreSQL has NO max(boolean) aggregate; single-
 *       parent ancestry => identical across visits, and under a cycle the
 *       duplicate class already fails the check (fail closed preserved) — so
 *       the chain CTE is referenced exactly ONCE. Coverage: the base-family
 *       anti-join against visits is BOUNDED (100k — never the old 1M-row
 *       covered UNION / anti-join); node_flat probes drop to ONE pass per
 *       side (~1M total, previously ~2M).
 * COVERAGE: every scale node must be covered EXACTLY ONCE — missing visits,
 * duplicate visits, parented-extra corruption, isolated-leaf mismatches and
 * projection rows absent from node_flat are all mismatch classes (no vacuous
 * pass on missing rows). ANY mismatch count > 0 fails sqlValidationOk
 * (fail closed; bounded evidence).
 */
export function visibilityGrantsChecks() {
  const F = C.FOREST;
  const guard = C.FIXTURE.deepDepth + 16; // bounded-visit depth/cycle guard
  const grantExists = (actor) => `EXISTS (SELECT 1 FROM membership_grants mg
         WHERE mg.forest_id = nf.forest_id AND mg.actor_id = '${actor}'
           AND mg.workspace_id = nf.workspace_id AND mg.permission = 'Read')`;
  const allGrants = C.LOAD.actors.map(grantExists).join(" AND ");
  return [
    {
      id: "grants-read-eligible",
      sql: summaryWrap(`SELECT nf.node_id
FROM node_flat nf
WHERE nf.forest_id = '${F}' AND nf.node_id LIKE 'n-scale-%'
  AND NOT (${allGrants})`),
    },
    {
      id: "visibility-flags",
      sql: summaryWrap(`SELECT nf.node_id
FROM node_flat nf
JOIN nodes n ON n.node_id = nf.node_id AND n.forest_id = nf.forest_id
LEFT JOIN conversations c ON c.conversation_id = nf.conversation_id AND c.forest_id = nf.forest_id
WHERE nf.forest_id = '${F}' AND nf.node_id LIKE 'n-scale-%'
  AND nf.hidden <> (n.hidden OR coalesce(c.hidden, false))`),
    },
    {
      id: "chain-hidden-recursive",
      sql: summaryWrap(`WITH RECURSIVE base_src AS MATERIALIZED (
  -- ONE bounded scan of the base family ONLY (extras EXCLUDED), materialized
  -- ONCE — WITH THE CONVERSATIONS JOIN FOLDED IN EXACTLY ONCE: the forest-
  -- scoped resolved hidden flag AND the exact-identity scope_ok flag are
  -- computed per base row HERE, so the recursion reads flags SOLELY from
  -- this materialized subset and NEVER joins conversations per depth (the
  -- repeat-phase conversations table — 908,752 rows — can no longer be
  -- re-scanned per walk level). The recursion AND the coverage/scope classes
  -- re-read this 100k subset instead of the 1M-row nodes table — whatever the
  -- planner does per depth, it can NEVER repeat a million-row scan.
  -- Family-scoped (NOT config-scoped): a planted/renamed base root is still
  -- inside this subset.
  SELECT n.node_id, n.forest_id, n.workspace_id, n.parent_id, n.hidden, n.conversation_id,
         (n.hidden OR coalesce(c.hidden, false)) AS resolved_hidden,
         (c.conversation_id IS NOT NULL AND c.workspace_id = n.workspace_id) AS scope_ok
  FROM nodes n
  LEFT JOIN conversations c ON c.conversation_id = n.conversation_id AND c.forest_id = n.forest_id
  WHERE n.forest_id = '${F}' AND n.node_id LIKE 'n-scale-%'
    AND n.node_id NOT LIKE 'n-scale-extra-%'
),
chain AS (
  -- ANCHOR: bounded enumeration of the base root families (config counts),
  -- joined against the materialized base subset (no seq scan, NO conversations
  -- join — the resolved flag is read from base_src). A root not enumerated
  -- here is STILL caught by the coverage anti-join below.
  SELECT n.node_id, 0 AS depth, n.resolved_hidden AS ch
  FROM (
    SELECT 'n-scale-claim-' || g AS id FROM generate_series(0, ${C.FIXTURE.claimRoots - 1}) g
    UNION ALL SELECT 'n-scale-wide-root'
    UNION ALL SELECT 'n-scale-deep-root'
    UNION ALL SELECT 'n-scale-failed-' || g FROM generate_series(0, ${C.FIXTURE.failedRoots - 1}) g
    UNION ALL SELECT 'n-scale-dense-' || g FROM generate_series(0, ${C.FIXTURE.denseRoots - 1}) g
  ) e
  JOIN base_src n ON n.node_id = e.id AND n.forest_id = '${F}' AND n.parent_id IS NULL
  UNION ALL
  -- STEP: child probes against the materialized base subset; the extra family
  -- is EXCLUDED HERE TOO (a corrupted extra-with-parent must fall into the
  -- coverage class, never the walk). The depth guard bounds cycles (caught
  -- by the duplicate class). NO conversations join in the recursion: the
  -- resolved hidden flag comes SOLELY from the base_src fold (forest-scoped —
  -- the projection's source truth). SCOPE safety is a separate explicit class
  -- below reading base_src.scope_ok — a LEFT join + coalesce alone would PASS
  -- VACUOUSLY for a missing/cross-forest/cross-workspace conversation
  -- (coalesce(NULL,false) can equal a visible projection row).
  SELECT n.node_id, k.depth + 1,
         (k.ch OR n.resolved_hidden)
  FROM base_src n
  JOIN chain k ON n.parent_id = k.node_id
  WHERE n.forest_id = '${F}' AND k.depth < ${guard}
    AND n.node_id NOT LIKE 'n-scale-extra-%'
),
-- ONE materialized pass over the walk: count(*) detects cycles (duplicate
-- visits) and bool_or(ch) carries the per-node chain value forward — bool_or,
-- NOT max: PostgreSQL has NO max(boolean) aggregate. A node has single-parent
-- ancestry => identical across visits; under a cycle v>1 already fails the
-- check (fail closed preserved). The chain CTE is referenced EXACTLY ONCE.
visits AS MATERIALIZED (
  SELECT node_id, count(*) AS v, bool_or(ch) AS ch FROM chain GROUP BY node_id
),
-- ONE extra-family scan feeds ALL extra classes: childless leaves (flat
-- resolvedHidden comparison), parented extras (coverage corruption) AND the
-- scope_ok flag (EXACT-identity conversation resolution: same forest AND same
-- workspace — a missing/cross-forest/cross-workspace reference is an explicit
-- mismatch, NOT laundered by coalesce(NULL,false)=false). The ch join stays
-- forest-scoped (the projection's source truth); scope_ok is independent.
extra_split AS (
  SELECT n.node_id, (n.hidden OR coalesce(c.hidden, false)) AS ch,
         (n.parent_id IS NULL) AS is_leaf,
         (c.conversation_id IS NOT NULL AND c.workspace_id = n.workspace_id) AS scope_ok
  FROM nodes n
  LEFT JOIN conversations c ON c.conversation_id = n.conversation_id AND c.forest_id = n.forest_id
  WHERE n.forest_id = '${F}' AND n.node_id LIKE 'n-scale-extra-%'
),
bad_rows AS (
  -- Walked rows: a projection row must EXIST (fail closed on missing rows)
  -- and chain_hidden must equal.
  SELECT v.node_id
  FROM visits v
  LEFT JOIN node_flat nf ON nf.forest_id = '${F}' AND nf.node_id = v.node_id
  WHERE nf.node_id IS NULL OR nf.chain_hidden <> v.ch
  UNION ALL
  -- Extra leaves: the same flat comparison; parented extras: coverage class;
  -- scope-invalid extras (NOT scope_ok): explicit mismatch REGARDLESS of the
  -- chain value (a missing/cross-forest/cross-workspace conversation).
  SELECT es.node_id
  FROM extra_split es
  LEFT JOIN node_flat nf ON nf.forest_id = '${F}' AND nf.node_id = es.node_id
  WHERE NOT es.is_leaf OR nf.node_id IS NULL OR nf.chain_hidden <> es.ch OR NOT es.scope_ok
  UNION ALL
  -- Duplicate visits = a cycle ran the walk through a node.
  SELECT v.node_id FROM visits v WHERE v.v > 1
  UNION ALL
  -- SCOPE-INVALID (base family — EVERY node: walked or orphan, every child):
  -- the conversation must resolve by EXACT identity in the node's OWN forest
  -- AND workspace. The exact-identity resolution is FOLDED into the
  -- MATERIALIZED base_src ONCE (scope_ok); wrong forest / wrong workspace /
  -- missing => NOT scope_ok => explicit mismatch, emitted INDEPENDENTLY of
  -- the walk and of chain_hidden values (a LEFT join + coalesce alone would
  -- PASS VACUOUSLY). Reuses the materialized base subset (100k flag reads —
  -- bounded); does NOT depend on any prior comparison.
  SELECT n.node_id
  FROM base_src n
  WHERE NOT n.scope_ok
  UNION ALL
  -- BOUNDED coverage: base-family nodes the walk never reached (orphans,
  -- planted roots, broken/cross-forest parent links) — the anti-join REUSES
  -- the materialized base subset (100k — never a 1M-row UNION/anti-join).
  SELECT n.node_id
  FROM base_src n
  WHERE NOT EXISTS (SELECT 1 FROM visits v WHERE v.node_id = n.node_id)
)
SELECT node_id FROM bad_rows`),
    },
  ];
}

/**
 * Parse ONE bounded `count|sample` validation summary line STRICTLY (pure).
 * `count` is the mismatch-row count, `sample` up to VALIDATION_SAMPLE_LIMIT
 * comma-separated mismatch ids. STRICT rules (fail closed, never a vacuous 0):
 *  - missing separator, empty line, or a non-integer count -> mismatches = -1
 *  - a SURPLUS sample with a ZERO count (e.g. "0|id") is contradictory
 *    (0 mismatches yet a sample id?)                 -> mismatches = -1
 *  - count > 0 is a real mismatch (fails via mismatches !== 0 downstream)
 * A clean zero is exactly "0|" (zero count, EMPTY sample) -> mismatches = 0.
 */
export function parseCountSampleSummary(line) {
  const s = String(line ?? "");
  const pipe = s.indexOf("|");
  const countStr = pipe >= 0 ? s.slice(0, pipe) : "";
  const sampleStr = pipe >= 0 ? s.slice(pipe + 1) : "";
  const count = /^-?\d+$/.test(countStr.trim()) ? parseInt(countStr.trim(), 10) : null;
  const surplusZero = count === 0 && sampleStr.trim() !== "";
  return {
    mismatches: count === null || surplusZero ? -1 : count,
    sample: sampleStr ? sampleStr.split(",").filter(Boolean).slice(0, VALIDATION_SAMPLE_LIMIT) : [],
  };
}

export async function validateSeed(pg, expected, { repeat = false } = {}) {
  const out = { nodesActual: null, nodesExpected: expected.nodes, nodesValidated: false,
    conversationsActual: null, conversationsExpected: expected.conversations, conversationsValidated: false,
    eventsActual: null, eventsExpected: expected.events, eventsValidated: false,
    eventsSeedActual: null, eventsLoadActual: null, eventsUnexpectedData: null,
    projectionRowsActual: null, sourceRowsActual: null, projectionValidated: false,
    sqlValidationOk: false, sqlValidationDetail: "", spotChecks: [] };

  const nodes = await pg.count(
    `SELECT count(*) FROM nodes WHERE forest_id = '${F}' AND node_id LIKE 'n-scale-%'`);
  out.nodesActual = nodes;
  out.nodesValidated = nodes === expected.nodes;

  const convs = await pg.count(
    `SELECT count(*) FROM conversations WHERE forest_id = '${F}' AND conversation_id LIKE 'conv-scale-%'`);
  out.conversationsActual = convs;
  out.conversationsValidated = convs === expected.conversations;

  // Independent event counts on the scale ids (seed + paced load TOGETHER):
  //   eventsActual      = TOTAL scale-id events (seed 1M + load additions);
  //   eventsSeedActual  = seed-payload events — EXACTLY the 1M target in BOTH
  //                       phases (never a manufactured count);
  //   eventsLoadActual  = total - seed (the paced-load additions so far);
  //   eventsUnexpected  = any other payload — MUST be 0.
  // The base phase validates BEFORE any ingest (load additions must be 0);
  // the repeat phase validates AFTER the base hold, so its load additions are
  // the base-phase ingest — the run-level event-growth-exact gate compares
  // eventsActual against base seed + MEASURED base ingest events (the gate
  // equality stays exact; nothing here fabricates it).
  const evLine = (await pg.sql(scaleEventsSummarySql())).split("\n").filter(Boolean)[0] ?? "";
  const [seedStr, totalStr, unexpectedStr] = evLine.split("|");
  const toInt = (s) => (/^-?\d+$/.test(String(s ?? "").trim()) ? parseInt(String(s).trim(), 10) : null);
  out.eventsSeedActual = toInt(seedStr);
  out.eventsActual = toInt(totalStr);
  out.eventsUnexpectedData = toInt(unexpectedStr);
  out.eventsLoadActual = out.eventsActual !== null && out.eventsSeedActual !== null
    ? out.eventsActual - out.eventsSeedActual : null;
  out.eventsValidated = out.eventsSeedActual === expected.events &&
    Number.isFinite(out.eventsActual) && out.eventsActual >= expected.events &&
    out.eventsUnexpectedData === 0 &&
    (!repeat ? out.eventsLoadActual === 0 : out.eventsLoadActual >= 0);

  // Projection consistency: node_flat mirrors `nodes` for the forest (M1 seed
  // rows included on both sides — the rebuild covers the whole forest).
  const flat = await pg.count(`SELECT count(*) FROM node_flat WHERE forest_id = '${F}'`);
  const src = await pg.count(`SELECT count(*) FROM nodes WHERE forest_id = '${F}'`);
  out.projectionRowsActual = flat;
  out.sourceRowsActual = src;
  out.projectionValidated = flat === src && flat > 0;

  // V3 ancestor-ordinal spot checks (deep chain depth/path/path_ids, wide-root
  // vdc + first-child rank/path, root sort key, extra-root shape).
  const deepDepth = await pg.sqlRow(
    `SELECT depth FROM node_flat WHERE forest_id = '${F}' AND node_id = 'n-scale-deep-${C.FIXTURE.deepDepth}'`);
  const deepOk = deepDepth !== null && parseInt(deepDepth[0], 10) === C.FIXTURE.deepDepth;
  out.spotChecks.push({ id: "deep-depth", ok: deepOk, value: deepDepth?.[0] ?? null });

  const deepPath = await pg.sqlRow(
    `SELECT path, path_ids FROM node_flat WHERE forest_id = '${F}' AND node_id = 'n-scale-deep-${C.FIXTURE.deepDepth}'`);
  const deepPathOk = deepPath !== null &&
    (deepPath[0].split(".").length === C.FIXTURE.deepDepth) &&
    deepPath[0].split(".").every((seg) => seg.length === 9) &&
    deepPath[1].startsWith("n-scale-deep-root/");
  out.spotChecks.push({ id: "deep-path", ok: deepPathOk, value: deepPath ? `${deepPath[0].slice(0, 20)}...` : null });

  const wideVdc = await pg.sqlRow(
    `SELECT vdc FROM node_flat WHERE forest_id = '${F}' AND node_id = 'n-scale-wide-root'`);
  const wideOk = wideVdc !== null && parseInt(wideVdc[0], 10) === C.FIXTURE.wideChildren;
  out.spotChecks.push({ id: "wide-vdc", ok: wideOk, value: wideVdc?.[0] ?? null });

  const wideChild0 = await pg.sqlRow(
    `SELECT sibling_rank, path, root_id, root_sort_key FROM node_flat
     WHERE forest_id = '${F}' AND node_id = 'n-scale-wide-0'`);
  const wideChildOk = wideChild0 !== null &&
    wideChild0[0] === "1" && wideChild0[1] === "000000001" &&
    wideChild0[2] === "n-scale-wide-root" &&
    wideChild0[3] === String(-C.births().wideRoot);
  out.spotChecks.push({ id: "wide-child0", ok: wideChildOk, value: wideChild0?.join("/") ?? null });

  const sortKey = await pg.sqlRow(
    `SELECT root_sort_key FROM node_flat WHERE forest_id = '${F}' AND node_id = 'n-scale-claim-0'`);
  const sortOk = sortKey !== null && parseInt(sortKey[0], 10) === -(C.births().claim[0]);
  out.spotChecks.push({ id: "root-sort-key", ok: sortOk, value: sortKey?.[0] ?? null });

  if (repeat) {
    // Extra offscreen roots: depth-0 shape (own root, empty path, no events).
    const extraRow = await pg.sqlRow(
      `SELECT depth, sibling_rank, path, vdc, latest_activity, root_id
       FROM node_flat WHERE forest_id = '${F}' AND node_id = 'n-scale-extra-0'`);
    const extraOk = extraRow !== null &&
      extraRow[0] === "0" && extraRow[1] === "1" && extraRow[2] === "" &&
      extraRow[3] === "0" && extraRow[4] === "0" && extraRow[5] === "n-scale-extra-0";
    out.spotChecks.push({ id: "extra-root-shape", ok: extraOk, value: extraRow?.join("/") ?? null });
  }

  // Independent validation (source-table driven): the bounded TRUE-DFS shape
  // checks PLUS the grants/V5-visibility checks. Every check returns ONE
  // bounded `count|sample` summary line; ANY count > 0 (or a malformed/missing
  // line) fails sqlValidationOk — fail closed, never a massive row dump.
  out.trueDfs = [];
  for (const chk of [...trueDfsChecks({ repeat }), ...visibilityGrantsChecks()]) {
    const line = (await pg.sql(chk.sql)).split("\n").filter(Boolean)[0] ?? "";
    // STRICT parse (shared pure helper): malformed/missing summaries AND a
    // zero-count-with-surplus-sample both fail closed as mismatches = -1.
    const parsed = parseCountSampleSummary(line);
    out.trueDfs.push({ id: chk.id, mismatches: parsed.mismatches, sample: parsed.sample });
  }
  const trueDfsOk = out.trueDfs.length > 0 && out.trueDfs.every((t) => t.mismatches === 0);

  out.sqlValidationOk = out.nodesValidated && out.conversationsValidated &&
    out.eventsValidated && out.projectionValidated && trueDfsOk &&
    out.spotChecks.every((s) => s.ok);
  out.sqlValidationDetail = `nodes=${out.nodesActual}/${out.nodesExpected} convs=${out.conversationsActual}/${out.conversationsExpected} ` +
    `eventsSeed=${out.eventsSeedActual}/${out.eventsExpected} eventsTotal=${out.eventsActual} load=${out.eventsLoadActual} unexpected=${out.eventsUnexpectedData} ` +
    `flat=${out.projectionRowsActual}/${out.sourceRowsActual} ` +
    `spot=[${out.spotChecks.map((s) => `${s.id}:${s.ok ? "ok" : "BAD"}=${s.value}`).join(", ")}]` +
    (repeat ? ` (repeat phase; extraRoots=${C.REPEAT.extraRoots})` : "");
  return out;
}

/**
 * The deterministic top-of-forest window order, computed INDEPENDENTLY from
 * the source tables (roots: birth DESC, node_id ASC; hidden-excluded). Used
 * to compare against the server socket's first window rows.
 */
export function expectedTopWindowSql(limit = 12) {
  return `SELECT n.node_id
FROM nodes n
JOIN conversations c ON c.conversation_id = n.conversation_id AND c.forest_id = n.forest_id
WHERE n.forest_id = '${F}' AND n.kind = 'Root' AND NOT n.hidden AND NOT c.hidden
ORDER BY n.birth DESC, n.node_id ASC
LIMIT ${limit};`;
}

/**
 * Expected DFS row prefix for the top window (the server's first rows),
 * computed INDEPENDENTLY from config: roots birth DESC/node_id ASC, then the
 * first root's children (severity DESC => wide-0 first) before the next root.
 * Used to compare against the server socket's first window rows.
 */
export function expectedDfsPrefix(count = 12) {
  const b = C.births();
  const roots = [];
  for (let i = 0; i < C.FIXTURE.claimRoots; i++) roots.push({ id: C.claimRootId(i), birth: b.claim[i], wide: false });
  roots.push({ id: C.wideRootId(), birth: b.wideRoot, wide: true });
  roots.push({ id: C.deepRootId(), birth: b.deepRoot, wide: false });
  for (let i = 0; i < C.FIXTURE.failedRoots; i++) roots.push({ id: C.failedRootId(i), birth: b.failed[i], wide: false });
  for (let i = 0; i < C.FIXTURE.denseRoots; i++) roots.push({ id: C.denseRootId(i), birth: b.dense[i], wide: false });
  roots.sort((x, y) => (y.birth - x.birth) || x.id.localeCompare(y.id));
  const rows = [];
  for (const r of roots) {
    if (rows.length >= count) break;
    rows.push(r.id);
    if (r.wide) {
      for (let i = 0; i < C.FIXTURE.wideChildren && rows.length < count; i++) {
        rows.push(C.wideChildId(i));
      }
    }
  }
  return rows;
}

/**
 * Independent DB order for an ANCHORED window — the PRODUCTION window is
 * FOREST-WIDE, NOT root-scoped (PgStore.regularWindow: two bounded keyset
 * seeks around the anchor's structural key `(root_sort_key, root_id, path)`
 * over ALL eligible rows; verified live first-run: a deep-chain anchor's wire
 * window carried 42+1+47=90 rows spanning neighbouring root families, and a
 * wide-root anchor carried only the 3 claim roots before it + 1 + 232=236).
 * The structural order is `root_sort_key ASC` (= -birth ASC = BIRTH DESC:
 * newest root family first), then `root_id`, then `path` (padded-rank path —
 * lexicographic order within a subtree IS the DFS pre-order). The slice
 * mirrors the ACTUAL PRODUCTION wire mask:
 *   - the server reads the EXTENDED window (before+overscan .. after+overscan,
 *     M2Records.extendedParams) and sends ALL of it (geometry + overscan parts),
 *     so the expected mask uses the same extended bounds (windowcheck.overscanRows);
 *   - eligibility applies the depth bound (`n.depth <= depth`, WindowRequest.maxDepth
 *     = the watch `depth` param), so rows deeper than `depth` are excluded BEFORE
 *     ranking — the mask matches the ACTUAL depth (validated, not assumed).
 * `rootId` is retained in the signature for call-site clarity only (the window
 * is forest-wide); `anchorNodeId` must be an eligible row. Returns node ids in
 * canonical slot (structural) order, one per line. An anchor absent from the
 * ordered set yields an EMPTY expectation (the cmp fails closed, never passes).
 */
export function expectedWindowDfsSql({ rootId, anchorNodeId, before, after, depth }) {
  if (!Number.isInteger(before) || before < 0 || !Number.isInteger(after) || after < 0) {
    throw new Error("expectedWindowDfsSql: before/after must be non-negative integers");
  }
  if (!Number.isInteger(depth) || depth < 1) {
    throw new Error("expectedWindowDfsSql: depth must be a positive integer");
  }
  void rootId; // forest-wide window: no root scoping (see doc above)
  const extra = overscanRows(before, after);
  const lo = before + extra;
  const hi = after + extra;
  return `WITH ordered AS (
  SELECT node_id,
         row_number() OVER (ORDER BY root_sort_key, root_id, path) - 1 AS i
  FROM node_flat
  WHERE forest_id = '${F}' AND depth <= ${depth}
),
anchor AS (
  SELECT i FROM ordered WHERE node_id = '${anchorNodeId}'
)
SELECT node_id FROM ordered
WHERE i >= (SELECT i FROM anchor) - ${lo}
  AND i <= (SELECT i FROM anchor) + ${hi}
ORDER BY i;`;
}

/**
 * INDEPENDENT POST-HOLD PROJECTION-ACTIVITY EQUIVALENCE (per phase, after the
 * hold): recomputes the expected `latest_activity` for EVERY node of the
 * dense-root families the paced ingest actually touched (batch b targets dense
 * root b % denseRoots, so the touched roots are exactly the first
 * min(batches, denseRoots) dense roots) DIRECTLY from the source tables
 * (`nodes` + `node_events` — never from node_flat or from the ingest loop's
 * own bookkeeping):
 *   - a RUN node's expected latest_activity = max source_time over ITS OWN
 *     events (leaf subtree);
 *   - a ROOT node's expected value = max source_time over the WHOLE visible
 *     family (root + runs — the root's visible subtree);
 *   - nothing in the fixture is hidden, so the hidden-aware zero rule never
 *     fires (and the ingest GREATEST can only equal the current max because
 *     ingest times exceed every seed time).
 * A row missing from node_flat is ITSELF a mismatch (never a vacuous skip).
 * Output is ONE bounded summary line `mismatchCount|checkedRowCount|sample`
 * (sample <= VALIDATION_SAMPLE_LIMIT ids): ANY mismatch count > 0 fails the
 * `ingest-activity-exact` gate, and the checked-row count must EQUAL the
 * exact expected coverage (touched families x (1 + denseRunsPerRoot)) —
 * fail closed, no massive output, no synthetic evidence. Bounded: only the
 * touched families, indexed parent/PK lookups — no full-forest scan.
 */
export function postHoldActivityCheckSql({ batches }) {
  if (!Number.isInteger(batches) || batches < 1) {
    throw new Error(`postHoldActivityCheckSql: batches must be a positive integer (got ${batches})`);
  }
  const touched = Math.min(batches, C.FIXTURE.denseRoots);
  // Bounded summary output: `mismatchCount|checkedRowCount|sampleIds` — the
  // checked-row count lets the gate verify EXACT coverage (touched families
  // x (1 + denseRunsPerRoot)); a row missing from node_flat is itself a
  // mismatch (never a vacuous skip).
  return `WITH touched AS (
  SELECT n.node_id AS root_id
  FROM nodes n
  WHERE n.forest_id = '${F}' AND n.kind = 'Root' AND n.node_id LIKE 'n-scale-dense-%'
    AND (substring(n.node_id from 'n-scale-dense-([0-9]+)')::bigint) < ${touched}
),
fam AS (
  SELECT t.root_id, t.root_id AS node_id FROM touched t
  UNION
  SELECT t.root_id, n.node_id
  FROM touched t JOIN nodes n ON n.parent_id = t.root_id
  WHERE n.forest_id = '${F}'
),
own AS (
  SELECT f.node_id, max(e.source_time) AS m
  FROM fam f JOIN node_events e ON e.node_id = f.node_id
  GROUP BY f.node_id
),
fam_max AS (
  SELECT f.root_id, max(o.m) AS m
  FROM fam f JOIN own o ON o.node_id = f.node_id
  GROUP BY f.root_id
),
bad AS (
  SELECT f.node_id
  FROM fam f
  LEFT JOIN own o ON o.node_id = f.node_id
  JOIN fam_max fm ON fm.root_id = f.root_id
  LEFT JOIN node_flat nf ON nf.forest_id = '${F}' AND nf.node_id = f.node_id
  WHERE nf.node_id IS NULL
     OR nf.latest_activity <> (CASE WHEN f.node_id = f.root_id THEN coalesce(fm.m, 0)
                                    ELSE coalesce(o.m, 0) END)
)
SELECT (SELECT count(*) FROM bad)::text || '|'
       || (SELECT count(*) FROM fam)::text || '|'
       || coalesce((SELECT string_agg(node_id, ',' ORDER BY node_id)
                    FROM (SELECT node_id FROM bad ORDER BY node_id LIMIT ${VALIDATION_SAMPLE_LIMIT}) s), '')
       || '' AS summary;`;
}

/**
 * DB-authorized claim state for the conversation ids of one window (badge
 * equivalence): convId -> { owner, rev }.
 */
export function expectedBadgeStateSql(convIds) {
  const list = convIds.map((id) => `'${id}'`).join(",");
  return `SELECT conversation_id, coalesce(owner_id, ''), claim_rev
FROM conversations
WHERE forest_id = '${F}' AND conversation_id IN (${list});`;
}
