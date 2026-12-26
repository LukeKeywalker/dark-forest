// DarkForest scale harness — load model: persistent paced 50/s synthetic
// ingest, the authenticated raw-socket pool (continuous frame observers with
// strict per-frame ACKs), the deliberate stalled reader and the
// claim/release/reclaim cycles with SQL-attributed effects.
//
// Reuses e2e/harness/* READ-ONLY (imported, never modified): RawWsClient (with
// the additive continuous-observer API), loginCookie from browser.mjs.
// Synthetic-only; loopback-only; credentials are NEVER printed or logged.
//
// ACK contract (validated against the server source by
// tools/scale/tests/server-contract.test.mjs):
//   - m2.opened / m2.chunk carry a `watermark` (NOT `through`): the ACK's
//     `through` MUST be that watermark, and `bytes` the ACTUAL UTF-8 byte
//     length of the delivered frame text — exactly one ACK per frame,
//     immediately (the server matches strict FIFO on bytes + through +
//     subId + generation; a wrong value is an ignored ACK = failure);
//   - m2.patch carries `through`: ACK with that value;
//   - m2.ready is a CONTROL frame: NEVER ACKed (never credited);
//   - m2.historyPage: ACK with through "0" (history slot convention);
//   - resets, stale/future generations, seq discontinuities, missing chunks,
//     duplicates, bad counts and closures of healthy clients are ANOMALIES
//     that fail the run — never silently resynced.
//
// M1 test-session bucket note (server/RateLimiter: 20 burst / 20-per-60s PER
// PEER): the harness logs in AT MOST ONCE per synthetic actor and reuses that
// scoped session across the actor's sockets — no identity mixing.
import { spawn } from "node:child_process";
import path from "node:path";
import { RawWsClient, V, frameHello, frameCommand, frameClaim, frameRelease } from "../../../e2e/harness/wsclient.mjs";
import { loginCookie } from "../../../e2e/harness/browser.mjs";
import * as C from "./config.mjs";

const REPO_ROOT = path.resolve(new URL(".", import.meta.url).pathname, "../../..");
const LIFECYCLE = path.join(REPO_ROOT, "tools", "engine", "pg-lifecycle.sh");

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

// --- scoped synthetic session reuse (one login per actor per run) ------------

const sessionCache = new Map(); // actor -> "df_session=<value>" (never logged)

export async function scopedSessionCookie(server, actor) {
  if (!C.LOAD.actors.includes(actor)) {
    throw new Error(`scale: refusing unknown synthetic actor '${actor}'`);
  }
  if (sessionCache.has(actor)) return sessionCache.get(actor);
  const cookie = await loginCookie(server, actor);
  const header = `${cookie.name}=${cookie.value}`;
  sessionCache.set(actor, header);
  return header;
}

// ---------------------------------------------------------------------------
// 1. Persistent paced synthetic ingest (50/s; 10 events per 200 ms).
//    ONE persistent run-owned psql session under the lifecycle (a single
//    `docker exec`, never one per batch). Each batch is ONE transaction:
//    head-first journal (a SINGLE statement: WITH h AS (UPDATE forests ...
//    RETURNING head) INSERT ... SELECT FROM h — NO per-batch temp-table DDL)
//    -> event append -> the A0.4 set-based refreshEventActivity UPDATE over
//    the affected tree ONLY (exact GREATEST) -> pg_notify. The loop runs
//    CONCURRENTLY for the whole hold (startPaced); exact SQL deltas are
//    validated by the caller after the hold. Telemetry timestamps
//    (first/last batch) are the INDEPENDENT duration evidence — gates never
//    trust a caller-supplied duration.
// ---------------------------------------------------------------------------

/**
 * ONE atomic ingest batch as pure SQL text (exported for pure testing).
 * Correctness contract (each item is a real defect class this fixes):
 *  - EXACTLY ONE head increment per transaction. The head increment and the
 *    journal INSERT are ONE statement (`WITH h AS (UPDATE forests ... RETURNING
 *    head) INSERT ... SELECT ... FROM h`), so the journal's commit_head IS
 *    that increment atomically — and there is NO per-batch temp-table DDL
 *    (the previous DROP/CREATE TEMP TABLE per batch was pure catalog churn;
 *    first-live defect: ~1.9 s/batch instead of milliseconds, ballooning a
 *    120 s profile into a 1140 s "hold").
 *  - The head row is locked FIRST in the transaction (the documented A0.4
 *    hook order: head + journal + wake together, head locked first).
 *  - ACTIVITY REFRESH IS BATCH-BOUNDED, NOT HISTORY-BOUNDED: for this
 *    APPEND-only fixture the update is driven ONLY by the batch's OWN events
 *    (a bounded VALUES list of (node_id, source_time) pairs — never a
 *    per-batch descendant walk (`desc_of`) and never a rejoin of the full
 *    `node_events` history, the remaining root cause of the ~1.9 s/batch):
 *      1. `event_max`: the batch's own (node, time) pairs INNER-joined to
 *         node_flat by PK (bounded, indexed, VISIBLE nodes only) → per-node
 *         batch max;
 *      2. `up`: a genuinely RECURSIVE walk UP the ancestor chain from each
 *         event node (indexed PK parent lookups, bounded by tree height —
 *         VISIBLE ancestors only), carrying each batch max upward;
 *      3. the UPDATE applies the EXACT GREATEST semantics
 *         (latest_activity = GREATEST(existing, max batch time in the
 *         visible subtree)): under the append-only invariant (existing = max
 *         over all PRIOR events in the visible subtree; no topology/hidden
 *         changes during ingest) this equals the A0.4 refresh semantics for
 *         the batch, and it is never a blind overwrite. Correctness is
 *         enforced INDEPENDENTLY after the hold by the source-table
 *         recomputation (seed.mjs postHoldActivityCheckSql, gate
 *         ingest-activity-exact) — never by this loop's own bookkeeping.
 *  - The journal row carries the DENSE root's CONVERSATION id (never its node
 *    id) with the conversation's CURRENT claim_rev/owner (production journal
 *    shape: rev_before = rev_after = claim_rev, owner_after = current owner).
 *  - The 'batch-done' marker is the FINAL line and the persistent stdin stays
 *    OPEN: it MUST end in a NEWLINE or psql may never flush it (the batch
 *    would hang until its marker timeout).
 * `nodeIds` is retained in the signature for call-site clarity only: the walk
 * is derived from the events' OWN ids (the batch's bounded VALUES list), so
 * the parameter carries no SQL surface.
 */
export function buildBatchSql({ forest, convId, nodeIds, events }) {
  void nodeIds; // informational only — the bounded VALUES list drives the walk
  if (!Array.isArray(events) || events.length === 0) {
    // An empty VALUES list would be invalid SQL — the batch contract is
    // "exactly N events per batch"; fail loudly, never emit malformed SQL.
    throw new Error("buildBatchSql: empty event batch (invalid VALUES list)");
  }
  const values = events.map((e) => `('${e.node}', ${e.time}, 'observer', '{"synthetic":"load"}')`).join(",");
  const batchValues = events.map((e) => `('${e.node}', ${e.time})`).join(", ");
  return `BEGIN;
WITH h AS (
  UPDATE forests SET head = head + 1 WHERE forest_id = '${forest}' RETURNING head
)
INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
SELECT '${forest}', '${convId}', 'activity', c.claim_rev, c.claim_rev, c.owner_id, h.head
FROM h
JOIN conversations c ON c.conversation_id = '${convId}' AND c.forest_id = '${forest}';
INSERT INTO node_events (node_id, source_time, kind, data) VALUES ${values};
WITH RECURSIVE
event_max AS (
  SELECT be.node_id, max(be.source_time) AS m
  FROM (VALUES ${batchValues}) AS be(node_id, source_time)
  JOIN node_flat nf ON nf.forest_id = '${forest}' AND nf.node_id = be.node_id
  WHERE NOT nf.hidden
  GROUP BY be.node_id
),
up AS (
  SELECT em.node_id AS src, em.node_id AS anc, em.m
  FROM event_max em
  UNION ALL
  SELECT u.src, pn.node_id, u.m
  FROM up u
  JOIN node_flat cur ON cur.forest_id = '${forest}' AND cur.node_id = u.anc
  JOIN node_flat pn ON pn.forest_id = '${forest}' AND pn.node_id = cur.parent_id
  WHERE cur.parent_id IS NOT NULL AND NOT pn.hidden
),
agg AS (
  SELECT u.anc, max(u.m) AS m
  FROM up u
  GROUP BY u.anc
)
UPDATE node_flat nf
SET latest_activity = GREATEST(nf.latest_activity, agg.m)
FROM agg
WHERE nf.forest_id = '${forest}' AND nf.node_id = agg.anc;
SELECT pg_notify('darkforest_journal', '${forest}');
COMMIT;
SELECT 'batch-done';
`;
}

