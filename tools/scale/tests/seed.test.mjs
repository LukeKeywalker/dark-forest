// Pure-logic self-tests for the scale seed generator (no stack touched).
import test from "node:test";
import assert from "node:assert/strict";
import * as C from "../harness/config.mjs";
import {
  buildSeedScript, buildRepeatScript, REPEAT_BATCH, buildAnalyzeScript, buildEventScript,
  buildSqlProjectionScript, trueDfsChecks, visibilityGrantsChecks,
  expectedBaseCounts, expectedRepeatCounts, expectedDfsPrefix, expectedTopWindowSql,
  expectedWindowDfsSql, expectedBadgeStateSql, postHoldActivityCheckSql,
  scaleEventsSummarySql, SEED_EVENT_DATA, LOAD_EVENT_DATA, VALIDATION_SAMPLE_LIMIT,
  REQUIRED_VALIDATION_CHECK_IDS, buildClaimEligibilityPreflight, parseCountSampleSummary,
} from "../harness/seed.mjs";

test("seed SQL: bigint event-time cast (no int4 overflow) + M1-scoped projection DELETE + true-DFS checks", () => {
  const ev = buildEventScript(1_000_000);
  // Cast BEFORE the multiplication: g.n * 7919 overflows PostgreSQL int4
  // near event #271k (2^31 / 7919 ~= 271181) — the cast keeps it bigint.
  assert.match(ev, /\(g\.n::bigint \* 7919\)/);
  assert.doesNotMatch(ev, /\(g\.n \* 7919\)/);
  const proj = buildSqlProjectionScript({ phase: "base" });
  // SCOPE: the server seeds the M1 production fixture into the SAME forest;
  // only the scale family is deleted/rebuilt (the forest-wide projection
  // stays complete — the flat-vs-src count validation must still hold).
  assert.match(proj, /DELETE FROM node_flat WHERE forest_id = 'main' AND node_id LIKE 'n-scale-%'/);
  assert.doesNotMatch(proj, /DELETE FROM node_flat WHERE forest_id = 'main';/);
  // True-DFS validation: source-table driven (nodes, never node_flat as the
  // EXPECTED side), recursive, bounded sample of every family.
  const checks = trueDfsChecks({ repeat: false });
  assert.equal(checks.length, 2);
  assert.equal(checks[0].id, "true-dfs-deep-chain");
  assert.match(checks[0].sql, /WITH RECURSIVE chain AS/);
  assert.match(checks[1].sql, /WITH RECURSIVE src AS/);
  assert.match(checks[1].sql, /row_number\(\) OVER \(PARTITION BY s\.parent_id/);
  assert.match(checks[1].sql, /FROM nodes c JOIN src s ON c\.parent_id = s\.node_id/);
  assert.match(checks[0].sql, /LEFT JOIN node_flat nf/); // comparison target only
  const rep = trueDfsChecks({ repeat: true });
  assert.match(rep[1].sql, /n-scale-extra-0/); // extra-root family included on repeat
  // Bounded validation OUTPUT: every check returns the ONE summary line
  // `count|sample` (sample <= VALIDATION_SAMPLE_LIMIT ids) — never a massive
  // row dump (the branching check can legitimately see 30k+ rows).
  const guard = C.FIXTURE.deepDepth + 16;
  for (const c of [...checks, ...rep]) {
    assert.match(c.sql, /WITH bad AS \(/);
    assert.match(c.sql, new RegExp(`ORDER BY node_id LIMIT ${VALIDATION_SAMPLE_LIMIT}`));
    assert.match(c.sql, /\(SELECT count\(\*\) FROM bad\)::text \|\| '\|'/);
    // Bounded-visit depth guard on every recursion (cycle safety).
    assert.match(c.sql, new RegExp(`depth < ${guard}`));
  }
  // REGRESSION (review defect): the deep-chain recursive term must emit the
  // CHILD id (c.node_id) — emitting the parent (k/ch.node_id) repeats the
  // walk forever.
  assert.match(checks[0].sql, /SELECT c\.node_id, ch\.depth \+ 1/);
  assert.doesNotMatch(checks[0].sql, /SELECT ch\.node_id, \(ch\.depth/);
});

test("seed script is set-based generate_series SQL (no per-row client loop)", () => {
  const sql = buildSeedScript();
  assert.match(sql, /generate_series\(0, 2\)/); // claim roots
  assert.match(sql, new RegExp(`generate_series\\(0, ${C.FIXTURE.wideChildren - 1}\\)`));
  assert.match(sql, new RegExp(`generate_series\\(1, ${C.FIXTURE.deepDepth}\\)`));
  assert.match(sql, new RegExp(`generate_series\\(0, ${C.FIXTURE.denseRoots - 1}\\)`));
  assert.match(sql, /generate_series\(1, 1000000\)/); // 1M events
  assert.match(sql, /BEGIN;/);
  assert.match(sql, /COMMIT;/);
  // Every root family inserts its own conversation (many independent roots).
  assert.match(sql, /conv-scale-claim-/);
  assert.match(sql, /conv-scale-dense-/);
  assert.match(sql, /conv-scale-failed-/);
});

// --- CLAIM ELIGIBILITY regression defense (core/Policy.scala:50) ------------
// Intent.Claim is eligible ONLY when the conversation status is Failed; a
// Growing/Settled/Archived conversation yields IneligibleLifecycle =>
// Reply.Blocked (the live "claim outcome must be 'claimed', got 'blocked'"
// defect). These pins fail closed if the claim targets regress to a non-Failed
// status, if the exact targets/revision drift, or if the sparse-predicate
// fixture is disturbed. Match the GENERATED SQL (never the comment).
test("claim targets are seed-eligible under production policy (Failed, not Growing)", () => {
  const sql = buildSeedScript();
  // EXACT claim-target conversations: conv-scale-claim-0..2, Failed+Unclaimed
  // (owner NULL, claim_rev 0 — the cycle advances the revision exactly).
  assert.match(sql,
    /SELECT 'conv-scale-claim-' \|\| i, 'main', 'ws-scale', 'Failed', false, false, NULL, 0\nFROM generate_series\(0, 2\) i/);
  // Regression defense: claim conversations must NEVER be Growing.
  assert.doesNotMatch(sql, /SELECT 'conv-scale-claim-' \|\| i, 'main', 'ws-scale', 'Growing'/);
  // Corresponding claim ROOT nodes mirror the conversation status (Failed) so
  // the sparse Failed read-predicate (PgStore ReadPredicate.Failed) stays
  // row-accurate; claim eligibility itself is driven by the conversation status.
  assert.match(sql,
    /SELECT 'n-scale-claim-' \|\| i, 'main', 'ws-scale', 'conv-scale-claim-' \|\| i, 'Root', NULL, 'Failed', false, false/);
  assert.doesNotMatch(sql,
    /SELECT 'n-scale-claim-' \|\| i, 'main', 'ws-scale', 'conv-scale-claim-' \|\| i, 'Root', NULL, 'Growing'/);
});

test("seeded grants ENFORCE rae READ ONLY (Read, never Claim/Plant); claimer ana holds Claim", () => {
  const sql = buildSeedScript();
  assert.match(sql, /INSERT INTO membership_grants \(forest_id, actor_id, workspace_id, permission\)/);
  // Every actor keeps Read (readers + claimer + observer browser).
  for (const actor of ["ana", "ben", "rae"]) {
    assert.match(sql, new RegExp(`\\('main', '${actor}', 'ws-scale', 'Read'\\)`));
  }
  // ana (claimer) + ben (observer browser) hold Claim.
  for (const actor of ["ana", "ben"]) {
    assert.match(sql, new RegExp(`\\('main', '${actor}', 'ws-scale', 'Claim'\\)`));
  }
  // rae is READ ONLY — the grants themselves NEVER carry Claim/Plant for rae
  // (enforced in the seeded grants, not merely by refraining from commands).
  assert.doesNotMatch(sql, new RegExp(`\\('main', 'rae', 'ws-scale', 'Claim'\\)`));
  assert.doesNotMatch(sql, new RegExp(`\\('main', 'rae', 'ws-scale', 'Plant'\\)`));
});

test("claim-eligibility preflight: named independent SQL checks (separate from validation)", () => {
  const checks = buildClaimEligibilityPreflight();
  // EXACT named checks (independent preflight — not the validation suite).
  assert.deepEqual(checks.map((c) => c.id), [
    "claim-conversation-state-exact",
    "claim-root-node-state-exact",
    "claim-grants-exact",
    "claim-owner-free",
  ]);
  for (const c of checks) {
    assert.match(c.sql, /AS summary;/); // bounded count|sample summary
    assert.ok(c.sql.includes(`LIMIT ${VALIDATION_SAMPLE_LIMIT}`));
  }
  const byId = Object.fromEntries(checks.map((c) => [c.id, c.sql]));
  // conversation state: the EXACT targets, Failed + unarchived + non-hidden.
  assert.match(byId["claim-conversation-state-exact"], /conv-scale-claim-0/);
  assert.match(byId["claim-conversation-state-exact"], /c\.status <> 'Failed'/);
  assert.match(byId["claim-conversation-state-exact"], /c\.archived OR c\.hidden/);
  // Forest AND workspace exact (the target conv must live in the run's WS).
  assert.ok(byId["claim-conversation-state-exact"].includes(`c.workspace_id = '${C.SCALE_WS}'`),
    "conversation check must be forest AND workspace exact");
  // root node state: kind=Root + Failed + conversation link (predicate truth).
  assert.match(byId["claim-root-node-state-exact"], /n-scale-claim-0/);
  assert.match(byId["claim-root-node-state-exact"], /n\.kind <> 'Root'/);
  assert.match(byId["claim-root-node-state-exact"], /n\.conversation_id <> e\.conv_id/);
  // Forest AND workspace exact (the target root must live in the run's WS).
  assert.ok(byId["claim-root-node-state-exact"].includes(`n.workspace_id = '${C.SCALE_WS}'`),
    "root-node check must be forest AND workspace exact");
  // grants: rae READ ONLY (no non-Read, must have Read); EVERY claimer
  // (actual config actor IDs ana + ben — never a loose literal) holds Claim.
  assert.match(byId["claim-grants-exact"], /g\.actor_id = 'rae' AND g\.permission <> 'Read'/);
  assert.match(byId["claim-grants-exact"], /rae:missing-Read/);
  assert.match(byId["claim-grants-exact"], /c\.actor_id \|\| ':missing-Claim'/);
  assert.match(byId["claim-grants-exact"], /\('ana'\),\('ben'\)/);
  assert.match(byId["claim-grants-exact"], /permission = 'Claim'/);
  // owner free: owner_id IS NULL enforced; revision NOT constrained (phase 2
  // rev is NOT necessarily 0 after successful full cycles).
  assert.match(byId["claim-owner-free"], /c\.owner_id IS NOT NULL/);
  assert.doesNotMatch(byId["claim-owner-free"], /claim_rev/);
  // Forest AND workspace exact (owner-freedom is checked in the run's WS).
  assert.ok(byId["claim-owner-free"].includes(`c.workspace_id = '${C.SCALE_WS}'`),
    "owner-free check must be forest AND workspace exact");
});

test("parseCountSampleSummary: strict zero-with-empty-sample; malformed/surplus fail closed", () => {
  // Clean zero: "0|" (count 0, EMPTY sample) -> 0 mismatches, empty sample.
  assert.deepEqual(parseCountSampleSummary("0|"), { mismatches: 0, sample: [] });
  // Real mismatches: count > 0 passes through (fails downstream via !== 0).
  assert.deepEqual(parseCountSampleSummary("3|a,b,c"), { mismatches: 3, sample: ["a", "b", "c"] });
  // Sample is capped at VALIDATION_SAMPLE_LIMIT.
  const many = parseCountSampleSummary("9|id0,id1,id2,id3,id4,id5,id6,id7");
  assert.equal(many.mismatches, 9);
  assert.equal(many.sample.length, VALIDATION_SAMPLE_LIMIT);
  // SURPLUS sample with ZERO count is contradictory -> -1 (fail closed).
  assert.equal(parseCountSampleSummary("0|id").mismatches, -1);
  assert.equal(parseCountSampleSummary("0|a|b").mismatches, -1);
  // Missing separator / empty / malformed count -> -1 (never a vacuous 0).
  assert.equal(parseCountSampleSummary("0").mismatches, -1);
  assert.equal(parseCountSampleSummary("").mismatches, -1);
  assert.equal(parseCountSampleSummary("abc|id").mismatches, -1);
  assert.equal(parseCountSampleSummary("0abc|").mismatches, -1);
  assert.equal(parseCountSampleSummary(null).mismatches, -1);
  assert.equal(parseCountSampleSummary(undefined).mismatches, -1);
});

test("sparse Failed-predicate fixture stays intact and distinct from claim targets", () => {
  const sql = buildSeedScript();
  // The failed-root sparse-predicate fixture keeps its own Failed+Unclaimed rows.
  assert.match(sql,
    /SELECT 'conv-scale-failed-' \|\| i, 'main', 'ws-scale', 'Failed', false, false, NULL, 0/);
  // Claim targets are a DISTINCT id family (exact targets never overlap the
  // failed roots — no target laundering between fixtures).
  assert.doesNotMatch(sql, /conv-scale-failed-[^']*claim/);
  assert.doesNotMatch(sql, /conv-scale-claim-[^']*failed/);
});

test("event distribution is deterministic and payload-asserted (never seq)", () => {
  const sql = buildEventScript(1000);
  // bigint cast BEFORE multiplication (int4 overflows near event #271k).
  assert.match(sql, /\(g\.n::bigint \* 7919\) % 800000/);
  assert.match(sql, /\{"synthetic":true\}/);
  assert.doesNotMatch(sql, /RETURNING seq/);
  // Repeat determinism: same input => same script.
  assert.equal(buildEventScript(1000), sql);
});

test("repeat script adds only offscreen roots with oldest births (BOUNDED BATCHES)", () => {
  const sql = buildRepeatScript();
  const extra = C.REPEAT.extraRoots;
  // Bounded batches tile [0, extra) EXACTLY: ascending, no gaps, no overlaps.
  // Each batch contributes the SAME range twice (conversations + nodes).
  const pairs = [...sql.matchAll(/generate_series\((\d+), (\d+)\)/g)].map((m) => [Number(m[1]), Number(m[2])]);
  assert.equal(pairs.length, Math.ceil(extra / REPEAT_BATCH) * 2);
  const uniq = [];
  for (let i = 0; i < pairs.length; i += 2) {
    assert.deepEqual(pairs[i], pairs[i + 1]);
    uniq.push(pairs[i]);
  }
  let cursor = 0;
  for (const [s, e] of uniq) {
    assert.equal(s, cursor); // no gaps, no overlaps
    assert.ok(e > s);
    cursor = e + 1;
  }
  assert.equal(cursor, extra); // tiles exactly up to extra-1
  // Per-batch transaction discipline RETAINED; the extra-root family is a
  // GUARANTEED-FRESH addition (distinct id family, seeded ONLY here, one-shot
  // per fresh run-owned fixture) inserted with PLAIN INSERT — FAIL LOUD: a
  // duplicate is a real bug that must roll the batch back, never be silently
  // skipped. So NO ON CONFLICT is emitted anywhere in the repeat script
  // (pinned OUT); the PK constraints still enforce uniqueness.
  const begins = sql.match(/BEGIN;/g) ?? [];
  const commits = sql.match(/COMMIT;/g) ?? [];
  assert.equal(begins.length, uniq.length);
  assert.equal(commits.length, uniq.length);
  assert.doesNotMatch(sql, /ON CONFLICT/);
  // Births/ids/conversations preserved; the repeat must NOT re-seed events
  // or touch the base fixture.
  assert.match(sql, new RegExp(`${C.BASE_BIRTH - 1000} - i`));
  assert.match(sql, /n-scale-extra-/);
  assert.match(sql, /conv-scale-extra-/);
  assert.doesNotMatch(sql, /node_events/);
  assert.doesNotMatch(sql, /n-scale-dense-/);
  assert.doesNotMatch(sql, /n-scale-claim-/);
  // COMBINED statement structure: ONE statement per bounded batch seeds the
  // extra conversations + nodes (INSERT ... RETURNING CTEs) AND projects
  // node_flat from their TRUE returned flags — no separate projection pass,
  // no base-table re-read. (Negative pins run against COMMENT-STRIPPED code
  // so the header prose — "NO DELETE / DROP / ALTER" — cannot trip them.)
  const code = sql.replace(/--[^\n]*/g, "");
  assert.match(sql, /WITH ins_c AS \(\s+INSERT INTO conversations/);
  assert.match(sql, /RETURNING conversation_id, forest_id, workspace_id, hidden/);
  assert.match(sql, /ins_n AS \(\s+INSERT INTO nodes/);
  assert.match(sql, /RETURNING node_id, forest_id, workspace_id, conversation_id, kind, status, archived, hidden, birth, severity/);
  assert.match(sql, /INSERT INTO node_flat \(forest_id, node_id, root_id, root_sort_key/);
  // Derived flags come from the REAL RETURNING columns (true source, not a guess).
  assert.match(sql, /SELECT n\.forest_id, n\.node_id, n\.node_id, -n\.birth, n\.workspace_id, n\.conversation_id/);
  assert.match(sql, /n\.hidden OR c\.hidden/);
  assert.match(sql, /n\.birth, n\.severity, n\.status, n\.archived, 0, 0/);
  // JOIN on the EXACT forest/workspace/conversation (1:1, true scope).
  assert.match(sql, /FROM ins_n n\s+JOIN ins_c c ON n\.conversation_id = c\.conversation_id\s+AND n\.forest_id = c\.forest_id AND n\.workspace_id = c\.workspace_id/);
  // NO base-table re-read (the 2x900k PK probes are gone): no JOIN against the
  // nodes/conversations BASE tables — only the RETURNING CTEs are joined.
  assert.doesNotMatch(code, /JOIN nodes\b/);
  assert.doesNotMatch(code, /JOIN conversations\b/);
  // NO DELETE / DROP / ALTER / TRUNCATE / DO UPDATE: the 100k base fixture is
  // untouched; only fresh extra leaves are added; a duplicate FAILS LOUD.
  assert.doesNotMatch(code, /DELETE/);
  assert.doesNotMatch(code, /DROP/);
  assert.doesNotMatch(code, /ALTER/);
  assert.doesNotMatch(code, /TRUNCATE/);
  assert.doesNotMatch(code, /DO UPDATE/);
  // Determinism.
  assert.equal(buildRepeatScript(), sql);
});

test("analyze script covers the bulk-load tables (no hints/settings)", () => {
  const sql = buildAnalyzeScript();
  for (const t of ["nodes", "conversations", "membership_grants", "node_flat", "node_events"]) {
    assert.match(sql, new RegExp(`ANALYZE ${t};`));
  }
  assert.doesNotMatch(sql, /SET |hint|index_scan/i);
});

test("expected counts are exact", () => {
  const base = expectedBaseCounts();
  assert.equal(base.nodes, 100_000);
  assert.equal(base.events, 1_000_000);
  assert.equal(base.conversations, 3 + 2 + 5 + C.FIXTURE.denseRoots);
  const rep = expectedRepeatCounts();
  assert.equal(rep.nodes, 1_000_000);
  assert.equal(rep.conversations, base.conversations + C.REPEAT.extraRoots);
  assert.equal(rep.events, 1_000_000); // events are NOT multiplied
});

test("expected DFS prefix: claim roots then the wide root's children", () => {
  const prefix = expectedDfsPrefix(8);
  assert.deepEqual(prefix, [
    C.claimRootId(0), C.claimRootId(1), C.claimRootId(2),
    C.wideRootId(),
    C.wideChildId(0), C.wideChildId(1), C.wideChildId(2), C.wideChildId(3),
  ]);
  // Determinism.
  assert.deepEqual(expectedDfsPrefix(8), prefix);
});

test("independent top-window SQL is bounded and ordered", () => {
  const sql = expectedTopWindowSql(6);
  assert.match(sql, /ORDER BY n\.birth DESC, n\.node_id ASC/);
  assert.match(sql, /LIMIT 6/);
  assert.match(sql, /NOT n\.hidden AND NOT c\.hidden/);
});

test("no external interpolation surface: the generator only embeds constants", () => {
  // The seed module builds SQL from config constants; simulate a hostile
  // "input" by verifying the script contains no user-controlled fragments.
  const sql = buildSeedScript();
  assert.doesNotMatch(sql, /'\s*\+\s*[a-zA-Z_]+\s*\+/); // no dynamic concatenation
  assert.ok(sql.length > 1000);
});

test("SQL projection builder: base phase = 22 bounded batches (no extra roots)", () => {
  const sql = buildSqlProjectionScript({ phase: "base" });
  // Starts by clearing ONLY the scale family's projection rows (the server
  // seeds M1 production rows into the SAME forest — they must survive),
  // then committed batches.
  assert.match(sql, /DELETE FROM node_flat WHERE forest_id = 'main' AND node_id LIKE 'n-scale-%';/);
  // Every batch is its own transaction (bounded WAL inside the ephemeral tmpfs).
  const commits = sql.match(/COMMIT;/g) ?? [];
  const begins = sql.match(/BEGIN;/g) ?? [];
  assert.equal(commits.length, begins.length);
  // claim(1) + wide(1) + deep(1) + failed(1) + dense(ceil(8742/500)=18) = 22.
  assert.equal(begins.length, 22);
  assert.doesNotMatch(sql, /n-scale-extra-/); // base phase has no extra roots
  // Deep chain batch (40 levels), wide batch present.
  assert.match(sql, /'n-scale-deep-root'/);
  assert.match(sql, /'n-scale-wide-root'/);
  // Level-iterative rank/path computation mirroring ProjectionOps semantics.
  assert.match(sql, /row_number\(\) OVER \(\s*PARTITION BY s\.parent_id ORDER BY s\.severity DESC, s\.birth ASC, s\.node_id\)/);
  assert.match(sql, /lpad\(r\.rk::text, 9, '0'\)/);
  assert.match(sql, /p\.path_ids \|\| '\/' \|\| s\.node_id/);
  // Hidden-aware aggregates: vdc sums VISIBLE children even for hidden parents;
  // latest_activity is 0 for hidden nodes.
  assert.match(sql, /CASE WHEN NOT ch\.hidden THEN 1 \+ ch\.vdc ELSE 0 END/);
  assert.match(sql, /CASE WHEN p\.hidden THEN 0 ELSE/);
  // Determinism: same config => same script.
  assert.equal(buildSqlProjectionScript({ phase: "base" }), sql);
});

test("SQL projection builder: event maxima materialized ONCE per batch (no per-level 1M-event rescan)", () => {
  const sql = buildSqlProjectionScript({ phase: "base" });
  // First-live defect: the per-level aggregate recomputed the SAME
  // max(source_time) scan over the 1M seeded events at EVERY level (41x for
  // the deep-chain batch). The maxima must be materialized exactly ONCE per
  // batch and reused by every level's aggregate.
  const evMats = sql.match(/CREATE TEMP TABLE df_scale_ev AS/g) ?? [];
  assert.equal(evMats.length, 22); // one materialization per batch
  const eventScans = sql.match(/FROM node_events e/g) ?? [];
  assert.equal(eventScans.length, 22); // exactly one node_events scan per batch
  // Every level aggregate reads the materialized temp table, never node_events.
  assert.ok((sql.match(/LEFT JOIN df_scale_ev ev ON ev\.node_id = p\.node_id/g) ?? []).length >= 22);
  assert.doesNotMatch(sql, /WITH ev AS \(/); // no per-level ev CTE anymore
  // The materialization is dropped with the batch's other temp tables: the
  // post-batch cleanup drops ALL THREE temp tables together (22x), and each
  // materialization is preceded by a defensive drop (22x) — 44 drop
  // statements total, two structural groups of exactly 22 each.
  assert.equal((sql.match(/DROP TABLE IF EXISTS df_scale_rank;\n\nDROP TABLE IF EXISTS df_scale_ev;\n\nDROP TABLE IF EXISTS df_scale_bf;/g) ?? []).length, 22);
  assert.equal((sql.match(/DROP TABLE IF EXISTS df_scale_ev;\nCREATE TEMP TABLE df_scale_ev AS/g) ?? []).length, 22);
});

test("buildSqlProjectionScript is BASE-ONLY; the combined repeat load lives in buildRepeatScript", () => {
  // The repeat phase no longer has a separate projection pass: its 900,000
  // extra roots are seeded AND projected by ONE combined statement per bounded
  // batch in buildRepeatScript. buildSqlProjectionScript is base-only now.
  assert.doesNotThrow(() => buildSqlProjectionScript()); // default phase is base
  assert.doesNotThrow(() => buildSqlProjectionScript({ phase: "base" }));
  // A repeat phase to the BASE-ONLY builder FAILS LOUD (no silent fallback, no
  // dormant duplicate repeat code).
  assert.throws(() => buildSqlProjectionScript({ phase: "repeat" }), /base-only/);
  assert.throws(() => buildSqlProjectionScript({ phase: "turbo" }), /base-only/);
  // The combined repeat load IS in buildRepeatScript: bounded transactions
  // tiling the full range (detailed structure/range pins live in the
  // buildRepeatScript test above); the base family is NEVER touched.
  const sql = buildRepeatScript();
  const begins = sql.match(/BEGIN;/g) ?? [];
  assert.equal(begins.length, Math.ceil(C.REPEAT.extraRoots / REPEAT_BATCH));
  assert.equal((sql.match(/COMMIT;/g) ?? []).length, begins.length);
  assert.doesNotMatch(sql, /n-scale-dense-/);
  assert.doesNotMatch(sql, /n-scale-wide-/);
  assert.doesNotMatch(sql, /n-scale-deep-/);
  assert.doesNotMatch(sql, /n-scale-claim-/);
  assert.doesNotMatch(sql, /n-scale-failed-/);
});

test("combined repeat batch = complete depth-0 projection from TRUE RETURNING flags", () => {
  const sql = buildRepeatScript();
  // Correct complete projection for a childless, eventless extra root:
  //   depth 0, rank 1, path '', path_ids = own id, root_sort_key = -birth,
  //   hidden = node.hidden OR conversation.hidden (REAL RETURNING columns),
  //   chain_hidden = hidden, vdc 0, latest_activity 0.
  assert.match(sql, /SELECT n\.forest_id, n\.node_id, n\.node_id, -n\.birth, n\.workspace_id, n\.conversation_id/);
  assert.match(sql, /n\.kind, NULL, 0, 1, '', n\.node_id/);
  assert.match(sql, /n\.hidden OR c\.hidden/);
  assert.match(sql, /n\.birth, n\.severity, n\.status, n\.archived, 0, 0/);
  // The node_flat projection column list opens and closes completely.
  assert.match(sql, /INSERT INTO node_flat \(forest_id, node_id, root_id, root_sort_key, workspace_id,/);
  assert.match(sql, /archived, vdc, latest_activity\)/);
  // No existing row is ever updated; a duplicate FAILS LOUD (plain INSERT).
  const code = sql.replace(/--[^\n]*/g, "");
  assert.doesNotMatch(code, /DO UPDATE/);
  assert.doesNotMatch(code, /ON CONFLICT/);
});

test("independent grants + V5 visibility validation checks (source-driven, bounded summary output)", () => {
  const checks = visibilityGrantsChecks();
  assert.equal(checks.length, 3);
  const byId = Object.fromEntries(checks.map((c) => [c.id, c.sql]));
  // (1) grants: every scale row readable by EVERY synthetic actor in config
  //     (the actor list comes from LOAD.actors — never a hardcoded guess),
  //     scope = the row's OWN workspace, permission literal 'Read'.
  for (const actor of C.LOAD.actors) {
    assert.match(byId["grants-read-eligible"], new RegExp(`mg\\.actor_id = '${actor}'`));
  }
  assert.match(byId["grants-read-eligible"], /mg\.permission = 'Read'/);
  assert.match(byId["grants-read-eligible"], /mg\.workspace_id = nf\.workspace_id/);
  assert.match(byId["grants-read-eligible"], /node_id LIKE 'n-scale-%'/);
  // (2) visibility flags: node_flat.hidden must equal the SOURCE truth.
  assert.match(byId["visibility-flags"], /nf\.hidden <> \(n\.hidden OR coalesce\(c\.hidden, false\)\)/);
  // (3) chain_hidden: BOUNDED TWO-CLASS design — independent recursive walk
  //     over the BASE family (source-driven; node_flat only ever compared) +
  //     ONE flat extra-family scan. V5 semantics: CURRENT visibility at every
  //     level, never stale. The walk reads a MATERIALIZED base-only subset —
  //     never the 1M nodes table repeatedly.
  assert.match(byId["chain-hidden-recursive"], /WITH RECURSIVE base_src AS MATERIALIZED \(/);
  assert.match(byId["chain-hidden-recursive"], /\),\nchain AS \(/);
  // base_src: ONE bounded scan of the base family ONLY (extras EXCLUDED) —
  // family-scoped, so a planted/renamed base root is still inside the subset.
  assert.match(byId["chain-hidden-recursive"], /WHERE n\.forest_id = 'main' AND n\.node_id LIKE 'n-scale-%'\n    AND n\.node_id NOT LIKE 'n-scale-extra-%'/);
  // ANCHOR: bounded enumeration of the base root families (config counts),
  // joined against the materialized subset — no seq scan; roots parentless.
  assert.match(byId["chain-hidden-recursive"], new RegExp(`generate_series\\(0, ${C.FIXTURE.claimRoots - 1}\\)`));
  assert.match(byId["chain-hidden-recursive"], new RegExp(`generate_series\\(0, ${C.FIXTURE.failedRoots - 1}\\)`));
  assert.match(byId["chain-hidden-recursive"], new RegExp(`generate_series\\(0, ${C.FIXTURE.denseRoots - 1}\\)`));
  assert.match(byId["chain-hidden-recursive"], /SELECT 'n-scale-wide-root'/);
  assert.match(byId["chain-hidden-recursive"], /SELECT 'n-scale-deep-root'/);
  assert.match(byId["chain-hidden-recursive"], /JOIN base_src n ON n\.node_id = e\.id AND n\.forest_id = 'main' AND n\.parent_id IS NULL/);
  // STEP: indexed child probes; the extra family is EXCLUDED IN THE STEP TOO
  // (a corrupted extra-with-parent falls into the coverage class, never the
  // walk — the old anchor-only exclusion let it recurse).
  assert.match(byId["chain-hidden-recursive"], /FROM base_src n\n  JOIN chain k ON n\.parent_id = k\.node_id/);
  assert.match(byId["chain-hidden-recursive"], /AND n\.node_id NOT LIKE 'n-scale-extra-%'/);
  // REGRESSION (review defect): the recursive term must emit the CHILD id
  // (n.node_id) — emitting the parent (k.node_id) repeats the walk forever
  // (900k+ leaf roots would recurse unboundedly). The CURRENT CHILD's
  // resolved hidden must be included at EVERY level (V5 resolvedHidden) —
  // read SOLELY from the base_src fold (n.resolved_hidden); the recursion
  // NEVER joins conversations per depth (the 908,752-row repeat-phase
  // conversations table must not be re-scanned per walk level).
  assert.match(byId["chain-hidden-recursive"], /SELECT n\.node_id, k\.depth \+ 1/);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /SELECT k\.node_id, \(k\.ch/);
  assert.match(byId["chain-hidden-recursive"], /\(k\.ch OR n\.resolved_hidden\)/);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /conversations cc/);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /coalesce\(cc\.hidden, false\)/);
  // Bounded visits: depth guard (cycle safety) — a cycle runs to the guard
  // and is caught by the duplicate-visit class.
  assert.match(byId["chain-hidden-recursive"], new RegExp(`k\\.depth < ${C.FIXTURE.deepDepth + 16}`));
  // ONE materialized walk pass: the chain CTE is referenced exactly once;
  // visits carries the duplicate count AND the per-node chain value forward
  // via bool_or — PostgreSQL has NO max(boolean) aggregate (the boolean MAX
  // is pinned OUT; a regression to max(ch) fails this test).
  assert.match(byId["chain-hidden-recursive"], /visits AS MATERIALIZED \(/);
  assert.match(byId["chain-hidden-recursive"], /count\(\*\) AS v, bool_or\(ch\) AS ch FROM chain GROUP BY node_id/);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /max\(ch\)/);
  // ONE extra-family scan feeds ALL extra classes (leaf comparison, the
  // parented-extra coverage corruption, AND the scope_ok flag).
  assert.match(byId["chain-hidden-recursive"], /extra_split AS \(/);
  assert.match(byId["chain-hidden-recursive"], /\(n\.parent_id IS NULL\) AS is_leaf/);
  // SCOPE_OK on every extra: EXACT-identity conversation resolution (same
  // forest AND same workspace) — NOT the vacuous coalesce(NULL,false).
  assert.match(byId["chain-hidden-recursive"], /\(c\.conversation_id IS NOT NULL AND c\.workspace_id = n\.workspace_id\) AS scope_ok/);
  // Scope-invalid extras are an explicit mismatch REGARDLESS of the chain
  // value (pinned INTO the emission condition itself, not a comment).
  assert.match(byId["chain-hidden-recursive"], /WHERE NOT es\.is_leaf OR nf\.node_id IS NULL OR nf\.chain_hidden <> es\.ch OR NOT es\.scope_ok/);
  // REAL COVERAGE (no vacuous pass): walked rows need an EXISTING projection
  // row with equal chain_hidden; duplicate visits are a mismatch class.
  assert.match(byId["chain-hidden-recursive"], /WHERE nf\.node_id IS NULL OR nf\.chain_hidden <> v\.ch/);
  assert.match(byId["chain-hidden-recursive"], /SELECT v\.node_id FROM visits v WHERE v\.v > 1/);
  // BOUNDED coverage: the anti-join REUSES the materialized base subset (100k,
  // base-scoped) — the old 1M-wide covered UNION / anti-join is gone.
  assert.match(byId["chain-hidden-recursive"], /FROM base_src n\n  WHERE NOT EXISTS \(SELECT 1 FROM visits v WHERE v\.node_id = n\.node_id\)/);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /covered AS \(/);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /extra_leaves AS \(/);
  // CONVERSATION SCOPE — THE LEFT + coalesce JOINS ALONE ARE VACUOUS
  // (coalesce(NULL,false)=false can EQUAL a visible projection row: a missing
  // or cross-forest conversation would PASS — the old comment claimed safety
  // it did not have). Fail-closed comes from the EXPLICIT scope-invalid class
  // instead, pinned against the ACTUAL SQL:
  // (a) the conversations join is FOLDED into base_src EXACTLY ONCE: the
  //     forest-scoped resolved flag + the exact-identity scope_ok flag are
  //     computed per base row there; the recursion (anchor + step) reads the
  //     folded flags SOLELY from the materialized subset and NEVER joins
  //     conversations;
  // (b) the SCOPE-INVALID base branch reads the folded scope_ok for EVERY base
  //     node and emits NOT scope_ok as a mismatch — its WHERE is ONLY the
  //     scope_ok test (no chain-value dependence => independent emission;
  //     every base node — walked or orphan, every child — covered);
  // (c) extra_split carries scope_ok, emitted via OR NOT es.scope_ok (above).
  // Alias c appears EXACTLY TWICE now: the base_src fold + extra_split (the
  // anchor's former join and the STEP's cc join are GONE); alias cc nowhere.
  assert.equal((byId["chain-hidden-recursive"].match(/LEFT JOIN conversations c ON c\.conversation_id = n\.conversation_id AND c\.forest_id = n\.forest_id/g) ?? []).length, 2);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /conversations cc/);
  assert.equal((byId["chain-hidden-recursive"].match(/coalesce\(c\.hidden, false\)/g) ?? []).length, 2);
  // 2 conversations joins total: the base_src FOLD + extra_split ONLY — the
  // recursion and the scope class read the folded flags, never conversations.
  assert.equal((byId["chain-hidden-recursive"].match(/LEFT JOIN conversations/g) ?? []).length, 2);
  assert.doesNotMatch(byId["chain-hidden-recursive"], /INNER JOIN conversations/);
  // base_src carries workspace_id + the FOLDED flags: resolved_hidden (the
  // forest-scoped V5 resolved hidden) AND scope_ok (exact identity), then the
  // bounded base-family scan + the fold join (base_src-specific tail).
  assert.match(byId["chain-hidden-recursive"], /SELECT n\.node_id, n\.forest_id, n\.workspace_id, n\.parent_id, n\.hidden, n\.conversation_id/);
  assert.match(byId["chain-hidden-recursive"], /\(n\.hidden OR coalesce\(c\.hidden, false\)\) AS resolved_hidden/);
  assert.match(byId["chain-hidden-recursive"], /AS scope_ok\n  FROM nodes n\n  LEFT JOIN conversations c ON c\.conversation_id = n\.conversation_id AND c\.forest_id = n\.forest_id\n  WHERE n\.forest_id = 'main' AND n\.node_id LIKE 'n-scale-%'/);
  // (b) SCOPE-INVALID base branch: reads the FOLDED scope_ok (exact identity:
  // own forest AND own workspace) => NOT scope_ok is an explicit mismatch.
  // Its WHERE is ONLY the scope_ok test (the coverage branch follows — pinned
  // via the UNION ALL tail); no chain-value reference anywhere in the branch
  // => emission is INDEPENDENT of chain_hidden values AND of the walk; every
  // base node is covered.
  assert.match(byId["chain-hidden-recursive"], /FROM base_src n\n  WHERE NOT n\.scope_ok\n  UNION ALL/);
  // node_flat is joined by EXACT identity in BOTH comparison branches.
  assert.equal((byId["chain-hidden-recursive"].match(/LEFT JOIN node_flat nf ON nf\.forest_id = 'main' AND nf\.node_id = /g) ?? []).length, 2);
  // PROJECTION/SOURCE FAILS CLOSED: a projection row missing from node_flat is
  // a mismatch in BOTH comparison branches (never a vacuous skip).
  assert.equal((byId["chain-hidden-recursive"].match(/nf\.node_id IS NULL OR/g) ?? []).length, 2);
  // Bounded summary output on every check (`count|sample`, LIMIT 5).
  for (const c of checks) {
    assert.match(c.sql, /WITH bad AS \(/);
    assert.match(c.sql, new RegExp(`ORDER BY node_id LIMIT ${VALIDATION_SAMPLE_LIMIT}`));
    assert.match(c.sql, /\(SELECT count\(\*\) FROM bad\)::text \|\| '\|'/);
    // node_flat is only ever the COMPARISON side, never a written source.
    assert.doesNotMatch(c.sql, /INSERT INTO|UPDATE |DELETE FROM/);
    assert.match(c.sql, /FROM nodes|FROM membership_grants|FROM node_flat nf/);
  }
});

test("chain-hidden validation stays BOUNDED at 1M nodes: recursion reads a MATERIALIZED base-only subset, never the 1M table repeatedly", () => {
  const sql = visibilityGrantsChecks().find((c) => c.id === "chain-hidden-recursive").sql;
  // ONE MATERIALIZED base-only subset (extras EXCLUDED), scanned ONCE: the
  // walk + coverage anti-join re-read the 100k subset — whatever the planner
  // does per depth, it can NEVER repeat a million-row nodes scan.
  assert.match(sql, /WITH RECURSIVE base_src AS MATERIALIZED \(/);
  assert.match(sql, /WHERE n\.forest_id = 'main' AND n\.node_id LIKE 'n-scale-%'\n    AND n\.node_id NOT LIKE 'n-scale-extra-%'/);
  // The walk (anchor AND step) reads base_src exclusively — never nodes, and
  // NEVER conversations: the resolved flag is the base_src fold, so the
  // recursion cannot re-scan the 908,752-row repeat-phase conversations table
  // per depth (the timeout defect class).
  const walk = sql.slice(sql.indexOf("chain AS ("), sql.indexOf("visits AS MATERIALIZED"));
  assert.doesNotMatch(walk, /FROM nodes/);
  assert.doesNotMatch(walk, /JOIN conversations/);
  assert.match(walk, /JOIN base_src n ON n\.node_id = e\.id AND n\.forest_id = 'main' AND n\.parent_id IS NULL/);
  assert.match(walk, /FROM base_src n\n  JOIN chain k ON n\.parent_id = k\.node_id/);
  // The anchor enumerates base families ONLY — no extra-family ids (comments
  // stripped — the prose mentions LIKE, the CODE must not).
  const anchor = walk.slice(0, walk.indexOf("  ) e\n")).replace(/--[^\n]*/g, "");
  assert.doesNotMatch(anchor, /LIKE/);
  assert.doesNotMatch(anchor, /n-scale-extra/);
  assert.equal((anchor.match(/generate_series/g) ?? []).length, 3); // claim + failed + dense families
  // Extras excluded from the walk structurally (base_src) AND explicitly (step)
  // — a corrupted extra-with-parent is a coverage class, never walked.
  assert.match(walk, /WHERE n\.forest_id = 'main' AND k\.depth < \d+\n    AND n\.node_id NOT LIKE 'n-scale-extra-%'/);
  // The chain CTE is referenced EXACTLY ONCE (visits); bool_or carries the
  // chain value — PostgreSQL has NO max(boolean) (the boolean MAX is pinned OUT).
  assert.equal((sql.match(/FROM chain GROUP BY node_id/g) ?? []).length, 1);
  assert.match(sql, /count\(\*\) AS v, bool_or\(ch\) AS ch FROM chain GROUP BY node_id/);
  assert.doesNotMatch(sql, /max\(ch\)/);
  // nodes read EXACTLY TWICE: base_src subset + extra_split (the anchor joins
  // base_src by hash; the coverage anti-join reuses base_src — no scans).
  assert.equal((sql.match(/FROM nodes n/g) ?? []).length, 2);
  assert.equal((sql.match(/LIKE 'n-scale-extra-%'/g) ?? []).length, 3); // base_src NOT + step NOT + extra_split positive
  assert.equal((sql.match(/NOT LIKE 'n-scale-extra-%'/g) ?? []).length, 2); // base_src + step
  // The forest-wide 1M LIKE appears exactly once: inside base_src (bounded).
  assert.equal((sql.match(/LIKE 'n-scale-%'/g) ?? []).length, 1);
  // Coverage anti-join reuses the materialized base subset (bounded 100k).
  assert.match(sql, /FROM base_src n\n  WHERE NOT EXISTS \(SELECT 1 FROM visits v WHERE v\.node_id = n\.node_id\)/);
  // The old 1M-wide covered UNION / extra_leaves recursion structure is gone.
  assert.doesNotMatch(sql, /covered AS \(/);
  assert.doesNotMatch(sql, /extra_leaves AS \(/);
});

test("required validation check ids: every NAMED check exists exactly once (gate needs names, not counts)", () => {
  const all = [...trueDfsChecks({ repeat: false }), ...visibilityGrantsChecks()];
  const ids = all.map((c) => c.id);
  // The shared constant (single source of truth for the seed-validation
  // gate) must match the ACTUAL generated checks exactly.
  assert.deepEqual(ids.slice().sort(), REQUIRED_VALIDATION_CHECK_IDS.slice().sort());
  assert.equal(new Set(ids).size, ids.length); // no duplicate check ids
});

test("scale-event summary SQL: total seed+load counts, exact 1M seed, zero unexpected payloads", () => {
  const sql = scaleEventsSummarySql();
  // THREE independent counts on the scale ids, scoped to the scale forest
  // (M1 fixture events excluded by the scale-id scope):
  //   seed     = seed-payload events (MUST be exactly the 1M target in both
  //              phases — the old payload-only filter silently broke the
  //              event-growth-exact equality once load events existed);
  //   total    = ALL scale-id events REGARDLESS of payload (seed + paced
  //              load additions — the run gate compares this against base
  //              seed + MEASURED ingest events);
  //   unexpected = any OTHER payload (MUST be 0).
  assert.match(sql, new RegExp(`count\\(\\*\\) FILTER \\(WHERE e\\.data = '${SEED_EVENT_DATA.replace(/[{}"\\]/g, "\\$&")}'\\)::text`));
  assert.match(sql, /count\(\*\)::text/);
  assert.match(sql, new RegExp(`count\\(\\*\\) FILTER \\(WHERE e\\.data NOT IN \\('${SEED_EVENT_DATA.replace(/[{}"\\]/g, "\\$&")}', '${LOAD_EVENT_DATA.replace(/[{}"\\]/g, "\\$&")}'\\)\\)::text`));
  assert.match(sql, /JOIN nodes n ON n\.node_id = e\.node_id/);
  assert.match(sql, /n\.forest_id = 'main' AND n\.node_id LIKE 'n-scale-%'/);
  // Nothing is manufactured: every number is a live SQL count, one aliased
  // summary line (the consumer splits the first result line on '|').
  assert.match(sql, /::text AS summary\nFROM node_events e/);
  assert.match(sql, /LIKE 'n-scale-%';$/); // ONE statement, terminated
  assert.equal(scaleEventsSummarySql(), sql); // determinism
});

test("repeat load contains no per-row client loops or external input", () => {
  const base = buildSqlProjectionScript({ phase: "base" });
  // Base batches keep explicit deterministic id lists (no series, no loops).
  assert.doesNotMatch(base, /generate_series/);
  assert.ok(!/DROP DATABASE|TRUNCATE|ALTER/i.test(base));
  // The combined repeat load uses a BOUNDED server-side series (generate_series)
  // for the deterministic extra-root ids: still no client loop, no external
  // input. The DROP/TRUNCATE/ALTER check runs against COMMENT-STRIPPED code so
  // the header prose ("NO DELETE / DROP / ALTER") cannot trip it.
  const rep = buildRepeatScript();
  assert.match(rep, /generate_series\(\d+, \d+\)/);
  assert.ok(!/DROP DATABASE|TRUNCATE|ALTER/i.test(rep.replace(/--[^\n]*/g, "")));
});

test("combined repeat load preserves base rows: no DELETE, plain INSERT only", () => {
  // The combined repeat load must never blanket-delete or update any row: the
  // base 100k projection (with live ingest activity) and the M1 production
  // rows both survive untouched; only NEW extra-root rows are inserted. The
  // check is against CODE, not comments — the header prose ("NO DELETE / DROP /
  // ALTER") must not itself trip the assertion.
  const sql = buildRepeatScript();
  const code = sql.replace(/--[^\n]*/g, ""); // strip SQL line comments
  assert.doesNotMatch(code, /DELETE/);
  assert.doesNotMatch(code, /DO UPDATE/);
  assert.doesNotMatch(code, /UPDATE node_flat/);
  assert.doesNotMatch(code, /DROP/);
  assert.doesNotMatch(code, /ALTER/);
  // A duplicate id FAILS LOUD (plain INSERT, no conflict-handling clause).
  assert.doesNotMatch(code, /ON CONFLICT/);
  // The base phase (first build) keeps its SCOPED delete only.
  const base = buildSqlProjectionScript({ phase: "base" });
  assert.equal((base.match(/DELETE FROM node_flat/g) ?? []).length, 1);
});

test("anchored window DFS SQL: FOREST-WIDE structural order, EXTENDED mask, depth filter, validated inputs", () => {
  const sql = expectedWindowDfsSql({
    rootId: "n-scale-wide-root", anchorNodeId: "n-scale-wide-100",
    before: 40, after: 40, depth: C.WATCH_DEPTH,
  });
  // PRODUCTION window is forest-wide keyset (PgStore.regularWindow), NOT
  // root-scoped: the structural order is (root_sort_key, root_id, path).
  // (Verified live first-run: deep-anchor wire window spanned neighbouring
  // families — 42+1+47=90 rows; root-scoped expectations can never match.)
  assert.match(sql, /row_number\(\) OVER \(ORDER BY root_sort_key, root_id, path\)/);
  assert.doesNotMatch(sql, /root_id = 'n-scale-wide-root'/); // no root scoping
  assert.match(sql, /ORDER BY i/);
  // The mask mirrors the ACTUAL production wire bounds: the server reads the
  // EXTENDED window (before/after + overscan), so the expected slice uses the
  // same extended bounds: 40 + overscanRows(40,40)=32 => 72 on each side.
  assert.match(sql, /- 72/);
  assert.match(sql, /\+ 72/);
  // The mask applies the ACTUAL depth bound (eligibility maxDepth) BEFORE ranking.
  assert.match(sql, new RegExp(`depth <= ${C.WATCH_DEPTH}`));
  // Negative/non-integer bounds and bad depth are rejected (no silent mis-slice).
  assert.throws(() => expectedWindowDfsSql({ rootId: "r", anchorNodeId: "a", before: -1, after: 0, depth: 64 }));
  assert.throws(() => expectedWindowDfsSql({ rootId: "r", anchorNodeId: "a", before: 1.5, after: 0, depth: 64 }));
  assert.throws(() => expectedWindowDfsSql({ rootId: "r", anchorNodeId: "a", before: 0, after: 0 })); // depth missing
  assert.throws(() => expectedWindowDfsSql({ rootId: "r", anchorNodeId: "a", before: 0, after: 0, depth: 0 }));
  assert.throws(() => expectedWindowDfsSql({ rootId: "r", anchorNodeId: "a", before: 0, after: 0, depth: 2.5 }));
});

test("post-hold activity equivalence SQL: source-driven, bounded to the TOUCHED families", () => {
  const sql = postHoldActivityCheckSql({ batches: 601 });
  // Bounded to the dense roots the ingest actually touched (batch b -> root
  // b % denseRoots): the substring filter caps at min(batches, denseRoots).
  assert.match(sql, /substring\(n\.node_id from 'n-scale-dense-\(\[0-9\]\+\)'\)::bigint\) < 601/);
  // Indexed bounded lookups only: PK for the roots, idx_nodes_children for
  // the runs — no full-forest scan, no node_flat as the EXPECTED side.
  assert.match(sql, /JOIN nodes n ON n\.parent_id = t\.root_id/);
  assert.match(sql, /FROM touched t$/m);
  // Expected values come from node_events (source), compared against
  // node_flat: RUN = own-event max; ROOT = whole-family max. A row missing
  // from node_flat is ITSELF a mismatch (never a vacuous skip).
  assert.match(sql, /FROM fam f JOIN node_events e ON e\.node_id = f\.node_id/);
  assert.match(sql, /CASE WHEN f\.node_id = f\.root_id THEN coalesce\(fm\.m, 0\)\s*ELSE coalesce\(o\.m, 0\) END/);
  assert.match(sql, /WHERE nf\.node_id IS NULL\s*OR nf\.latest_activity <>/);
  // Bounded summary output `mismatchCount|checkedRowCount|sampleIds` — the
  // checked-row count lets the gate verify EXACT coverage (touched families
  // x (1 + denseRunsPerRoot)); sample <= VALIDATION_SAMPLE_LIMIT ids.
  assert.match(sql, /\(SELECT count\(\*\) FROM bad\)::text \|\| '\|'/);
  assert.match(sql, /\(SELECT count\(\*\) FROM fam\)::text \|\| '\|'/);
  assert.match(sql, new RegExp(`ORDER BY node_id LIMIT ${VALIDATION_SAMPLE_LIMIT}`));
  // Invalid batches fail loudly.
  assert.throws(() => postHoldActivityCheckSql({ batches: 0 }), /positive integer/);
  assert.throws(() => postHoldActivityCheckSql({ batches: -1 }), /positive integer/);
  assert.throws(() => postHoldActivityCheckSql({ batches: 1.5 }), /positive integer/);
  // Cap at the dense-root count (batches beyond the family reuse roots).
  const capped = postHoldActivityCheckSql({ batches: C.FIXTURE.denseRoots + 500 });
  assert.match(capped, new RegExp(`< ${C.FIXTURE.denseRoots}`));
  // Determinism.
  assert.equal(postHoldActivityCheckSql({ batches: 601 }), sql);
});

test("badge-state SQL selects the DB-authorized claim columns", () => {
  const sql = expectedBadgeStateSql(["conv-scale-claim-0", "conv-scale-wide-root"]);
  assert.match(sql, /coalesce\(owner_id, ''\), claim_rev/);
  assert.match(sql, /conversation_id IN \('conv-scale-claim-0','conv-scale-wide-root'\)/);
});
