// Pure tests for the ingest batch-SQL builder + load.mjs contract pins.
// No stack touched: the batch SQL is generated as TEXT and asserted; the
// claim-cycle pins read the source (behavioral coverage lives in the live
// run's db-effects gate, which fails closed on any mismatch).
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { buildBatchSql, canonCounter, freshPatchGapEntry, applyPatchBreakdown } from "../harness/load.mjs";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const LOAD_SRC = fs.readFileSync(path.join(REPO, "tools/scale/harness/load.mjs"), "utf8");

function sampleBatch() {
  return buildBatchSql({
    forest: "main",
    convId: "conv-scale-dense-7",
    nodeIds: ["n-scale-dense-7", "n-scale-dense-7-run-1"],
    events: [
      { node: "n-scale-dense-7", time: 2000000 },
      { node: "n-scale-dense-7-run-1", time: 2000001 },
    ],
  });
}

test("batch SQL: ONE head increment per transaction; journal head+journal in ONE statement; NO temp-table DDL", () => {
  const sql = sampleBatch();
  // Exactly one UPDATE forests ... head increment in the whole script.
  assert.equal(sql.split("UPDATE forests SET head = head + 1").length - 1, 1);
  assert.match(sql, /UPDATE forests SET head = head \+ 1 WHERE forest_id = 'main' RETURNING head/);
  // The head increment and the journal INSERT are ONE statement (a data-
  // modifying CTE feeds the INSERT directly): commit_head IS that increment.
  assert.match(sql,
    /WITH h AS \(\n  UPDATE forests SET head = head \+ 1 WHERE forest_id = 'main' RETURNING head\n\)\nINSERT INTO journal[\s\S]*?FROM h\nJOIN conversations c/);
  // NO per-batch temp-table DDL anywhere (the previous DROP/CREATE TEMP TABLE
  // per batch was catalog churn — first-live defect ~1.9 s/batch, a 120 s
  // profile ballooned into a 1140 s "hold"). No CREATE/DROP TABLE at all.
  assert.doesNotMatch(sql, /CREATE TEMP TABLE/);
  assert.doesNotMatch(sql, /DROP TABLE/);
  assert.doesNotMatch(sql, /df_scale_batch_head/);
  // The head row is locked FIRST (documented A0.4 hook order): the head+journal
  // statement precedes the event append.
  assert.ok(sql.indexOf("WITH h AS (") < sql.indexOf("INSERT INTO node_events"),
    "head/journal statement must come first (head locked first)");
});

test("batch SQL: activity update is BATCH-BOUNDED (own VALUES input), exact GREATEST, no history scan", () => {
  const sql = sampleBatch();
  // Exact GREATEST (never a blind overwrite): correct for append-only
  // monotone synthetic visits AND for any pre-existing higher value.
  assert.match(sql, /SET latest_activity = GREATEST\(nf\.latest_activity, agg\.m\)/);
  assert.doesNotMatch(sql, /SET latest_activity = COALESCE\(x\.m, 0\)/);
  // Bounded sets: PK/index-constrained joins only — no bare node_flat scan
  // (the refresh is UPDATE ... SET ... FROM agg WHERE pk-match, never a
  // bare-history scan).
  assert.match(sql, /UPDATE node_flat nf\nSET latest_activity = GREATEST/);
  assert.match(sql, /WHERE nf\.forest_id = 'main' AND nf\.node_id = agg\.anc/);
  // REGRESSION (review defect, remaining ~1.9 s/batch root cause): the refresh
  // must be driven ONLY by the batch's OWN events — a bounded VALUES list of
  // (node_id, source_time) pairs INNER-joined to node_flat by PK (visible
  // nodes only) — NEVER a descendant walk (`desc_of`) and NEVER a rejoin of
  // the full node_events history.
  assert.match(sql, /FROM \(VALUES \('n-scale-dense-7', 2000000\), \('n-scale-dense-7-run-1', 2000001\)\) AS be\(node_id, source_time\)/);
  assert.match(sql, /JOIN node_flat nf ON nf\.forest_id = 'main' AND nf\.node_id = be\.node_id\n  WHERE NOT nf\.hidden/);
  assert.doesNotMatch(sql, /desc_of/);
  assert.doesNotMatch(sql, /unnest/);
  assert.doesNotMatch(sql, /JOIN node_events e ON/); // no history rejoin at all
});

test("batch SQL: empty event batch fails loudly (never malformed VALUES SQL)", () => {
  assert.throws(
    () => buildBatchSql({ forest: "main", convId: "c", nodeIds: [], events: [] }),
    /empty event batch/,
  );
});

test("batch SQL: journal row carries the CONVERSATION id with current claim_rev/owner", () => {
  const sql = sampleBatch();
  // Production journal shape: rev_before = rev_after = claim_rev,
  // owner_after = the conversation's current owner.
  assert.match(sql, /'activity', c\.claim_rev, c\.claim_rev, c\.owner_id/);
  assert.match(sql, /JOIN conversations c ON c\.conversation_id = 'conv-scale-dense-7'/);
  // The NODE id must never appear as the journal conversation id.
  assert.doesNotMatch(sql, /'n-scale-dense-7', 'activity'/);
});