export class IngestLoop {
  #child = null;
  #buffer = "";
  #errBuf = "";
  #waiters = [];
  #closed = false;
  #batches = 0;
  #events = 0;
  #startedAt = 0;
  #firstBatchAt = 0;
  #lastBatchAt = 0;
  #endedAt = 0;
  #error = null;

  /** Start the persistent psql session; resolves once the session answers. */
  async start() {
    if (this.#child) return;
    this.#child = spawn(LIFECYCLE, ["psql", "-q", "-At", "-v", "ON_ERROR_STOP=1"], {
      cwd: REPO_ROOT,
      stdio: ["pipe", "pipe", "pipe"],
    });
    this.#child.stdout.on("data", (d) => this.#onData(d.toString()));
    // Credential safety: psql stderr is captured for FAILURE DIAGNOSIS ONLY
    // (truncated, sanitized by the evidence writer); it is never logged on
    // success and never contains session material (lifecycle-managed).
    this.#child.stderr.on("data", (d) => { this.#errBuf += d; });
    // A scoped psql error/exit FAILS LOUDLY AND PROMPTLY: every pending marker
    // rejects immediately with the (truncated) stderr — never a silent hang.
    this.#child.on("close", (code) => {
      this.#closed = true;
      const why = `ingest session closed (exit ${code}); stderr: ${this.#errBuf.trim().slice(0, 300) || "<empty>"}`;
      this.#error = this.#error ?? new Error(why);
      for (const w of this.#waiters.splice(0)) {
        if (!w.settled) { w.settled = true; w.reject(new Error(why)); }
      }
    });
    this.#child.stdin.write("SELECT 'ingest-ready';\n");
    await this.#awaitMarker("ingest-ready", 20000, () => this.#errBuf.trim().slice(0, 200));
  }

  /** True once the persistent psql session has ended (error OR clean close). */
  get closed() { return this.#closed; }

  #onData(text) {
    this.#buffer += text;
    let idx;
    while ((idx = this.#buffer.indexOf("\n")) >= 0) {
      const line = this.#buffer.slice(0, idx).trim();
      this.#buffer = this.#buffer.slice(idx + 1);
      if (!line) continue;
      const remaining = [];
      for (const w of this.#waiters) {
        if (w.settled) continue;
        if (w.matches(line)) { w.settled = true; w.resolve(line); }
        else remaining.push(w);
      }
      this.#waiters = remaining;
    }
  }

  #awaitMarker(marker, timeoutMs, errSource) {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        w.settled = true;
        reject(new Error(`ingest marker '${marker}' timed out; session stderr: ${typeof errSource === "function" ? errSource() : ""}`));
      }, timeoutMs);
      const w = {
        settled: false,
        matches: (line) => line.includes(marker),
        resolve: (line) => { clearTimeout(timer); resolve(line); },
        reject: (e) => { clearTimeout(timer); reject(e); },
      };
      this.#waiters.push(w);
      if (this.#closed) { clearTimeout(timer); reject(new Error("ingest session closed before marker")); }
    });
  }

  /** The deterministic node/conversation targets for batch `b` (dense root r). */
  #batchTargets(b) {
    const r = b % C.FIXTURE.denseRoots;
    const root = C.denseRootId(r);
    const nodes = [root];
    for (let i = 1; i <= C.FIXTURE.denseRunsPerRoot; i++) nodes.push(C.denseRunId(r, i));
    // 10 events per batch: the 8 tree nodes + 2 deterministic repeats.
    const events = [];
    const baseTime = 2_000_000 + b * 100;
    for (let i = 0; i < C.LOAD.ingestBatchEvents; i++) {
      events.push({ node: nodes[i % nodes.length], time: baseTime + i });
    }
    return { root, nodes, events };
  }

  /** One atomic batch: events + head + journal(commit_head) + activity refresh + notify. */
  #batchSql(b) {
    const r = b % C.FIXTURE.denseRoots;
    const { nodes, events } = this.#batchTargets(b);
    return buildBatchSql({
      forest: C.FOREST,
      convId: C.denseConvId(r), // the CONVERSATION id (never the node id)
      nodeIds: nodes,
      events,
    });
  }

  /**
   * Run the PACED load CONCURRENTLY for `durationMs` (the caller keeps the
   * healthy load up for the whole hold, setup already complete).
   *
   * PACING (no fabricated duration, hold never weakened): a batch is issued
   * at every fixed slot k*interval while k*interval <= deadline, starting AT
   * t=0 — so the FINAL batch is issued AT the deadline and its REAL ACK lands
   * at/after it (lastBatchAt >= startedAt + durationMs; both profile hold
   * durations divide the 200ms interval exactly). The telemetry span is
   * MEASURED from real batch timestamps — never caller-supplied. If ACKs run
   * slower than the interval, elapsed slots are SKIPPED (the loop stays
   * wall-clock-bounded at the deadline — the hold is never stretched by slow
   * batches; the rate gate fails honestly instead). An error or session
   * closure aborts the loop PROMPTLY (the caller's hold wait checks the same
   * state); stop() guarantees no lost psql child on any path.
   */
  async startPaced(durationMs) {
    await this.start();
    const startedAt = Date.now();
    this.#startedAt = startedAt;
    const endAt = startedAt + durationMs;
    const intervalMs = C.LOAD.ingestBatchIntervalMs;
    const loop = (async () => {
      let slot = 0;
      while (!this.#closed) {
        const slotAt = startedAt + slot * intervalMs;
        if (slotAt > endAt) break; // no further slot within the deadline
        const waitMs = slotAt - Date.now();
        if (waitMs > 0) await sleep(waitMs); // paced from t=0
        if (this.#closed) break;
        const sql = this.#batchSql(this.#batches);
        try {
          this.#child.stdin.write(sql);
          await this.#awaitMarker("batch-done", 30000, () => this.#errBuf.trim().slice(0, 300));
        } catch (err) {
          this.#error = err;
          throw new Error(`ingest batch ${this.#batches} failed: ${err.message}`);
        }
        if (this.#firstBatchAt === 0) this.#firstBatchAt = Date.now();
        this.#lastBatchAt = Date.now();
        this.#batches += 1;
        this.#events += C.LOAD.ingestBatchEvents;
        slot += 1;
        // BEHIND SCHEDULE (slow ACKs): skip the elapsed slots so the loop stays
        // wall-clock-bounded at the deadline — the hold is NEVER stretched by
        // slow batches (observed first-live: 1.9s/batch x 601 slots = 1140s
        // "hold" on a 120s profile). The rate gate fails HONESTLY when the
        // system cannot sustain 50/s; the pacing target stays 50/s.
        const behind = Math.floor((Date.now() - startedAt) / intervalMs);
        if (behind > slot) slot = behind;
      }
      this.#endedAt = Date.now();
    })();
    return loop;
  }

  /** Numeric stats + independent telemetry timestamps (valid after finish/stop). */
  stats() {
    const end = this.#endedAt || Date.now();
    const spanMs = this.#firstBatchAt > 0
      ? this.#lastBatchAt - this.#firstBatchAt + C.LOAD.ingestBatchIntervalMs
      : 0;
    return {
      batches: this.#batches,
      events: this.#events,
      seconds: (end - this.#startedAt) / 1000,
      measuredRatePerSec: spanMs > 0 ? (this.#events * 1000) / spanMs : null,
      startedAt: this.#startedAt,
      firstBatchAt: this.#firstBatchAt,
      lastBatchAt: this.#lastBatchAt,
      endedAt: this.#endedAt,
    };
  }

  async stop() {
    if (this.#child && !this.#closed) {
      try { this.#child.stdin.end(); } catch { /* ignore */ }
      await sleep(200);
      if (!this.#closed) this.#child.kill("SIGKILL");
    }
  }
}

// ---------------------------------------------------------------------------
// 2. Authenticated raw-socket pool with CONTINUOUS frame observers.
//    Every socket installs its observer BEFORE the hello frame, so no setup
//    frame (welcome / m2.supported) can be missed by a one-shot waiter. The
//    observer delivers each window-slot part EXACTLY ONCE and ACKs it
//    IMMEDIATELY with the strict per-frame contract above. Any protocol
//    violation (reset, stale/future generation, seq gap/duplicate, patch
//    discontinuity, bad count, unexpected closure) is recorded as an
//    ANOMALY that fails the run — there is no silent resync path anywhere.
// ---------------------------------------------------------------------------

let socketCounter = 0;
// Bounded lifetime for the per-socket close-timing watcher. Longer than any
// legitimate run (hold <= 600s + setup/teardown); on expiry the watcher
// resolves silently (socket never closed). Observation ONLY.
const CLOSE_WATCH_TIMEOUT_MS = 1_800_000;

// Bounded patch-gap fact capture: the FIRST FEW violated conditions per
// socket are recorded as sanitized numeric/protocol facts (never payloads);
// the anomaly counter still counts EVERY violated condition (per-condition,
// exactly as the original three independent checks). The cap bounds the
// FACTS, never the counter.
const PATCH_GAP_FACT_LIMIT = 5;
// Bound on per-generation patch-gap breakdown entries (REPAIR). Derived from
// the hold profile: the periodic warm socket re-watches every
// subscribeSampleIntervalMs (15s) => <= 40 generations over the 600s FULL hold
// (fewer over the quick 120s); raw/claim sockets watch far less. 256 is a
// generous safety bound — exceeding it is a bug (watch storm), signalled
// EXPLICITLY (patchGapOverflow, gated fail-closed in main.mjs) rather than
// silently dropped or grown unbounded.
const MAX_PATCH_GAP_GENERATIONS = 256;

// Canonical wire-counter parse. The M2 wire carries counters as decimal
// STRINGS (M2Codec: base.toString / next.toString / through.toString /
// generation.toString). A canonical counter is a plain decimal integer —
// digits only, NO sign, NO leading zeros (except the single "0"), NO decimal
// point / exponent / surrounding whitespace. `positive` requires >= 1;
// otherwise >= 0 is allowed. Everything else — null / undefined / "" /
// object / boolean / bigint, a sign, a decimal point, an exponent, leading
// zeros, whitespace, a negative value, or an unsafe (> 2^53-1) integer —
// returns null (malformed), so junk is NEVER silently coerced (notably the
// Number(null) -> 0 trap) and precision is never lost to truncation.
export function canonCounter(value, { positive = false } = {}) {
  let s;
  if (typeof value === "number") {
    if (!Number.isSafeInteger(value)) return null;
    s = String(value);
  } else if (typeof value === "string") {
    s = value;
  } else {
    return null;
  }
  if (!/^(0|[1-9]\d*)$/.test(s)) return null;
  const n = Number(s);
  if (!Number.isSafeInteger(n)) return null;
  if (positive ? n < 1 : n < 0) return null;
  return n;
}

// ---------------------------------------------------------------------------
// Per-(role/sub/generation) patch-gap breakdown (REPAIR) — PURE, exported for
// deterministic replay tests. `#onFrame`'s m2.patch handler is the SOLE caller
// (single source of truth): these functions mutate a per-generation entry to
// MIRROR the three INDEPENDENT gap conditions EXACTLY (base BEHIND vs AHEAD,
// next != base + 1, through decrease). Each violated condition is an
// INDEPENDENT increment (a frame violating several counts several times — NO
// laundering, NO merged counter). totalPatchGap == baseBehind + baseAhead +
// nextNotBasePlus1 + throughDecrease. FIRST/LAST counter summaries per gen.
// ---------------------------------------------------------------------------

// A fresh per-generation breakdown entry (all counters 0, summaries null).
export function freshPatchGapEntry(genNum) {
  return {
    generation: genNum,
    patches: 0, // total m2.patch frames seen for this generation
    baseBehind: 0, // base < expectedBase (DB watermark BEHIND projection)
    baseAhead: 0, // base > expectedBase (DB watermark AHEAD of projection)
    nextNotBasePlus1: 0, // next !== base + 1
    throughDecrease: 0, // through < previous through (DB watermark regressed)
    totalPatchGap: 0, // == baseBehind + baseAhead + nextNotBasePlus1 + throughDecrease
    firstBase: null, firstNext: null, firstThrough: null, // FIRST patch frame
    lastBase: null, lastNext: null, lastThrough: null, // LAST patch frame
  };
}

// Apply ONE m2.patch frame's data to a breakdown entry. `d` = { base, next,
// through, expectedBase, prevThrough }. Returns the mutated entry, or null if
// `entry` is null (generation bound exceeded — overflow is counted by the
// caller, nothing is recorded here). PURE + deterministic.
export function applyPatchBreakdown(entry, d) {
  if (entry === null || entry === undefined) return null;
  entry.patches += 1;
  if (entry.firstBase === null) {
    entry.firstBase = d.base; entry.firstNext = d.next; entry.firstThrough = d.through;
  }
  entry.lastBase = d.base; entry.lastNext = d.next; entry.lastThrough = d.through;
  if (d.base !== d.expectedBase) {
    if (d.base < d.expectedBase) entry.baseBehind += 1; else entry.baseAhead += 1;
    entry.totalPatchGap += 1;
  }
  if (d.next !== d.base + 1) { entry.nextNotBasePlus1 += 1; entry.totalPatchGap += 1; }
  if (d.through < d.prevThrough) { entry.throughDecrease += 1; entry.totalPatchGap += 1; }
  return entry;
}

function freshGenState(n) {
  return { n, lastSeq: -1, seqCount: 0, total: null, projNext: 0, lastThrough: -1,
    readySeen: false, geomBytes: 0, allBytes: 0, geometrySeen: false,
    // PASSIVE per-phase arrival attribution: ONE timestamp per phase per
    // generation (NEVER a per-frame log); offsets vs the watch SEND time are
    // computed in watchWindow. null = phase not observed. These feed the
    // bounded per-sample attribution ONLY — no gate/byte/ACK logic reads them.
    openedAtMs: null, geometryAtMs: null, detailAtMs: null, readyAtMs: null };
}

export class ScaleSocket {
  #client = null;
  #actor;
  #role; // diagnostic label: raw-<i> | warm | claim (bounded, sanitized)
  #subId;
  #generation = 0;
  #prevGeneration = 0;
  #observer = null;
  #genStates = new Map(); // generation number -> state (current + previous only)
  #setup = { welcome: null, supported: null };
  #stopping = false;
  #closeCounted = false; // a closure is ONE anomaly, never one per poll iteration
  // CLIENT-SIDE CLOSE DIAGNOSTICS (bounded, sanitized; NEVER a body/secret):
  // exact close timing + protocol close code/reason + last-activity idle span,
  // so a server-side idle-timeout hypothesis can be confirmed/refuted from the
  // run evidence. Observation ONLY — no reconnect, no dummy traffic, no masking.
  #connectedAtMs = null;
  #lastFrameMs = null; // last received text frame (idle-timeout reference point)
  #closedAtMs = null; // EXACT close-detection time (close watcher, not the poll)
  #closeInfo = null; // { code, reason } protocol-level only
  #framesAtClose = null;
  #windowsAtClose = null;
  #closedWasUnexpected = false; // true iff closed while NOT stopping (a real anomaly)
  #onCloseCb = null; // optional once-only callback (first-UNEXPECTED-failure capture)
  #onCloseFired = false;
  #observedActor = ""; // actor id OBSERVED from the server welcome frame (never assumed)
  measurements = {
    framesReceived: 0, acksSent: 0, ackBytes: 0, windows: 0,
    // ACK classification for the strict-FIFO audit: `acksCurrent` were sent
    // for the CURRENT generation (every one must match a live ledger entry —
    // the server's strict FIFO matched on bytes+through+subId+generation);
    // `acksSuperseded` were sent LATE for an already-superseded previous
    // generation (in-flight frames after an advanced-generation re-watch):
    // those are legitimate mismatches the server counts in `ackMismatch` —
    // the gate allows ackMismatch <= this count, never more.
    acksCurrent: 0, acksSuperseded: 0,
    observerOverflow: false, observerErrors: 0, setupLost: false,
    anomalies: {
      reset: 0, resetReasons: [], staleGeneration: 0, seqGap: 0, duplicate: 0,
      patchGap: 0, badTotal: 0, anchorLost: 0, closedUnexpectedly: 0, malformed: 0,
    },
    // Bounded sanitized FIRST-FEW patch-gap facts (numeric/protocol fields
    // ONLY — never payloads): observed base, expected base, next, through,
    // prev through, generation, reason. Capped at PATCH_GAP_FACT_LIMIT.
    patchGapFacts: [],
    // PER-(role/sub/generation) patch-event breakdown (REPAIR): the aggregate
    // patchGap counter ALONE cannot be reconstructed per role/sub/gen, so each
    // generation's patch activity + gap reasons (base BEHIND vs AHEAD,
    // next-not-base+1, through-decrease) + FIRST/LAST counter summaries are
    // retained HERE. EVERY generation with patch activity is kept (bounded by
    // MAX_PATCH_GAP_GENERATIONS; explicit overflow signal, gated fail-closed).
    // The breakdown MIRRORS the independent per-condition patchGap increments
    // (no laundering); the first-five facts above are UNCHANGED.
    patchGapByGeneration: {},
    patchGapOverflow: 0,
    bytesPerWindow: [], geometryTotalBytes: [], windowTotalBytes: [],
    geometryBandMissing: 0,
  };

  constructor(actor, role = "unknown", { onClose } = {}) {
    this.#actor = actor;
    this.#role = String(role ?? "unknown");
    this.#onCloseCb = typeof onClose === "function" ? onClose : null;
    socketCounter += 1;
    this.#subId = `scale-win-${socketCounter}`;
  }

  get actor() { return this.#actor; }
  get role() { return this.#role; }
  // The actor identity OBSERVED from the server welcome frame — the PROOF of
  // actor identity (never the hardcoded constructor value).
  get observedActor() { return this.#observedActor; }
  get client() { return this.#client; }
  get subId() { return this.#subId; }
  get setup() { return this.#setup; }
  get generation() { return this.#generation; }

  #anomaly(kind, detail) {
    const a = this.measurements.anomalies;
    if (kind === "reset") {
      a.reset += 1;
      a.resetReasons.push(String(detail ?? "?"));
    } else if (a[kind] !== undefined) {
      a[kind] += 1;
    } else {
      a[kind] = 1;
    }
  }

  // Bounded patch-gap fact capture: FIRST FEW gaps per socket only (numeric /
  // protocol fields — never payloads). The anomaly counter still counts every
  // gap; this evidence array is capped so it stays small regardless of volume.
  #recordPatchGapFact(fact) {
    const facts = this.measurements.patchGapFacts;
    if (facts.length >= PATCH_GAP_FACT_LIMIT) return;
    facts.push(fact);
  }

  // Per-generation patch-gap breakdown entry (REPAIR). Returns the entry for
  // `genNum`, creating it on the FIRST patch activity of that generation. Keeps
  // EVERY generation (bounded): on overflow it signals EXPLICITLY
  // (patchGapOverflow) and stops growing (never unbounded). The entry MIRRORS
  // the independent per-condition patchGap increments — no laundering.
  #patchGenEntry(genNum) {
    const byGen = this.measurements.patchGapByGeneration;
    const existing = byGen[genNum];
    if (existing !== undefined) return existing;
    if (Object.keys(byGen).length >= MAX_PATCH_GAP_GENERATIONS) {
      this.measurements.patchGapOverflow += 1; // explicit overflow (gated fail-closed)
      return null;
    }
    const entry = freshPatchGapEntry(genNum);
    byGen[genNum] = entry;
    return entry;
  }

  #ack(o, through, bytes) {
    // Strict per-frame application ACK: actual UTF-8 bytes of THIS frame,
    // through per the wire contract (opened/chunk: watermark; patch: through;
    // history: "0"). Ready is NEVER ACKed (control frame, never credited).
    const frameGen = parseInt(String(o.generation ?? "NaN"), 10);
    if (frameGen === this.#generation) this.measurements.acksCurrent += 1;
    else this.measurements.acksSuperseded += 1; // late legitimate superseded ACK
    this.#client.sendText(JSON.stringify({
      v: V, type: "m2.applied", subId: this.#subId,
      generation: String(o.generation ?? ""), through: String(through), bytes,
    }));
    this.measurements.acksSent += 1;
    this.measurements.ackBytes += bytes;
  }

  #stateFor(genNum) {
    let st = this.#genStates.get(genNum);
    if (!st) { st = freshGenState(genNum); this.#genStates.set(genNum, st); }
    // Bound: keep only the current and previous generation states.
    for (const k of this.#genStates.keys()) {
      if (k < this.#generation - 1) this.#genStates.delete(k);
    }
    return st;
  }

  /** Connect: observer FIRST, then hello — setup frames can never be missed. */
  async connect(server) {
    const cookie = await scopedSessionCookie(server, this.#actor);
    this.#client = await RawWsClient.connect({
      port: server.port,
      origin: server.origin,
      cookie,
    });

    // EXACT close-timing watcher (bounded; swallowed on expiry): resolves with
    // the protocol {code, reason} the moment the socket closes — no up-to-5s
    // poll lag — for client-side idle-timeout diagnosis. Observation ONLY:
    // never reconnects, never sends dummy traffic, never masks the closure.
    this.#connectedAtMs = Date.now();
    this.#client.waitForClose(CLOSE_WATCH_TIMEOUT_MS).then((info) => {
      if (this.#closedAtMs !== null) return;
      this.#closedAtMs = Date.now();
      // A close while NOT stopping is an UNEXPECTED closure (a real anomaly);
      // a close during stop() (teardown) is NORMAL — never the first-failure
      // capture. This settles the observer on shutdown with NO race: the
      // first-failure callback fires ONLY for unexpected closures (during the
      // hold), never for normal teardown closes.
      this.#closedWasUnexpected = !this.#stopping;
      // closeReason is a CLIENT-side protocol string from RawWsClient only
      // ("socket closed"/"socket error"/"client closed") or null — a server
      // close frame carries ONLY a code (RawWsClient never extracts a reason),
      // so NO private server reason string is ever recorded here.
      this.#closeInfo = { code: info?.code ?? null, reason: info?.reason ?? null };
      this.#framesAtClose = this.measurements.framesReceived;
      this.#windowsAtClose = this.measurements.windows;
      if (this.#closedWasUnexpected && !this.#onCloseFired) {
        this.#onCloseFired = true;
        if (this.#onCloseCb) {
          try { this.#onCloseCb(this.closeEvidence()); } catch { /* observation never throws into the read path */ }
        }
      }
    }).catch(() => { /* watcher expiry: socket never closed; silent, bounded */ });

    const subId = this.#subId;
    this.#observer = this.#client.observeFrames({
      predicate: (o) => {
        const t = String(o.type ?? "");
        return t === "welcome" || t === "m2.supported" || String(o.subId ?? "") === subId;
      },
      onFrame: (o, text) => this.#onFrame(o, text),
      maxPending: 4096,
    });

    this.#client.sendText(frameHello(`m2:scale-${this.#actor}-${socketCounter}-${Date.now()}`));
    // Bounded wait for the observer-captured setup frames (never a race: the
    // observer saw them the moment they arrived).
    const deadline = Date.now() + C.LOAD.setupTimeoutMs;
    while ((!this.#setup.welcome || !this.#setup.supported) && Date.now() < deadline) {
      await sleep(25);
      if (this.#client.closed) break;
    }
    if (!this.#setup.welcome || !this.#setup.supported) {
      this.measurements.setupLost = true;
      throw new Error(`scale socket ${this.#actor}: setup frames lost (welcome=${!!this.#setup.welcome} supported=${!!this.#setup.supported})`);
    }
    return { welcome: this.#setup.welcome, supported: this.#setup.supported };
  }

  #onFrame(o, text) {
    this.#lastFrameMs = Date.now(); // last ACTUAL received frame (idle reference)
    const t = String(o.type ?? "");
    if (t === "welcome") {
      this.#setup.welcome = o;
      // OBSERVE the actor identity from the server welcome frame (the proof of
      // actor identity / distinct session — never the hardcoded constructor value).
      this.#observedActor = String(o.actor ?? "");
      return;
    }
    if (t === "m2.supported") { this.#setup.supported = o; return; }
    if (String(o.subId ?? "") !== this.#subId) return; // foreign/history slot

    const bytes = Buffer.byteLength(text, "utf8"); // ACTUAL UTF-8 wire bytes
    this.measurements.framesReceived += 1;

    // Reset / anchor-loss are CONTROL frames: never ACKed; a reset on a
    // healthy client is a hard anomaly (no silent resync, ever).
    if (t === "m2.reset") { this.#anomaly("reset", o.reason); return; }
    if (t === "m2.anchorLost") { this.#anomaly("anchorLost"); return; }

    // Generation discipline: current or immediately-previous only. Older is
    // stale; newer is future (malformed) — both are failures, never ACKed.
    // CANONICAL POSITIVE parse: the wire generation is a decimal-string
    // counter >= 1 (watchWindow increments BEFORE the first watch), so junk
    // (null/""/sign/decimal/exponent/leading-zero/whitespace/unsafe) is
    // malformed — never a coerced or partially-parsed parseInt.
    const genNum = canonCounter(o.generation, { positive: true });
    if (genNum === null) { this.#anomaly("malformed"); return; }
    if (genNum < this.#prevGeneration) { this.#anomaly("staleGeneration"); return; }
    if (genNum > this.#generation) { this.#anomaly("malformed"); return; }
    const st = this.#stateFor(genNum);

    // PASSIVE per-phase arrival attribution (bounded: one timestamp per phase
    // per generation — NEVER a frame log; the ACK/byte/anomaly logic below is
    // UNCHANGED and never reads these). First-arrival wins. watchWindow turns
    // them into offsets from the watch SEND time.
    if (t === "m2.opened") {
      if (st.openedAtMs === null) st.openedAtMs = Date.now();
      // REPAIR (final review): the real server buildParts emits the FIRST
      // geometry band INSIDE m2.opened (normally NO separate geometry chunk),
      // so geometry latency would otherwise stay null. Record that first actual
      // band arrival at the EXACT opened instant (SAME frame). First-arrival
      // wins; the chunk geometry/detail attribution below is UNCHANGED.
      if (String(o.band ?? "") === "geometry" && st.geometryAtMs === null) {
        st.geometryAtMs = st.openedAtMs;
      }
    } else if (t === "m2.chunk") {
      if (String(o.band ?? "") === "geometry") {
        if (st.geometryAtMs === null) st.geometryAtMs = Date.now();
      } else if (st.detailAtMs === null) st.detailAtMs = Date.now();
    } else if (t === "m2.ready") {
      if (st.readyAtMs === null) st.readyAtMs = Date.now();
    }

    if (t === "m2.opened" || t === "m2.chunk") {
      const seq = Number(o.seq);
      const total = Number(o.total);
      if (!Number.isFinite(seq) || seq < 0 || !Number.isFinite(total) || total <= 0) {
        this.#anomaly("malformed"); return;
      }
      if (st.total === null) st.total = total;
      else if (st.total !== total) this.#anomaly("badTotal");
      if (seq === st.lastSeq + 1) {
        st.lastSeq = seq;
        st.seqCount += 1;
      } else if (seq <= st.lastSeq) {
        this.#anomaly("duplicate"); // duplicate seq: exactly-once violation
      } else {
        this.#anomaly("seqGap"); // missing chunk(s) before this one
      }
      if (String(o.band ?? "") === "geometry") st.geometrySeen = true;
      st.geomBytes += String(o.band ?? "") === "geometry" ? bytes : 0;
      st.allBytes += bytes;
      // opened/chunk carry a WATERMARK (not `through`): ACK through = watermark.
      const wm = String(o.watermark ?? "");
      if (!/^\d+$/.test(wm)) { this.#anomaly("malformed"); return; }
      this.#ack(o, wm, bytes);
      return;
    }

    if (t === "m2.ready") {
      // Control frame: NEVER ACKed (never credited).
      if (st.readySeen) { this.#anomaly("duplicate"); return; }
      // BASELINE (REPAIR 3a): the Ready frame's `watermark` IS the DB baseline
      // for the projection. Validate it EXACTLY (canonical non-negative safe
      // integer — never a coerced Number(null)->0 / truncated value); a
      // malformed watermark is malformed (fail closed). Seeding lastThrough from
      // it means the FIRST patch's `through` is compared against the REAL Ready
      // watermark instead of the -1 sentinel, which previously let a first
      // regression (through below the baseline) pass silently. The SAME validated
      // watermark is the baseline for every later patch comparison.
      const readyWm = canonCounter(o.watermark);
      if (readyWm === null) { this.#anomaly("malformed"); return; }
      st.readySeen = true;
      if (st.total !== null && st.seqCount !== st.total) this.#anomaly("seqGap");
      if (!st.geometrySeen) this.measurements.geometryBandMissing += 1;
      // Per-generation TOTALS (geometry band raw wire bytes vs ALL detail
      // bytes) — the geometry gate uses the TOTAL, not an arbitrary part.
      this.measurements.geometryTotalBytes.push(st.geomBytes);
      this.measurements.windowTotalBytes.push(st.allBytes);
      this.measurements.bytesPerWindow.push(st.allBytes);
      this.measurements.windows += 1;
      st.projNext = 0; // projection base-counter baseline is ZERO (independent of the DB watermark)
      st.lastThrough = readyWm; // DB-watermark baseline (REPAIR 3a): the FIRST patch's `through` is compared against this
      return;
    }

    if (t === "m2.patch") {
      // Canonical NON-NEGATIVE safe-integer parse (the wire carries decimal
      // strings). Junk (null/""/sign/decimal/exponent/leading-zero/
      // whitespace/unsafe) is malformed — NEVER a coerced Number(null)->0 or
      // a truncated value. base/through may be 0; next = base + 1.
      const base = canonCounter(o.base);
      const next = canonCounter(o.next);
      const through = canonCounter(o.through);
      if (base === null || next === null || through === null) {
        this.#anomaly("malformed"); return;
      }
      const expectedBase = st.projNext;
      const prevThrough = st.lastThrough;
      // PER-(role/sub/generation) breakdown (REPAIR): the PURE update below is
      // the SINGLE SOURCE OF TRUTH (deterministic-replay tested). It MIRRORS the
      // three INDEPENDENT gap conditions below EXACTLY. gapEntry is null when
      // the generation bound is exceeded (counted explicitly by #patchGenEntry).
      const gapEntry = this.#patchGenEntry(genNum);
      applyPatchBreakdown(gapEntry, { base, next, through, expectedBase, prevThrough });
      // Projection counters: base must equal the expected counter (strictly
      // +1 steps); through (DB watermark) must be nondecreasing. A gap is a
      // discontinuity -> failure, NEVER a silent resync. EXACT ORIGINAL
      // COUNTER SEMANTICS RESTORED: THREE INDEPENDENT checks — EACH violated
      // condition increments patchGap (a frame violating several conditions
      // counts several times). EACH violated condition ALSO records a bounded
      // fact carrying its ACTUAL reason — the facts mirror the counter (no
      // laundering); the 5-fact cap bounds the FACTS, never the counter.
      const fact = (reason) => ({
        base, expectedBase, next, through, prevThrough,
        generation: genNum, reason,
      });
      if (base !== expectedBase) {
        this.#recordPatchGapFact(fact("base-mismatch"));
        this.#anomaly("patchGap");
      }
      if (next !== base + 1) {
        this.#recordPatchGapFact(fact("next-not-base+1"));
        this.#anomaly("patchGap");
      }
      if (through < prevThrough) {
        this.#recordPatchGapFact(fact("through-decrease"));
        this.#anomaly("patchGap");
      }
      st.projNext = next;
      st.lastThrough = through;
      st.allBytes += bytes; // patches are transmitted DETAIL too
      this.#ack(o, o.through, bytes); // patch ACKs use `through`
      return;
    }

    if (t === "m2.historyPage") {
      // History slot convention: ACK with through "0" (defensive; window
      // sockets never request history pages).
      this.#ack(o, "0", bytes);
      return;
    }

    this.#anomaly("malformed"); // unknown frame on a window subId
  }

  /**
   * One watch + collect (advanced generation); records subscribe latency and
   * the per-generation TOTAL geometry/detail bytes. ACKs are the OBSERVER's
   * job (strict, immediate, exactly once) — this path only measures.
   */
  async watchWindow({ anchor = null, before = 80, after = 160, stage = "full" } = {}) {
    this.#prevGeneration = this.#generation;
    this.#generation += 1;
    const generation = String(this.#generation);
    const subId = this.#subId;
    const t0 = Date.now();
    this.#client.sendText(JSON.stringify({
      v: V, type: "m2.watch", subId, generation,
      anchor, before, after, depth: C.WATCH_DEPTH, layout: "workspace-v1", stage, folds: [],
    }));
    const isPart = (o) =>
      (o.type === "m2.opened" || o.type === "m2.chunk" || o.type === "m2.ready") &&
      String(o.subId ?? "") === subId && String(o.generation ?? "") === generation;
    // ONE waiter for the whole sequence (a per-frame nextText loop has a
    // missed-message race: back-to-back frames are dropped between waiters).
    const frames = await this.#client.nextFramesUntil(isPart, (o) => o.type === "m2.ready", 30000);
    const subscribeMs = Date.now() - t0;
    const st = this.#genStates.get(this.#generation) ?? freshGenState(this.#generation);
    const rows = frames.flatMap((f) => (String(f.band ?? "") === "geometry" ? (f.nodes ?? []) : [])).length;
    // PASSIVE per-phase attribution: arrival offsets from the watch SEND time
    // (t0). The send AND every arrival are stamped on the SAME client clock,
    // so these offsets are mutually comparable; they are NOT a server/commit
    // clock (unavailable in-browser — never claimed). null = phase not seen.
    const phaseMs = {
      opened: st.openedAtMs === null ? null : st.openedAtMs - t0,
      geometry: st.geometryAtMs === null ? null : st.geometryAtMs - t0,
      detail: st.detailAtMs === null ? null : st.detailAtMs - t0,
      ready: st.readyAtMs === null ? null : st.readyAtMs - t0,
    };
    return {
      subscribeMs, rows, frames, phaseMs,
      bytes: st.allBytes, // ALL transmitted detail bytes for this generation
      geometryTotalBytes: st.geomBytes, // TOTAL geometry-band wire bytes
      readySeen: st.readySeen,
    };
  }

  /** Healthy-client closure check (the main loop calls this during the hold).
   *  A closure counts ONCE per socket — polling an already-closed client every
   *  loop iteration must NOT inflate the anomaly count (the raw client itself
   *  latches `closed` once; the accounting mirrors that). */
  checkClosed() {
    if (this.#stopping) return false;
    if (this.#client && this.#client.closed) {
      if (!this.#closeCounted) {
        this.#closeCounted = true;
        this.#anomaly("closedUnexpectedly");
      }
      return true;
    }
    return false;
  }

  /**
   * Bounded, sanitized close evidence for THIS socket (client-side diagnosis of
   * the unexpected closures). Protocol-level fields ONLY (timing, close code,
   * close reason, idle span, counters) — never a frame body/secret. `null`
   * where a value is genuinely unavailable (honest, never fabricated).
   */
  closeEvidence() {
    const idleMsAtClose = this.#closedAtMs !== null && this.#lastFrameMs !== null
      ? this.#closedAtMs - this.#lastFrameMs : null;
    return {
      role: this.#role,
      actor: this.#actor,
      observedActor: this.#observedActor, // OBSERVED identity (the proof)
      subId: this.#subId,
      unexpected: this.#closedWasUnexpected, // true iff a real anomaly (not teardown)
      connectedAtMs: this.#connectedAtMs,
      lastFrameAtMs: this.#lastFrameMs,
      closedAtMs: this.#closedAtMs,
      idleMsAtClose,
      closeCode: this.#closeInfo?.code ?? null,
      closeReason: this.#closeInfo?.reason ?? null, // client-side protocol string only
      framesAtClose: this.#framesAtClose,
      windowsAtClose: this.#windowsAtClose,
    };
  }

  /** Observer health snapshot (overflow/errors are hard failures upstream). */
  observerHealth() {
    const stats = this.#client ? this.#client.observerStats() : [];
    const overflow = stats.some((s) => s.overflow);
    const errors = stats.reduce((a, s) => a + s.errors, 0);
    return { overflow, errors, stats };
  }

  async stop() {
    this.#stopping = true;
    if (this.#observer) this.#observer.stop();
    if (this.#client && !this.#client.closed) this.#client.close();
  }
}

// ---------------------------------------------------------------------------
// 3. The deliberate stalled reader: connects, watches, then STOPS ACKing and
//    STOPS consuming. The server's bounded stall policy must disconnect it
//    (close 1008); the disconnect is observed without consuming payloads.
//    Setup uses the CONTINUOUS observer (installed before hello) — the
//    one-shot nextText handshake has a missed-message race for frames that
//    arrive back-to-back before the next waiter registers.
// ---------------------------------------------------------------------------

export class StalledReader {
  #client = null;
  #observer = null;

  async connect(server) {
    const cookie = await scopedSessionCookie(server, "rae");
    this.#client = await RawWsClient.connect({
      port: server.port,
      origin: server.origin,
      cookie,
    });
    const setup = { welcome: null, supported: null };
    this.#observer = this.#client.observeFrames({
      predicate: (o) => o.type === "welcome" || o.type === "m2.supported",
      onFrame: (o) => {
        if (o.type === "welcome") setup.welcome = o;
        else setup.supported = o;
      },
    });
    this.#client.sendText(frameHello(`m2:scale-stalled-${Date.now()}`));
    const deadline = Date.now() + C.LOAD.setupTimeoutMs;
    while ((!setup.welcome || !setup.supported) && Date.now() < deadline) {
      await sleep(25);
      if (this.#client.closed) break;
    }
    this.#observer.stop();
    if (!setup.welcome || !setup.supported) {
      throw new Error("stalled reader: setup frames lost (race-free observer saw none)");
    }
    this.#client.sendText(JSON.stringify({
      v: V, type: "m2.watch", subId: "scale-stalled", generation: "1",
      anchor: null, before: 80, after: 160, depth: C.WATCH_DEPTH, layout: "workspace-v1", stage: "full", folds: [],
    }));
    // No ACKs, no consumption from here on: the server's credit accounting
    // must notice the un-ACKed outbound growth within its bounded stall
    // policy and disconnect (1008).
    return this.#client;
  }

  /** Observe the server-side disconnect WITHOUT consuming payload frames. */
  async observeDisconnect(timeoutMs) {
    if (!this.#client) throw new Error("stalled reader not connected");
    const t0 = Date.now();
    const info = await Promise.race([
      this.#client.waitForClose(timeoutMs),
      sleep(timeoutMs).then(() => null),
    ]);
    if (info === null) return { disconnectedObserved: false, disconnectMs: null };
    return { disconnectedObserved: true, disconnectMs: Date.now() - t0, closeInfo: info };
  }

  async stop() {
    if (this.#observer) this.#observer.stop();
    if (this.#client && !this.#client.closed) this.#client.close();
  }
}

// ---------------------------------------------------------------------------
// 4. Claim cycles (M1 command family over a progressive socket) with
//    SQL-ATTRIBUTED effects (every audit/journal/receipt assertion is keyed to
//    THIS cycle's command ids / revision window — no cross-cycle mixing).
//    `onClaimed` is awaited IMMEDIATELY after the claim commits (before the
//    release) while the claim is still held; latency is recorded from the
//    conservative EARLIER command timestamp (the commit is not directly
//    observable from the harness).
// ---------------------------------------------------------------------------

export async function claimCycleOnce({ server, pg, client, subId, convId, commandSeq, expectedOwner = null, onClaimed = null, onReleased = null, onStage = null, onSend = null, onResult = null }) {
  void server; // kept in the signature for call-site clarity
  // REPAIR (item 2): PASSIVE action-stage tracking. onStage is invoked BEFORE
  // each action/send/result/SQL/visibility step so that, at the hold cutoff, the
  // caller can SYNCHRONOUSLY copy WHICH action each in-flight attempt was in.
  // This is NOT a Promise restructuring — the per-attempt object is mutated in
  // place; the cutoff snapshot is a separate synchronous copy that is never
  // overwritten by later stage changes or by promise settlement.
  const stage = (s) => { if (onStage) onStage(s); };
  // REPAIR (round-19 review #2): stage BEFORE the internal row fetch, and parse
  // the rev with the STRICT canonical safe-decimal validator (canonCounter) —
  // '1junk' / leading-zero / malformed / unsafe are REJECTED, never parseInt'd.
  stage("db-initial");
  const row = await pg.conversationRow(convId);
  if (!row) throw new Error(`claim target conversation missing: ${convId}`);
  const [, revStr] = row;
  const observedRev = canonCounter(revStr);
  if (observedRev === null) throw new Error(`claim target rev is not a canonical safe decimal (conv ${convId}, cycle ${commandSeq})`);
  // REPAIR (round-19 review): SAFE-increment guard for the +1..+4 rev ladder
  // (claim R+1, release R+2, reclaim R+3, final R+4) — fail closed BEFORE any
  // increment rather than overflowing into an unsafe integer.
  if (!Number.isSafeInteger(observedRev + 4)) throw new Error(`claim rev ladder (+1..+4) would not be a safe integer (conv ${convId}, cycle ${commandSeq})`);
  const claimCommandId = `scale-claim-${commandSeq}`;
  const releaseCommandId = `scale-release-${commandSeq}`;
  const reclaimCommandId = `scale-reclaim-${commandSeq}`;
  const finalReleaseId = `scale-final-release-${commandSeq}`;
  const commandSentAt = Date.now(); // conservative EARLIER timestamp

  // (1) CLAIM — strict outcome: "claimed" ONLY (never "unchanged"/"conflict";
  //     a NoChange reply would write NO journal row and must NOT pass).
  stage("claim-send");
  // REPAIR (item 2): SYNCHRONOUS onSend with the EXACT commandSentAt — the SAME
  // value actionFacts records (NOT a second Date.now()) — to activate the
  // correlator for the FIRST CLAIM BEFORE client.sendText. NO async work.
  if (onSend) onSend("claim", commandSentAt);
  client.sendText(frameCommand(claimCommandId, subId, frameClaim(convId, observedRev)));
  stage("claim-result");
  const claimResult = JSON.parse(await client.nextText(
    (o) => o.type === "result" && o.commandId === claimCommandId, 15000));
  // PASSIVE send→result attribution: arrival of the claim RESULT frame, stamped
  // on the SAME client clock as commandSentAt (so the offsets are mutually
  // comparable). The commit itself is NOT directly observable in-browser and is
  // NEVER claimed; send→visible (other-browser DOM) stays a separate sample.
  const claimResultAt = Date.now();
  // REPAIR (item 2): SYNCHRONOUS onResult at the ACTUAL load result timestamp,
  // BEFORE DB verify — persists the result instant AS IT OCCURS (not after the
  // matching awaits) so a cycle pending at the cutoff still carries it.
  if (onResult) onResult("claim", claimResultAt);
  if (claimResult.outcome !== "claimed") {
    throw new Error(`claim outcome must be 'claimed', got '${claimResult.outcome ?? "?"}' (cycle ${commandSeq})`);
  }
  stage("claim-verify");
  const afterClaim = await pg.conversationRow(convId);
  const claimedRev = canonCounter(afterClaim[1]);
  if (claimedRev === null) throw new Error(`claim-verify rev is not a canonical safe decimal (conv ${convId}, cycle ${commandSeq})`);
  if (claimedRev !== observedRev + 1 || afterClaim[0] === "" || afterClaim[0] === null) {
    throw new Error(`claim must advance rev to ${observedRev + 1} and set an owner (cycle ${commandSeq})`);
  }
  const ownerAfterClaim = afterClaim[0];
  // ACTOR IDENTITY: the claim MUST be owned by the OBSERVED claim actor (passed
  // in from the server welcome frame — never an assumed/hardcoded identity). The
  // journal/receipt/audit attribution below is keyed to this owner, so a wrong
  // owner fails the cycle here (fail closed).
  if (expectedOwner !== null && ownerAfterClaim !== expectedOwner) {
    throw new Error(`claim owner must be '${expectedOwner}' (observed actor), got '${ownerAfterClaim}' (cycle ${commandSeq})`);
  }
  // WIRE-delivered observation (production contract: WsSession.resultFrame +
  // WireCodec result encoding): a `claimed` result attributes the badge to
  // the ISSUING actor at the NEW revision. Verify the frame the client
  // ACTUALLY received — not only the DB rows — fail closed on a missing or
  // malformed badge. (The DB receipt's observed_owner stays NULL; the wire
  // badge deliberately attributes the issuer — receiptFrame derives the same
  // owner on replay so the two never contradict.)
  const claimObs = claimResult.observed;
  if (claimObs === null || typeof claimObs !== "object" || Array.isArray(claimObs)) {
    throw new Error(`claim result frame missing/malformed observed badge (cycle ${commandSeq})`);
  }
  if (expectedOwner !== null && claimObs.owner !== expectedOwner) {
    throw new Error(`claim wire badge owner must be '${expectedOwner}' (issuer), got '${claimObs.owner ?? "null"}' (cycle ${commandSeq})`);
  }
  if (String(claimObs.claimRev ?? "") !== String(claimedRev)) {
    throw new Error(`claim wire badge claimRev must be '${claimedRev}', got '${claimObs.claimRev ?? "?"}' (cycle ${commandSeq})`);
  }

  // The claim is held NOW: give the caller its observation window (visible
  // badge in the other browser) before anything releases it.
  stage("claim-visibility");
  if (onClaimed) {
    await onClaimed({ commandSentAt, claimResultAt, observedRev, claimedRev, commandId: claimCommandId, claimResult });
  }

  // (2) RELEASE — production semantics: release ADVANCES the rev
  //     (Released(claimRev + 1)) and clears the owner.
  const releaseCommandSentAt = Date.now(); // conservative EARLIER release timestamp
  stage("release-send");
  // REPAIR (item 2): SYNCHRONOUS onSend (FIRST RELEASE) with the EXACT
  // releaseCommandSentAt — the SAME value actionFacts records (NOT a second
  // Date.now()) — BEFORE client.sendText. NO async work.
  if (onSend) onSend("release", releaseCommandSentAt);
  client.sendText(frameCommand(releaseCommandId, subId, frameRelease(convId, claimedRev)));
  stage("release-result");
  const releaseResult = JSON.parse(await client.nextText(
    (o) => o.type === "result" && o.commandId === releaseCommandId, 15000));
  const releaseResultAt = Date.now(); // passive send->result (release RESULT frame arrival)
  // REPAIR (item 2): SYNCHRONOUS onResult at the ACTUAL result timestamp BEFORE
  // DB verify — persists the release result instant AS IT OCCURS.
  if (onResult) onResult("release", releaseResultAt);
  if (releaseResult.outcome !== "released") {
    throw new Error(`release outcome must be 'released', got '${releaseResult.outcome ?? "?"}'`);
  }
  stage("release-verify");
  const afterRelease = await pg.conversationRow(convId);
  const releasedRev = canonCounter(afterRelease[1]);
  if (releasedRev === null) throw new Error(`release-verify rev is not a canonical safe decimal (conv ${convId}, cycle ${commandSeq})`);
  if ((afterRelease[0] !== "" && afterRelease[0] !== null) || releasedRev !== claimedRev + 1) {
    throw new Error(`release must clear the owner and advance rev to ${claimedRev + 1} (got '${afterRelease[0]}'/${releasedRev})`);
  }
  // WIRE contract: a `released` result carries owner NULL (must NEVER
  // identify an owner) at the advanced revision.
  const releaseObs = releaseResult.observed;
  if (releaseObs === null || typeof releaseObs !== "object" || Array.isArray(releaseObs)) {
    throw new Error(`release result frame missing/malformed observed badge (cycle ${commandSeq})`);
  }
  if (releaseObs.owner !== null) {
    throw new Error(`release wire badge owner must be null, got '${releaseObs.owner}' (cycle ${commandSeq})`);
  }
  if (String(releaseObs.claimRev ?? "") !== String(releasedRev)) {
    throw new Error(`release wire badge claimRev must be '${releasedRev}', got '${releaseObs.claimRev ?? "?"}' (cycle ${commandSeq})`);
  }

  // The release is held NOW: give the caller its observation window for the
  // RELEASED badge (owner EXPLICITLY cleared, rev advanced to releasedRev)
  // visible in the other browser BEFORE reclaim re-claims it. This is AWAITED
  // (required before reclaim) so a not-visible / timeout verdict fails the
  // cycle. Latency is recorded from the conservative EARLIER
  // releaseCommandSentAt (the commit itself is not directly observable).
  stage("release-visibility");
  if (onReleased) {
    await onReleased({
      releaseCommandSentAt, releaseResultAt, claimedRev, releasedRev,
      commandId: releaseCommandId, releaseResult,
    });
  }

  // (3) RECLAIM.
  stage("reclaim-send");
  client.sendText(frameCommand(reclaimCommandId, subId, frameClaim(convId, releasedRev)));
  stage("reclaim-result");
  const reclaimResult = JSON.parse(await client.nextText(
    (o) => o.type === "result" && o.commandId === reclaimCommandId, 15000));
  if (reclaimResult.outcome !== "claimed") {
    throw new Error(`reclaim outcome must be 'claimed', got '${reclaimResult.outcome ?? "?"}'`);
  }
  stage("reclaim-verify");
  const afterReclaim = await pg.conversationRow(convId);
  const reclaimedRev = canonCounter(afterReclaim[1]);
  if (reclaimedRev === null) throw new Error(`reclaim-verify rev is not a canonical safe decimal (conv ${convId}, cycle ${commandSeq})`);
  if (reclaimedRev !== releasedRev + 1 || afterReclaim[0] !== ownerAfterClaim) {
    throw new Error(`reclaim must advance rev to ${releasedRev + 1} and restore the owner (cycle ${commandSeq})`);
  }
  // WIRE contract: reclaim is a `claimed` result — badge = issuer + new rev.
  const reclaimObs = reclaimResult.observed;
  if (reclaimObs === null || typeof reclaimObs !== "object" || Array.isArray(reclaimObs)) {
    throw new Error(`reclaim result frame missing/malformed observed badge (cycle ${commandSeq})`);
  }
  if (expectedOwner !== null && reclaimObs.owner !== expectedOwner) {
    throw new Error(`reclaim wire badge owner must be '${expectedOwner}' (issuer), got '${reclaimObs.owner ?? "null"}' (cycle ${commandSeq})`);
  }
  if (String(reclaimObs.claimRev ?? "") !== String(reclaimedRev)) {
    throw new Error(`reclaim wire badge claimRev must be '${reclaimedRev}', got '${reclaimObs.claimRev ?? "?"}' (cycle ${commandSeq})`);
  }

  // (4) FINAL RELEASE — sent BEFORE the effects queries so its audit/journal/
  //     receipt rows are INCLUDED: EXACTLY FOUR command outcomes per cycle.
  stage("final-release-send");
  client.sendText(frameCommand(finalReleaseId, subId, frameRelease(convId, reclaimedRev)));
  stage("final-release-result");
  const finalResult = JSON.parse(await client.nextText(
    (o) => o.type === "result" && o.commandId === finalReleaseId, 15000));
  if (finalResult.outcome !== "released") {
    throw new Error(`final release outcome must be 'released', got '${finalResult.outcome ?? "?"}'`);
  }
  stage("final-release-verify");
  const afterFinal = await pg.conversationRow(convId);
  const finalRev = canonCounter(afterFinal[1]);
  if (finalRev === null) throw new Error(`final-release-verify rev is not a canonical safe decimal (conv ${convId}, cycle ${commandSeq})`);
  if ((afterFinal[0] !== "" && afterFinal[0] !== null) || finalRev !== reclaimedRev + 1) {
    throw new Error(`final release must clear the owner and advance rev to ${reclaimedRev + 1} (got '${afterFinal[0]}'/${finalRev})`);
  }
  // WIRE contract: final release is a `released` result — owner NULL.
  const finalObs = finalResult.observed;
  if (finalObs === null || typeof finalObs !== "object" || Array.isArray(finalObs)) {
    throw new Error(`final-release result frame missing/malformed observed badge (cycle ${commandSeq})`);
  }
  if (finalObs.owner !== null) {
    throw new Error(`final-release wire badge owner must be null, got '${finalObs.owner}' (cycle ${commandSeq})`);
  }
  if (String(finalObs.claimRev ?? "") !== String(finalRev)) {
    throw new Error(`final-release wire badge claimRev must be '${finalRev}', got '${finalObs.claimRev ?? "?"}' (cycle ${commandSeq})`);
  }

  // ATTRIBUTED DB effects — this cycle ONLY (command ids + revision window).
  // The window covers ALL FOUR commands' rev_before values (production:
  // claim/release EACH advance the rev by exactly 1):
  //   claim R->R+1, release R+1->R+2, reclaim R+2->R+3, final R+3->R+4.
  const cmdIds = `'${claimCommandId}', '${releaseCommandId}', '${reclaimCommandId}', '${finalReleaseId}'`;
  const revWindow = `${observedRev}, ${claimedRev}, ${releasedRev}, ${reclaimedRev}`;
  stage("effects-sql");
  const audit = await pg.sql(
    `SELECT command_id, outcome_kind, rev_before, rev_after, actor_id FROM audit
     WHERE forest_id = '${C.FOREST}' AND conversation_id = '${convId}'
       AND command_id IN (${cmdIds}) ORDER BY seq`);
  const auditRows = audit.split("\n").filter(Boolean).map((l) => l.split("|"));
  const auditByCmd = new Map(auditRows.map((r) => [r[0], r]));
  const journal = await pg.sql(
    `SELECT op, rev_before, rev_after, coalesce(owner_after,''), commit_head IS NOT NULL
     FROM journal WHERE forest_id = '${C.FOREST}' AND conversation_id = '${convId}'
       AND rev_before IN (${revWindow}) ORDER BY seq`);
  const journalRows = journal.split("\n").filter(Boolean).map((l) => l.split("|"));
  const receipts = await pg.sql(
    `SELECT command_id, outcome_kind, actor_id, observed_rev, (observed_owner IS NULL)
     FROM receipts WHERE forest_id = '${C.FOREST}' AND command_id IN (${cmdIds})`);
  const receiptRows = receipts.split("\n").filter(Boolean).map((l) => l.split("|"));
  const receiptByCmd = new Map(receiptRows.map((r) => [r[0], r[1]]));

  // EXACT expected journal sequence (production semantics; commit_head present
  // on EVERY row — atomic with the head increment; owner_after = actor on
  // claim, NULL on release).
  const expectedJournal = [
    ["claim", String(observedRev), String(claimedRev), ownerAfterClaim, "t"].join("|"),
    ["release", String(claimedRev), String(releasedRev), "", "t"].join("|"),
    ["claim", String(releasedRev), String(reclaimedRev), ownerAfterClaim, "t"].join("|"),
    ["release", String(reclaimedRev), String(finalRev), "", "t"].join("|"),
  ];
  const journalOk = journalRows.length === 4 &&
    journalRows.every((r, i) => r.join("|") === expectedJournal[i]);
  // EXACT audit: 4 rows, 4 DISTINCT command ids, exact outcomes + revisions.
  const auditOk = auditRows.length === 4 && auditByCmd.size === 4 &&
    auditByCmd.get(claimCommandId)?.[1] === "claimed" &&
    auditByCmd.get(claimCommandId)?.[2] === String(observedRev) &&
    auditByCmd.get(claimCommandId)?.[3] === String(claimedRev) &&
    auditByCmd.get(releaseCommandId)?.[1] === "released" &&
    auditByCmd.get(releaseCommandId)?.[2] === String(claimedRev) &&
    auditByCmd.get(releaseCommandId)?.[3] === String(releasedRev) &&
    auditByCmd.get(reclaimCommandId)?.[1] === "claimed" &&
    auditByCmd.get(reclaimCommandId)?.[2] === String(releasedRev) &&
    auditByCmd.get(reclaimCommandId)?.[3] === String(reclaimedRev) &&
    auditByCmd.get(finalReleaseId)?.[1] === "released" &&
    auditByCmd.get(finalReleaseId)?.[2] === String(reclaimedRev) &&
    auditByCmd.get(finalReleaseId)?.[3] === String(finalRev);
  // ACTUAL-claimer attribution: every audited command was decided FOR the
  // observed claimer (actor_id == expectedOwner). Rows from ANY other actor
  // are surfaced (never filtered away in WHERE) and fail this check.
  const auditActorOk = auditRows.length === 4 && auditRows.every((r) => r[4] === expectedOwner);
  // EXACT receipts: 4 rows, 4 DISTINCT command ids, exact outcomes.
  const receiptOk = receiptRows.length === 4 && receiptByCmd.size === 4 &&
    receiptByCmd.get(claimCommandId) === "claimed" &&
    receiptByCmd.get(releaseCommandId) === "released" &&
    receiptByCmd.get(reclaimCommandId) === "claimed" &&
    receiptByCmd.get(finalReleaseId) === "released";
  // ACTUAL-claimer attribution (receipts): every receipt row is the observed
  // claimer's (actor_id == expectedOwner); another actor's row surfaces and
  // fails (never hidden by a WHERE filter).
  const receiptActorOk = receiptRows.length === 4 && receiptRows.every((r) => r[2] === expectedOwner);
  // PRODUCTION observed_owner semantics: a Claimed/Released reply stores NO
  // observed owner (Receipt.from: observedOwner = ReplyKind.observedOwner —
  // None for Claimed/Released; only AlreadyClaimed/Conflict carry one). The
  // NULL-ness is checked IN SQL DIRECTLY (`observed_owner IS NULL` -> t/f,
  // the journal's commit_head pattern) — NOT via a coalesced empty string,
  // which cannot distinguish NULL from ''. Any non-null owner fails closed.
  const receiptObservedOwnerOk = receiptRows.length === 4 && receiptRows.every((r) => r[4] === "t");
  // observed_rev per production Receipt.from: observedRev = ReplyKind.
  // observedRev(reply) — Claimed(rev)/Released(rev) carry the reply's
  // revision, so the four receipts must show THIS cycle's four exact
  // revisions, each linked to its command (and, with receiptActorOk /
  // receiptOk, to its actor + outcome).
  const expectedReceiptRevs = new Map([
    [claimCommandId, String(claimedRev)],
    [releaseCommandId, String(releasedRev)],
    [reclaimCommandId, String(reclaimedRev)],
    [finalReleaseId, String(finalRev)],
  ]);
  const receiptRevByCmd = new Map(receiptRows.map((r) => [r[0], r[3]]));
  const receiptRevOk = receiptRows.length === 4 &&
    [...expectedReceiptRevs].every(([cmdId, rev]) => receiptRevByCmd.get(cmdId) === rev);
  const dbEffectsOk = journalOk && auditOk && auditActorOk && receiptOk &&
    receiptActorOk && receiptObservedOwnerOk && receiptRevOk;
  // REPAIR (round-19 review): the FINAL successful action stage is 'db-effects'
  // (after ALL attributed effects SQL completed). The effects-sql stage above
  // covers the query section; this is the terminal stage on the success path.
  stage("db-effects");

  return {
    commandSentAt, claimResultAt,
    observedRev, claimedRev, releasedRev, reclaimedRev, finalRev,
    commandId: claimCommandId,
    commandIds: [claimCommandId, releaseCommandId, reclaimCommandId, finalReleaseId],
    dbEffectsOk, journalOk, auditOk, receiptOk,
    auditLines: auditRows.length,
    journalLines: journalRows.length,
    receiptLines: receiptRows.length,
    claimOutcome: claimResult.outcome ?? null,
    releaseOutcome: releaseResult.outcome ?? null,
    reclaimOutcome: reclaimResult.outcome ?? null,
    finalReleaseOutcome: finalResult.outcome ?? null,
  };
}