test("batch SQL: genuinely RECURSIVE bounded UP-ancestor walk, visible ancestors only", () => {
  const sql = sampleBatch();
  // The self-referencing CTE lives under ONE WITH RECURSIVE (the previous
  // script lacked RECURSIVE and would fail at plan time). The walk goes UP
  // from each event node (indexed PK parent lookups, bounded by tree height)
  // — VISIBLE ancestors only (a hidden ancestor is never refreshed).
  assert.match(sql, /WITH RECURSIVE\nevent_max AS \(/);
  assert.match(sql, /up AS \([\s\S]*?FROM up u/);
  assert.match(sql, /JOIN node_flat cur ON cur\.forest_id = 'main' AND cur\.node_id = u\.anc/);
  assert.match(sql, /JOIN node_flat pn ON pn\.forest_id = 'main' AND pn\.node_id = cur\.parent_id/);
  assert.match(sql, /WHERE cur\.parent_id IS NOT NULL AND NOT pn\.hidden/);
  // Per-ancestor max over the carried batch times, then the single UPDATE.
  assert.match(sql, /agg AS \(\n  SELECT u\.anc, max\(u\.m\) AS m\n  FROM up u\n  GROUP BY u\.anc\n\)/);
  // Tree-only walks: node_flat is touched ONLY through ID-equality joins
  // (indexed PK lookups) — never a bare scan. Exactly four references:
  // event_max join, cur, pn, and the UPDATE target — each with forest+node
  // (or parent) predicates.
  assert.equal(sql.split("node_flat").length - 1, 4);
  assert.match(sql, /UPDATE node_flat nf\nSET latest_activity/);
  assert.doesNotMatch(sql, /FROM node_flat\s*\n/);
});

test("batch SQL: events/refresh/notify inside ONE transaction; marker is newline-terminated", () => {
  const sql = sampleBatch();
  assert.equal(sql.split("BEGIN;").length - 1, 1);
  assert.equal(sql.split("COMMIT;").length - 1, 1);
  const commitIdx = sql.indexOf("COMMIT;");
  assert.ok(sql.indexOf("INSERT INTO node_events") > 0);
  assert.ok(sql.indexOf("INSERT INTO node_events") < commitIdx, "events inside the transaction");
  assert.ok(sql.indexOf("pg_notify") < commitIdx, "notify inside the transaction");
  assert.ok(sql.indexOf("INSERT INTO journal") < commitIdx, "journal row inside the transaction");
  // The activity refresh reads the events appended EARLIER in the SAME
  // transaction (GREATEST over the batch's own source_time values).
  assert.ok(sql.indexOf("INSERT INTO node_events") < sql.indexOf("UPDATE node_flat"),
    "events must be appended before the activity refresh");
  // The persistent stdin stays OPEN: the marker is the FINAL line and MUST
  // end in a NEWLINE or psql may never flush it (the batch would hang).
  assert.ok(sql.endsWith("SELECT 'batch-done';\n"), "marker must end in a newline");
  assert.equal(
    sql.lastIndexOf("SELECT 'batch-done';"),
    sql.length - "SELECT 'batch-done';\n".length,
    "marker must be the final statement",
  );
});

test("claimCycleOnce pins: FOUR command outcomes incl. FINAL release before effects queries", () => {
  // The final release is SENT before the effects queries so its audit/
  // journal/receipt rows are included (exactly four outcomes per cycle).
  const finalIdx = LOAD_SRC.indexOf("frameCommand(finalReleaseId");
  const auditIdx = LOAD_SRC.indexOf("SELECT command_id, outcome_kind, rev_before, rev_after, actor_id FROM audit");
  assert.ok(finalIdx > 0 && auditIdx > finalIdx, "final release must precede the effects queries");
  // No 'unchanged' pass anywhere (a NoChange reply writes no journal row).
  assert.doesNotMatch(LOAD_SRC, /=== "unchanged"/);
  // Strict outcome gates for ALL FOUR commands.
  assert.match(LOAD_SRC, /claimResult\.outcome !== "claimed"/);
  assert.match(LOAD_SRC, /releaseResult\.outcome !== "released"/);
  assert.match(LOAD_SRC, /reclaimResult\.outcome !== "claimed"/);
  assert.match(LOAD_SRC, /finalResult\.outcome !== "released"/);
});

test("claimCycleOnce pins: release advances the rev; exact-4 journal window; four distinct ids", () => {
  // Production: Released(claimRev + 1) — the window covers ALL FOUR
  // rev_before values (the previous window missed the final release's row).
  assert.match(LOAD_SRC, /const revWindow = `\$\{observedRev\}, \$\{claimedRev\}, \$\{releasedRev\}, \$\{reclaimedRev\}`/);
  // Exact-4 assertions on every attributed table — never ">= 3".
  assert.match(LOAD_SRC, /journalRows\.length === 4/);
  assert.match(LOAD_SRC, /auditRows\.length === 4 && auditByCmd\.size === 4/);
  assert.match(LOAD_SRC, /receiptRows\.length === 4 && receiptByCmd\.size === 4/);
  assert.doesNotMatch(LOAD_SRC, /auditLines\.length >= 3|journalLines\.length >= 3|receiptLines\.length >= 3/);
  // Four DISTINCT command ids per cycle (global across phases via seq).
  assert.match(LOAD_SRC, /scale-final-release-\$\{commandSeq\}/);
});

test("claimCycleOnce pins: ACTUAL-claimer attribution + observed_rev + SQL-direct observed_owner NULL + wire-delivered badge", () => {
  // Audit + receipts are attributed to the ACTUAL observed claimer
  // (actor_id == expectedOwner); another actor's row SURFACES and fails
  // (never filtered away in WHERE — "no other-actor result hidden").
  assert.ok(LOAD_SRC.includes("const auditActorOk = auditRows.length === 4 && auditRows.every((r) => r[4] === expectedOwner);"),
    "audit must attribute every row to the actual claimer");
  assert.ok(LOAD_SRC.includes("const receiptActorOk = receiptRows.length === 4 && receiptRows.every((r) => r[2] === expectedOwner);"),
    "receipts must attribute every row to the actual claimer");
  // PRODUCTION observed_owner: Claimed/Released replies store NO observed
  // owner (Receipt.from: observedOwner = ReplyKind.observedOwner — None for
  // Claimed/Released). The NULL-ness is checked IN SQL DIRECTLY
  // (`observed_owner IS NULL` -> t/f, the journal commit_head pattern) — NOT
  // a coalesced empty string, which cannot distinguish NULL from ''. Any
  // non-null owner fails closed.
  assert.ok(LOAD_SRC.includes("const receiptObservedOwnerOk = receiptRows.length === 4 && receiptRows.every((r) => r[4] === \"t\");"),
    "receipts must enforce observed_owner IS NULL via the SQL t/f flag");
  assert.ok(!LOAD_SRC.includes("coalesce(observed_owner"),
    "observed_owner must NEVER be coalesced to an empty string");
  // The receipts query is forest-scoped and SELECTs actor_id + observed_rev +
  // the direct IS NULL flag.
  assert.ok(LOAD_SRC.includes("SELECT command_id, outcome_kind, actor_id, observed_rev, (observed_owner IS NULL)"),
    "receipts query must select actor_id + observed_rev + direct IS NULL");
  assert.ok(LOAD_SRC.includes("FROM receipts WHERE forest_id = '${C.FOREST}' AND command_id IN"),
    "receipts query must be forest-scoped");
  // observed_rev: the FOUR exact cycle revisions, each linked to its command
  // (production Receipt.from: observedRev = the reply's revision).
  assert.ok(LOAD_SRC.includes("[claimCommandId, String(claimedRev)]"),
    "claim receipt must carry the post-claim rev");
  assert.ok(LOAD_SRC.includes("[releaseCommandId, String(releasedRev)]"),
    "release receipt must carry the post-release rev");
  assert.ok(LOAD_SRC.includes("[reclaimCommandId, String(reclaimedRev)]"),
    "reclaim receipt must carry the post-reclaim rev");
  assert.ok(LOAD_SRC.includes("[finalReleaseId, String(finalRev)]"),
    "final-release receipt must carry the final rev");
  assert.ok(LOAD_SRC.includes("const receiptRevOk = receiptRows.length === 4 &&"),
    "receiptRevOk must require exactly four rows");
  assert.ok(LOAD_SRC.includes("receiptRevByCmd.get(cmdId) === rev"),
    "every receipt rev must equal its command's expected rev");
  // The audit query SELECTs actor_id (attribution evidence).
  assert.ok(LOAD_SRC.includes("SELECT command_id, outcome_kind, rev_before, rev_after, actor_id FROM audit"),
    "audit query must select actor_id");
  // dbEffectsOk folds in ALL attribution + observed_owner + rev checks (fail closed).
  assert.ok(LOAD_SRC.includes("const dbEffectsOk = journalOk && auditOk && auditActorOk && receiptOk &&"),
    "dbEffectsOk must include the audit attribution check");
  assert.ok(LOAD_SRC.includes("receiptActorOk && receiptObservedOwnerOk && receiptRevOk;"),
    "dbEffectsOk must include receiptActorOk + receiptObservedOwnerOk + receiptRevOk");
  // WIRE-delivered badge verification (the ACTUAL result frame, not only DB
  // rows): claimed/reclaim attribute the ISSUER at the new rev; released /
  // final-release carry owner NULL. Missing/malformed badge fails closed.
  assert.ok(LOAD_SRC.includes("const claimObs = claimResult.observed;"),
    "claim wire badge must be read from the result frame");
  assert.ok(LOAD_SRC.includes("const releaseObs = releaseResult.observed;"),
    "release wire badge must be read from the result frame");
  assert.ok(LOAD_SRC.includes("const reclaimObs = reclaimResult.observed;"),
    "reclaim wire badge must be read from the result frame");
  assert.ok(LOAD_SRC.includes("const finalObs = finalResult.observed;"),
    "final-release wire badge must be read from the result frame");
  assert.ok(LOAD_SRC.includes("if (claimObs === null || typeof claimObs !== \"object\" || Array.isArray(claimObs)) {"),
    "a missing/malformed claim badge must fail closed");
  assert.ok(LOAD_SRC.includes("if (releaseObs.owner !== null) {"),
    "released wire badge owner must be NULL");
  assert.ok(LOAD_SRC.includes("if (finalObs.owner !== null) {"),
    "final-release wire badge owner must be NULL");
  assert.ok(LOAD_SRC.includes("String(claimObs.claimRev ?? \"\") !== String(claimedRev)"),
    "claim wire badge claimRev must equal the post-claim rev");
  assert.ok(LOAD_SRC.includes("String(releaseObs.claimRev ?? \"\") !== String(releasedRev)"),
    "release wire badge claimRev must equal the post-release rev");
  assert.ok(LOAD_SRC.includes("String(reclaimObs.claimRev ?? \"\") !== String(reclaimedRev)"),
    "reclaim wire badge claimRev must equal the post-reclaim rev");
  assert.ok(LOAD_SRC.includes("String(finalObs.claimRev ?? \"\") !== String(finalRev)"),
    "final-release wire badge claimRev must equal the final rev");
});

// BOUNDED SANITIZED PATCH-GAP FACTS + EXACT PER-CONDITION COUNTER: the FIRST
// FEW violated conditions per socket record the exact diagnostic fields
// (numeric/protocol ONLY — never payloads); the anomaly COUNTER counts EVERY
// violated condition via THREE INDEPENDENT checks (the EXACT original
// semantics — a frame violating several conditions counts several times). The
// facts MIRROR the counter (no laundering); the cap bounds the FACTS only.
// Pins match the CODE (via includes(), not comments).
test("patch-gap fact pins: bounded facts; EXACT per-condition counter (three independent checks)", () => {
  // Bounded cap constant + the facts array on measurements.
  assert.ok(LOAD_SRC.includes("const PATCH_GAP_FACT_LIMIT = 5;"));
  assert.ok(LOAD_SRC.includes("patchGapFacts: [],"));
  // The bounded capture helper (cap enforced; never grows unbounded).
  assert.ok(LOAD_SRC.includes("#recordPatchGapFact(fact) {"));
  assert.ok(LOAD_SRC.includes("if (facts.length >= PATCH_GAP_FACT_LIMIT) return;"));
  // The fact records the EXACT diagnostic fields: observed base, expected
  // base, next, through, prev through, generation, reason — ALL numeric or a
  // FIXED reason string (sanitized by construction; NO payload/body field).
  assert.ok(LOAD_SRC.includes("base, expectedBase, next, through, prevThrough,"));
  assert.ok(LOAD_SRC.includes("generation: genNum, reason,"));
  // EXACT ORIGINAL COUNTER SEMANTICS RESTORED: THREE INDEPENDENT per-condition
  // checks — base===projNext, next===base+1, through nondecreasing — EACH
  // violated condition increments patchGap AND records a fact with its ACTUAL
  // reason (a frame violating several counts several times; no laundering).
  assert.ok(LOAD_SRC.includes("if (base !== expectedBase) {"));
  assert.ok(LOAD_SRC.includes("if (next !== base + 1) {"));
  assert.ok(LOAD_SRC.includes("if (through < prevThrough) {"));
  assert.ok(LOAD_SRC.includes('this.#recordPatchGapFact(fact("base-mismatch"));'));
  assert.ok(LOAD_SRC.includes('this.#recordPatchGapFact(fact("next-not-base+1"));'));
  assert.ok(LOAD_SRC.includes('this.#recordPatchGapFact(fact("through-decrease"));'));
  // THREE independent patchGap increments (one per condition) — pinned exactly.
  assert.equal((LOAD_SRC.match(/this\.#anomaly\("patchGap"\);/g) ?? []).length, 3);
  // Pin OUT the per-frame single-`||` variant (the counter must be per-condition).
  assert.doesNotMatch(LOAD_SRC, /if \(baseMismatch \|\| nextMismatch \|\| throughDecrease\)/);
  // Canonical parse: base/next/through via canonCounter (non-negative safe
  // integers), NEVER Number(...)/isFinite (which would coerce Number(null)->0).
  assert.ok(LOAD_SRC.includes("const base = canonCounter(o.base);"));
  assert.ok(LOAD_SRC.includes("const next = canonCounter(o.next);"));
  assert.ok(LOAD_SRC.includes("const through = canonCounter(o.through);"));
  assert.doesNotMatch(LOAD_SRC, /const base = Number\(o\.base\)/);
  // Generation discipline uses the CANONICAL POSITIVE parse (not parseInt).
  assert.ok(LOAD_SRC.includes("const genNum = canonCounter(o.generation, { positive: true });"));
  assert.doesNotMatch(LOAD_SRC, /const genNum = parseInt\(String\(o\.generation/);
});

// PURE unit tests for the canonical wire-counter parse (exported): junk is
// rejected (never coerced), precision is never lost, ranges are enforced.
test("canonCounter: canonical decimal parse — rejects junk, no Number(null)->0, no unsafe", () => {
  // Canonical non-negative integers (string or safe-integer number).
  assert.equal(canonCounter("0"), 0);
  assert.equal(canonCounter("42"), 42);
  assert.equal(canonCounter(7), 7);
  // Positive mode requires >= 1.
  assert.equal(canonCounter("1", { positive: true }), 1);
  assert.equal(canonCounter("0", { positive: true }), null);
  assert.equal(canonCounter(0, { positive: true }), null);
  // JUNK rejected (null) — NEVER the Number(null)->0 coercion trap.
  assert.equal(canonCounter(null), null);
  assert.equal(canonCounter(undefined), null);
  assert.equal(canonCounter(""), null);
  assert.equal(canonCounter({}), null);
  assert.equal(canonCounter(true), null);
  assert.equal(canonCounter(() => {}), null);
  // Non-canonical decimal forms rejected.
  assert.equal(canonCounter("04"), null);  // leading zero
  assert.equal(canonCounter("-5"), null);  // negative sign
  assert.equal(canonCounter("+5"), null);  // positive sign
  assert.equal(canonCounter("5.0"), null); // decimal point
  assert.equal(canonCounter("1e3"), null); // exponent
  assert.equal(canonCounter(" 5"), null);  // leading whitespace
  assert.equal(canonCounter("5 "), null);  // trailing whitespace
  // Unsafe integers rejected (no precision loss / truncation).
  assert.equal(canonCounter("9007199254740993"), null); // 2^53+1 (unsafe)
  assert.equal(canonCounter(Number.MAX_SAFE_INTEGER), Number.MAX_SAFE_INTEGER);
  // Numeric non-integers rejected.
  assert.equal(canonCounter(5.5), null);
  assert.equal(canonCounter(NaN), null);
  assert.equal(canonCounter(Infinity), null);
});

test("startPaced pins: slot pacing from t=0 through the deadline; prompt abort; no lost children", () => {
  // The loop must NOT exit after a sleep before the final batch: a batch is
  // issued at every fixed slot while slotAt <= endAt, starting AT t=0.
  assert.match(LOAD_SRC, /const slotAt = startedAt \+ slot \* intervalMs;/);
  assert.match(LOAD_SRC, /if \(slotAt > endAt\) break;/);
  assert.match(LOAD_SRC, /const waitMs = slotAt - Date\.now\(\);/);
  assert.match(LOAD_SRC, /if \(waitMs > 0\) await sleep\(waitMs\);/);
  // SLOW-ACK BOUND: elapsed slots are SKIPPED so the hold stays wall-clock
  // bounded at the deadline (first-live defect: 1.9s/batch x 601 slots =
  // 1140s "hold" on a 120s profile). The rate gate fails honestly.
  assert.match(LOAD_SRC, /const behind = Math\.floor\(\(Date\.now\(\) - startedAt\) \/ intervalMs\);/);
  assert.match(LOAD_SRC, /if \(behind > slot\) slot = behind;/);
  // Session closure interrupts the loop promptly; the marker waits on stderr.
  assert.match(LOAD_SRC, /while \(!this\.#closed\) \{/);
  assert.match(LOAD_SRC, /this\.#awaitMarker\("batch-done", 30000, \(\) => this\.#errBuf\.trim\(\)\.slice\(0, 300\)\)/);
  // Telemetry span is MEASURED from real batch timestamps (never fabricated).
  assert.match(LOAD_SRC, /this\.#lastBatchAt = Date\.now\(\);/);
});

test("checkClosed pins: a socket closure is ONE anomaly, never one per poll", () => {
  // First-live defect: polling an already-closed client every hold-loop
  // iteration inflated closedUnexpectedly (3456 across 18 sockets on a
  // 1140s ballooned hold). The raw client latches `closed` ONCE; the
  // accounting must mirror that.
  assert.match(LOAD_SRC, /#closeCounted = false;/);
  assert.match(LOAD_SRC, /if \(!this\.#closeCounted\) \{\s*this\.#closeCounted = true;\s*this\.#anomaly\("closedUnexpectedly"\);/);
});

// CLIENT-SIDE CLOSE DIAGNOSTICS (Task 2): bounded, sanitized per-socket close
// evidence — EXACT close timing + protocol close code/reason + last-activity
// idle span. Observation ONLY: never reconnects, never sends dummy traffic,
// never masks the closure. Pins match the CODE (via includes(), not comments).
test("close-evidence pins: exact close timing + protocol code, observation only", () => {
  // Bounded watcher lifetime; EXACT close timing via waitForClose (not the poll).
  assert.ok(LOAD_SRC.includes("const CLOSE_WATCH_TIMEOUT_MS = 1_800_000;"));
  assert.ok(LOAD_SRC.includes("this.#client.waitForClose(CLOSE_WATCH_TIMEOUT_MS).then((info) => {"));
  assert.ok(LOAD_SRC.includes("this.#closedAtMs = Date.now();"));
  // Last-activity reference point (idle-timeout diagnosis) on EVERY frame.
  assert.ok(LOAD_SRC.includes("this.#lastFrameMs = Date.now();"));
  // Close evidence carries protocol code/reason + counters ONLY (never a body).
  assert.ok(LOAD_SRC.includes("closeEvidence() {"));
  assert.ok(LOAD_SRC.includes("closeCode: this.#closeInfo?.code ?? null,"));
  assert.ok(LOAD_SRC.includes("closeReason: this.#closeInfo?.reason ?? null,"));
  assert.ok(LOAD_SRC.includes("idleMsAtClose,"));
  // Observation ONLY: the close watcher records evidence — it must never send
  // anything (no reconnect, no dummy/keep-alive traffic) and never throw into
  // the read path. The watcher body is a pure recorder: no sendText call.
  const watcherStart = LOAD_SRC.indexOf("this.#client.waitForClose(CLOSE_WATCH_TIMEOUT_MS)");
  const watcherBody = LOAD_SRC.slice(watcherStart, LOAD_SRC.indexOf(".catch(() => {", watcherStart));
  assert.ok(watcherStart > 0 && watcherBody.includes("this.#closedAtMs = Date.now();"));
  assert.ok(!watcherBody.includes("sendText"), "the close watcher must never send (no masking/reconnect/dummy traffic)");
  assert.ok(!watcherBody.includes("this.connect("), "the close watcher must never reconnect");
  // UNEXPECTED closures are distinguished from normal teardown closes: the
  // watcher flags a close that happens while NOT stopping, and the first-
  // failure callback fires ONLY for unexpected closures (no shutdown race).
  assert.ok(LOAD_SRC.includes("this.#closedWasUnexpected = !this.#stopping;"));
  assert.ok(LOAD_SRC.includes("if (this.#closedWasUnexpected && !this.#onCloseFired) {"));
  // Close evidence carries the unexpected flag + the OBSERVED actor (identity proof).
  assert.ok(LOAD_SRC.includes("unexpected: this.#closedWasUnexpected,"));
  assert.ok(LOAD_SRC.includes("observedActor: this.#observedActor,"));
  // Actor identity is OBSERVED from the server welcome frame (never assumed).
  assert.ok(LOAD_SRC.includes("this.#observedActor = String(o.actor ?? \"\");"));
  assert.ok(LOAD_SRC.includes("get observedActor() { return this.#observedActor; }"));
});

test("claim-cycle + socket-role pins: role-labelled sockets for bounded close evidence", () => {
  // The four-command claim cycle lives in load.mjs (driven by the dedicated
  // claim socket in main.mjs — pinned in run-contract.test.mjs).
  assert.ok(LOAD_SRC.includes("export async function claimCycleOnce"));
  // Role-labelled sockets (raw-<i> / warm / claim) for bounded close evidence.
  assert.ok(LOAD_SRC.includes("constructor(actor, role = \"unknown\", { onClose } = {})"));
  assert.ok(LOAD_SRC.includes("this.#role = String(role ?? \"unknown\");"));
  assert.ok(LOAD_SRC.includes("get role() { return this.#role; }"));
  // claimCycleOnce verifies the claim OWNER is the OBSERVED claim actor (never
  // an assumed identity): the journal/receipt/audit attribution is keyed to it.
  assert.ok(LOAD_SRC.includes("expectedOwner = null"));
  assert.ok(LOAD_SRC.includes("if (expectedOwner !== null && ownerAfterClaim !== expectedOwner)"));
});

test("passive per-phase + claim-result attribution pins: bounded timestamps, additive, no gate/byte/ACK coupling", () => {
  // freshGenState carries ONE timestamp slot per phase (bounded; never a log).
  assert.ok(LOAD_SRC.includes("openedAtMs: null, geometryAtMs: null, detailAtMs: null, readyAtMs: null"));
  // #onFrame records FIRST-arrival phase times (ADDITIVE; the ACK/byte/anomaly
  // logic is untouched and never reads these).
  assert.ok(LOAD_SRC.includes("if (st.openedAtMs === null) st.openedAtMs = Date.now();"));
  assert.ok(LOAD_SRC.includes("if (st.geometryAtMs === null) st.geometryAtMs = Date.now();"));
  assert.ok(LOAD_SRC.includes("if (st.detailAtMs === null) st.detailAtMs = Date.now();"));
  // REPAIR (final review): the FIRST geometry band arrives INSIDE m2.opened
  // (the real server buildParts emits it there; normally NO separate geometry
  // chunk), so the opened case records it at the EXACT opened instant (SAME
  // frame), first-win. The chunk geometry/detail attribution above is UNCHANGED.
  assert.ok(LOAD_SRC.includes("if (String(o.band ?? \"\") === \"geometry\" && st.geometryAtMs === null) {"));
  assert.ok(LOAD_SRC.includes("st.geometryAtMs = st.openedAtMs;"));
  assert.ok(LOAD_SRC.includes("if (st.readyAtMs === null) st.readyAtMs = Date.now();"));
  // watchWindow turns the timestamps into offsets from the watch SEND time and
  // returns them as phaseMs (additive to the result; subscribeMs unchanged).
  assert.ok(LOAD_SRC.includes("opened: st.openedAtMs === null ? null : st.openedAtMs - t0,"));
  assert.ok(LOAD_SRC.includes("ready: st.readyAtMs === null ? null : st.readyAtMs - t0,"));
  assert.ok(LOAD_SRC.includes("subscribeMs, rows, frames, phaseMs,"));
  // The generation discipline (stale/malformed) is UNCHANGED by attribution.
  assert.ok(LOAD_SRC.includes("if (genNum < this.#prevGeneration) { this.#anomaly(\"staleGeneration\"); return; }"));
  // claimCycleOnce stamps the claim RESULT arrival on the SAME client clock as
  // commandSentAt (send→result attribution); the commit clock is never claimed.
  assert.ok(LOAD_SRC.includes("const claimResultAt = Date.now();"));
  assert.ok(LOAD_SRC.includes("commandSentAt, claimResultAt,"));
  assert.ok(LOAD_SRC.includes("await onClaimed({ commandSentAt, claimResultAt,"));
});

// ---------------------------------------------------------------------------
// REPAIR (M2-INVALIDATION-1D): per-(role/sub/generation) patch-gap breakdown —
// DETERMINISTIC REPLAY. These drive the PURE freshPatchGapEntry /
// applyPatchBreakdown — the SOLE logic #onFrame's m2.patch handler uses (the
// handler is the only caller; single source of truth). NO stack, NO frames:
// synthetic counter tuples verify the breakdown MIRRORS the three INDEPENDENT
// gap conditions EXACTLY (base BEHIND vs AHEAD, next != base+1, through
// decrease). The aggregate patchGap counter ALONE could never be reconstructed
// per role/sub/gen; this is the per-generation evidence.
// ---------------------------------------------------------------------------

test("patch-gap breakdown: a clean frame records patches + FIRST/LAST, zero gaps", () => {
  const e = freshPatchGapEntry(1);
  // The projection base-counter baseline is projNext=0. (REPAIR 3a: the
  // DB-watermark baseline lastThrough is seeded from the VALIDATED m2.ready
  // watermark — see the first-regression test below. This pure test exercises
  // applyPatchBreakdown with an explicit prevThrough input.)
  applyPatchBreakdown(e, { base: 0, next: 1, through: 5, expectedBase: 0, prevThrough: -1 });
  assert.equal(e.patches, 1);
  assert.equal(e.baseBehind, 0);
  assert.equal(e.baseAhead, 0);
  assert.equal(e.nextNotBasePlus1, 0);
  assert.equal(e.throughDecrease, 0);
  assert.equal(e.totalPatchGap, 0);
  assert.equal(e.firstBase, 0); assert.equal(e.lastBase, 0);
  assert.equal(e.firstNext, 1); assert.equal(e.lastNext, 1);
  assert.equal(e.firstThrough, 5); assert.equal(e.lastThrough, 5);
});

test("patch-gap breakdown: FIRST regression vs the Ready baseline is caught (REPAIR 3a)", () => {
  // REPAIR 3a: m2.ready seeds lastThrough from the EXACT VALIDATED Ready
  // watermark (the DB baseline), so the FIRST patch's `through` is compared
  // against the REAL baseline instead of the -1 sentinel — which previously let
  // a first regression (through below the baseline) pass silently.
  const readyWm = 10; // the validated m2.ready watermark = the DB baseline
  const e = freshPatchGapEntry(1);
  // FIRST patch: through (9) REGRESSES below the Ready baseline (10).
  applyPatchBreakdown(e, { base: 0, next: 1, through: 9, expectedBase: 0, prevThrough: readyWm });
  assert.equal(e.throughDecrease, 1);
  assert.equal(e.totalPatchGap, 1);
  // A FIRST patch AT (or above) the Ready baseline does NOT trip.
  const e2 = freshPatchGapEntry(1);
  applyPatchBreakdown(e2, { base: 0, next: 1, through: readyWm, expectedBase: 0, prevThrough: readyWm });
  assert.equal(e2.throughDecrease, 0);
  assert.equal(e2.totalPatchGap, 0);
});

test("m2.ready pins: the Ready watermark is validated EXACTLY + seeds lastThrough (REPAIR 3a)", () => {
  // The Ready branch must validate o.watermark via canonCounter (fail closed on
  // junk) and seed st.lastThrough from it — NEVER leave the -1 sentinel as the
  // first-patch baseline.
  assert.match(LOAD_SRC, /const readyWm = canonCounter\(o\.watermark\);/);
  assert.match(LOAD_SRC, /if \(readyWm === null\) \{ this\.#anomaly\("malformed"\); return; \}/);
  assert.match(LOAD_SRC, /st\.lastThrough = readyWm;/);
});

test("patch-gap breakdown: base BEHIND (stale DB) vs AHEAD are distinguished", () => {
  const behind = freshPatchGapEntry(1);
  applyPatchBreakdown(behind, { base: 3, next: 4, through: 5, expectedBase: 5, prevThrough: 5 });
  assert.equal(behind.baseBehind, 1); // 3 < 5 -> stale/behind
  assert.equal(behind.baseAhead, 0);
  assert.equal(behind.totalPatchGap, 1);
  const ahead = freshPatchGapEntry(1);
  applyPatchBreakdown(ahead, { base: 7, next: 8, through: 5, expectedBase: 5, prevThrough: 5 });
  assert.equal(ahead.baseAhead, 1); // 7 > 5 -> ahead
  assert.equal(ahead.baseBehind, 0);
  assert.equal(ahead.totalPatchGap, 1);
});

test("patch-gap breakdown: MULTI-anomaly SAME frame counts each condition independently (no laundering)", () => {
  const e = freshPatchGapEntry(1);
  // ONE frame violating ALL THREE: base=3 (<expected 5) -> behind; next=99
  // (!= base+1=4) -> nextNotBasePlus1; through=2 (<prevThrough 5) -> decrease.
  applyPatchBreakdown(e, { base: 3, next: 99, through: 2, expectedBase: 5, prevThrough: 5 });
  assert.equal(e.baseBehind, 1);
  assert.equal(e.nextNotBasePlus1, 1);
  assert.equal(e.throughDecrease, 1);
  assert.equal(e.totalPatchGap, 3); // == 1+1+1 (SUM, never merged/laundered to 1)
  assert.equal(e.patches, 1); // still exactly ONE patch frame
});

test("patch-gap breakdown: >5 anomalies are ALL counted (the 5-fact cap bounds FACTS, not counters)", () => {
  const e = freshPatchGapEntry(1);
  // 7 frames each violating next != base+1 (PATCH_GAP_FACT_LIMIT = 5).
  for (let i = 0; i < 7; i += 1) {
    applyPatchBreakdown(e, { base: i, next: i + 100, through: 0, expectedBase: i, prevThrough: 0 });
  }
  assert.equal(e.patches, 7);
  assert.equal(e.nextNotBasePlus1, 7); // ALL 7 counted (NOT capped at 5)
  assert.equal(e.totalPatchGap, 7);
});

test("patch-gap breakdown: generation rollover — each generation tracked independently", () => {
  const g1 = freshPatchGapEntry(1);
  const g2 = freshPatchGapEntry(2);
  applyPatchBreakdown(g1, { base: 5, next: 6, through: 10, expectedBase: 5, prevThrough: 10 });
  applyPatchBreakdown(g2, { base: 0, next: 0, through: 3, expectedBase: 0, prevThrough: -1 });
  // g1 clean; g2 next(0) != base+1(1) -> nextNotBasePlus1.
  assert.equal(g1.totalPatchGap, 0);
  assert.equal(g2.nextNotBasePlus1, 1);
  assert.equal(g2.totalPatchGap, 1);
  assert.equal(g1.generation, 1);
  assert.equal(g2.generation, 2);
});

test("patch-gap breakdown: FIRST/LAST summaries track the FIRST and LAST frame counters", () => {
  const e = freshPatchGapEntry(1);
  applyPatchBreakdown(e, { base: 0, next: 1, through: 5, expectedBase: 0, prevThrough: -1 });
  applyPatchBreakdown(e, { base: 1, next: 2, through: 9, expectedBase: 1, prevThrough: 5 });
  applyPatchBreakdown(e, { base: 2, next: 3, through: 12, expectedBase: 2, prevThrough: 9 });
  assert.equal(e.firstBase, 0); assert.equal(e.firstThrough, 5); // FIRST frame
  assert.equal(e.lastBase, 2); assert.equal(e.lastThrough, 12); // LAST frame
  assert.equal(e.patches, 3);
});

test("patch-gap breakdown: through-decrease (DB watermark regression) is detected", () => {
  const e = freshPatchGapEntry(1);
  applyPatchBreakdown(e, { base: 0, next: 1, through: 10, expectedBase: 0, prevThrough: -1 });
  applyPatchBreakdown(e, { base: 1, next: 2, through: 4, expectedBase: 1, prevThrough: 10 }); // 4 < 10
  assert.equal(e.throughDecrease, 1);
  assert.equal(e.totalPatchGap, 1);
});

test("patch-gap breakdown: NULL entry (generation bound exceeded) is a safe no-op", () => {
  // Overflow: #patchGenEntry returns null; applyPatchBreakdown must not throw.
  assert.equal(
    applyPatchBreakdown(null, { base: 1, next: 2, through: 3, expectedBase: 1, prevThrough: 3 }),
    null);
});

test("patch-gap breakdown: ready-watermark baseline — projNext starts at 0 so base=0 is clean", () => {
  // After m2.ready, st.projNext = 0 (projection baseline is ZERO, independent
  // of the DB watermark). The first patch with base=0 therefore matches.
  const e = freshPatchGapEntry(1);
  applyPatchBreakdown(e, { base: 0, next: 1, through: 0, expectedBase: 0, prevThrough: -1 });
  assert.equal(e.totalPatchGap, 0);
});