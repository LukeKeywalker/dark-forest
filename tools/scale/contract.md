# DarkForest M2 scale/load contract — `./verify scale` (executor E)

**Status: IMPLEMENTED (static phase) — reliability corrections for the first
live attempt; STILL UNVERIFIED.** This phase is STATIC ONLY: no build,
PostgreSQL, container, browser or live load was run, and NO syntax check or
self-test was executed this round (execution requires a separate grant).
The first live `./verify scale --quick` diagnostic (run `scale-20261223T060*
`, seed 21627) was **EXTERNALLY KILLED at the 1800 s tool timeout** despite
the 6800 s tool bound being irrelevant — the kill left a disposable fixture
attached with cleanup blocked (NOT touched by any worker since; resolve only
via the ownership-verified lifecycle stop). Provisional first-run findings
(E, reported; no full persisted evidence): base setup ~660 s including the
initial projection; a pacing defect held ~1140 s instead of the requested
120 s (~5.32 events/s instead of 50, from ~1.9 s/batch); disconnects; warm
subscribe p95 599 ms. The fixes below (overall foreground deadline, fixture
performance, ingest batch SQL) are **static corrections only — none of them
is measured or proven**; the historical failure stands in the record and no
pass is claimed.

Coordinate with: `docs/dark-forest-e2e.md` (performance checks — the budget
source), `tools/engine/m2-reads.md` amendment **A0** (V3 `node_flat`, the exact
keyset SQL, the A0.4 bulk-seed contract), `server/m2-contract.md` §9 (the safe
numeric metrics endpoint), `browser/m2-contract.md` §10 (DOM probes),
`tools/engine/contract.md` (M1 lifecycle), `e2e/run` + `e2e/harness/*`
(reused patterns — imported read-only, never modified).

---

## 1. Entry point and serialization

```
./verify scale                     # default: the EXACT full acceptance profile
./verify scale --quick             # DIAGNOSTIC, NON-ACCEPTANCE: shorter hold only
./verify scale --seed <int>        # recorded seed (jitter/wait bounds only)
```

- `tools/scale/run` is the entry; `./verify scale` dispatches to it (additive —
  the `laws`/`e2e`/`reload` verbs and every M1 gate are untouched).
- **Lock:** the runner holds the SAME shared build lock as every other entry
  (`exec 9<"$PWD/project/build.properties"; flock -x -w 600 9`) for the WHOLE
  run — before any build or PG action, and for the entire isolated scale run.
  It is never nested (no other lock is taken inside; the internal lock is the
  ONLY lock). A busy slot aborts the run; it never interrupts another worker.
- **Overall MONOTONIC foreground deadline (STRICTLY before the external kill):**
  the tool invocation is killed externally at **1800 s** (the first live quick
  attempt died that way with cleanup blocked). The runner therefore enforces:
  - **the clock starts BEFORE every waiting/prerequisite step** — the
    `START_EPOCH_S` assignment precedes the build-slot flock wait (up to
    600 s), the prerequisites, the build, PG start, populate, holds and
    teardown: the TOTAL whole duration **INCLUDING lock acquisition** is
    bounded, and the budget is re-checked (fail closed) immediately after the
    lock/prerequisite section; a watchdog at **+1620 s (< 1650 s) from entry
    INCLUDING startup** (sbt build + PG start + fixture populate + BOTH 600 s
    holds + monitored teardown), leaving the ~180 s cleanup reserve untouched;
    the deadline is measured MONOTONICALLY (`harness/deadline.mjs` — injected
    clocks; wall-clock jumps cannot distort it);
  - a bash `timeout` backstop around the harness at deadline **+ 60 s** with
    `-k 20` (TERM + kill grace): 1620 + 60 + 20 = 1700 — this WIDENS the
    margin to ~100 s before the 1800 s external hard kill so the single
    verified PG stop always has bounded time left; a hung harness still exits
    NONZERO before the hard kill and the EXIT trap stops the fixture;
  - **fail-closed hold admission:** a phase hold that cannot COMPLETE inside
    the remaining budget (hold + 90 s post-hold reserve) is NEVER started —
    holds and assertions are never cut to fit, and a hold is never left
    running at the watchdog/hard kill. TWO admission points: (a) the runner
    PREFLIGHTS after the build and BEFORE startup that **BOTH hold durations +
    the post-hold reserve** fit the remaining foreground budget (a profile
    whose holds can never complete is refused before any expensive work);
    (b) the harness re-checks **BOTH holds** before the FIRST (base) hold
    (`checkHoldStart("phase-base-both-holds", 2 × hold)`) and each hold again
    at its own start. Neither hold is ever shortened;
  - on timeout/crash the harness writes sanitized progress evidence
    (§6 `progress.json`) and exits nonzero. Fixture safety uses the SHARED
    source-only guard (`tools/engine/pg-guard.sh`, exactly like `e2e/run`):
    `refuse_prior_pg_tracking` runs **after the internal lock** and again
    **immediately before the fixture start** (the lifecycle `status` verb is
    NOT used as an exclusivity probe — "not running" can still mean RETAINED
    stale tracking); `record_owned_run scale` verifies the post-start state
    (both pointers regular nonsymlink files, exactly one ID=/RUN= field, valid
    12/64-hex container id, scale run format) and arms the verified teardown
    **ONLY after a successful start** (a failed/partial start exits before any
    stop is armed and touches no other owner); `PG_CID` comes from the
    guard-verified `PG_OWNED_ID` (tracking contents are NEVER printed). The
    stop goes through `stop_owned_run_once` on EVERY path (EXIT trap, INT/TERM
    signals, main flow) — a SINGLE verified attempt that is never retried
    (the guard marks ATTEMPTED before invoking the helper, so a signal during
    the stop can never repeat it), verifies the tracked state against the
    recorded run identity internally (replacement guard — no own duplicate
    helper exists), requires both pointers absent after a reported success,
    and forces a NONZERO exit on any teardown failure (`TEARDOWN_FAILED` is
    sticky).
- **Refusals (fail closed):** unknown arguments; any argument that looks like a
  URL, credential, host or path override; a non-loopback target; a missing or
  wrong-version prerequisite; **pre-existing PG run tracking** (the shared
  guard refuses to launch over it — a foreign fixture is never touched and
  the state is left alone, never auto-cleaned); docker unavailable; image
  `postgres:16-alpine` not present locally (never pulled). All host probes
  (java/docker) are BOUNDED (`timeout 30`) before start.
- **Toolchain (pinned, verified, bounded):** Java 21 RUNTIME
  (`/usr/lib/jvm/java-21-openjdk-amd64` — a JRE: `java`/`jpackage`/
  `keytool`/`rmiregistry` only, **NO `javac`**; the prereq check matches the
  installed CLI), Node **v24.22.3**
  (`~/.nvm/versions/node/v24.22.3`), sbt (project pins 1.10.7),
  `SBT_OPTS=-Xmx1536m -XX:ActiveProcessorCount=2`. Exactly ONE sbt build phase
  per run: `browser/fullLinkJS` + `export server/Runtime/fullClasspath`.
  No other sbt invocation, NO Java compilation anywhere: the projection is
  built by bounded-batch set-based SQL in BOTH phases (see §5).

## 2. Profiles

| profile | nodes | events | hold per phase | acceptance |
|---|---|---|---|---|
| `full` (default) | 100,000 seed + 1,000,000 at the 10x repeat | 1,000,000 seeded + 50/s live | 600 s (10 min) each phase | **YES** |
| `--quick` | identical data profile | identical | 120 s | **NO — labelled NON-ACCEPTANCE in every artifact** |

`--quick` changes TIME ONLY (hold duration). Data shape and every latency/byte
budget are identical; minimum SAMPLE COUNTS (subscribe samples, claim cycles)
scale with the hold so the short diagnostic still exercises every gate. Every
artifact carries `"acceptance": false` and the run directory is suffixed
`-NON-ACCEPTANCE`. A quick run can never launder a full run: the full profile
is the default and the only acceptance path.

### Full data profile (deterministic, synthetic, forest `main`)

The server seeds its small M1 fixture when empty; the scale fixture is added to
the SAME forest `main` (the server's configured forest id) with `n-scale-*` /
`conv-scale-*` ids, so the M1 fixture stays intact and the scale rows dominate
the top of the forest (all scale births are far above the M1 seed births).

- **100,000 nodes** composed of (exact counts asserted by independent SQL):
  - 3 claim-target roots (`n-scale-claim-{0,1,2}`), each its own conversation,
    NEWEST births ⇒ they render at the top of the viewport (badge checks need
    them on screen). Their conversations are seeded **`Failed` + unclaimed**
    (`owner_id NULL`, `claim_rev 0`) — NOT `Growing` — because production claim
    eligibility (`core/Policy.scala:50`) admits `Intent.Claim` ONLY for a
    `Failed` conversation (a `Growing`/`Settled`/`Archived` conversation yields
    `IneligibleLifecycle` ⇒ `Reply.Blocked`, the live "claim outcome must be
    'claimed', got 'blocked'" defect). The corresponding root NODES mirror the
    `Failed` status so the sparse `Failed` read-predicate
    (`PgStore ReadPredicate.Failed`) stays row-accurate; eligibility itself is
    driven by the CONVERSATION status. Claim/release effects
    (`core/Decision.scala effect()`) mutate ONLY `owner_id`/`claim_rev` — never
    status — so a `Failed` claim target stays eligible across the whole
    claim/release/reclaim/release cycle. This mirrors the production synthetic
    seed (`core/SyntheticSeed.scala:42`: claim target = `Failed`);
  - one very wide tree: `n-scale-wide-root` + 30,009 direct runs;
  - one deep branch: `n-scale-deep-root` + a 40-deep chain;
  - 5 failed roots (conversation status `Failed`, unclaimed) each with 1 run —
    the sparse-predicate fixture. The claim targets are a DISTINCT id family
    (`conv-scale-claim-*` vs `conv-scale-failed-*`); exact targets never overlap
    (no target laundering between fixtures);
  - 8,742 dense roots × (1 root + 7 runs) = 69,936 nodes. EVERY root is its
    own conversation (the "many independent roots" requirement).
- **1,000,000 events** in `node_events`, distributed deterministically over
  the scale nodes by a set-based `generate_series` insert (no per-row client
  loop; seq is BIGSERIAL — assertions are on payload, never seq).
- **10x repeat:** a second phase adds 900,000 ADDITIONAL offscreen roots (each
  its own conversation, oldest births ⇒ far below the fixed viewport) for
  1,000,000 total nodes at the SAME viewport, then re-measures. The comparison
  (base vs 10x) gates that transmitted detail and retained buffers stay
  BOUNDED when the off-screen forest grows 10x.
- **Projection build (PERFORMANCE-CORRECTED; see §5):**
  - base phase (100k nodes): bounded-batch set-based SQL (`buildSqlProjectionScript
    phase=base`, 22 committed batches) — the installed runtime is a JRE (no
    `javac`), so there is no JVM `ProjectionOps.rebuild` launcher at all;
  - 10x phase (1M nodes): **EXTRA ROOTS ONLY** — the repeat load is ONE
    COMBINED statement per bounded batch (`buildRepeatScript`, 18 committed
    batches of 50,000 rows): `WITH ins_c AS (INSERT conversations ... RETURNING
    real ids/scope/hidden), ins_n AS (INSERT nodes ... SAME bounded range ...
    RETURNING real ...) INSERT INTO node_flat SELECT ... FROM ins_n n JOIN ins_c
    c ON the EXACT forest/workspace/conversation`. The derived flags
    (`hidden`/`chain_hidden`) reuse the TRUE RETURNING source columns — NO
    2×900k base-table re-read (no PK probes), NO separate projection pass. The
    repeat build performs **NO delete, NO DROP/ALTER, NO base rebuild**: the
    base 100k projection rows — INCLUDING the base phase's LIVE
    `latest_activity` changes from paced ingest — are preserved exactly. PLAIN
    INSERT (no conflict-handling clause): a duplicate FAILS LOUD (rolls the
    batch back), never silently skipped; `nodes.conversation_id` has NO FK
    (V2 schema), so the two data-modifying CTEs carry no ordering constraint.
  - planner statistics (`ANALYZE node_flat/conversations/membership_grants/
    nodes/node_events`) after each phase, exactly as after any bulk load.
    No index hints or planner settings anywhere.

## 3. Isolated PostgreSQL (opt-in scale profile of pg-lifecycle.sh)

- `tools/engine/pg-lifecycle.sh start --profile scale` (ADDITIVE; the default
  profile and every M1 caller are unchanged): `--memory 1g --cpus 1.0` (no swap
  option is ever added — no swap enlargement), `--rm` (asserted post-start via
  `HostConfig.AutoRemove`), a `darkforest.profile=scale` label, and a SAFE
  EPHEMERAL ISOLATED FRESH DOCKER ANONYMOUS VOLUME for PGDATA — no tmpfs, no
  arbitrary bind path, no named volume, no pre-existing persistent mount. Only
  `postgres:16-alpine`, never pulled. Loopback-only random port.
- **Measured guards BEFORE any creation (fail closed):** (1) the scale memory
  limit stays within the 3 GiB RAM budget and the host shows ≥ 1.5x memory
  headroom; (2) ≥ 16 GiB free on the Docker backing filesystem (headroom for
  the 1M-root phase: indexes + events + WAL) — insufficient space aborts
  BEFORE creation, so there is nothing to clean up.
- **Ownership / scoping:** the anonymous volume name AND the measured Docker
  backing directory are recorded in `pg.run` at start (from OUR container's
  inspect / the same measured probe ONLY — no shared inventory). **STOP relies
  EXCLUSIVELY on `--rm` auto-removal — there is NO standalone volume deletion,
  anywhere, ever:** exact run-ownership (all three labels: `darkforest.m1=1`,
  `darkforest.lifecycle=pg`, `darkforest.run=<exact run id>`) and the 64-hex
  volume name are verified from the SAME LIVE container's mount BEFORE
  stopping; a bounded check afterwards confirms the volume disappeared. A
  lingering volume fails loudly and is NEVER touched (the owner path is
  unverifiable — removing it could destroy someone else's data). Stale or
  mismatched tracked state is never silently removed or overwritten: stop and
  start both REJECT ambiguity (fail loudly, touch nothing). Startup failures
  (docker run failure, id-capture failure, AutoRemove violation, mount
  violation, ready timeout, port failure) are cleaned via the run-scoped label
  filter (`darkforest.run=<run-id>`) only.
- The runner NEVER uses `pg-lifecycle.sh status` as an exclusivity probe
  ("not running" can still mean RETAINED stale tracking). Instead the shared
  guard (`tools/engine/pg-guard.sh`, same API as `e2e/run`) refuses ANY
  pre-existing tracking after the lock AND immediately before launch, and
  teardown removes ONLY the run-owned, label-verified container via
  `stop_owned_run_once` (the lifecycle's own safety model).
- **Bounded disk-usage monitor (scale, WHOLE run):** the harness runs a
  bounded `df` monitor on the Docker backing filesystem (recorded in `pg.run`
  by the lifecycle) for the ENTIRE run — INCLUDING populating (seed +
  projection build) — at a bounded interval, with prompt abort: when free
  headroom drops below the 2 GiB floor, every checkpoint (each bulk script,
  each phase boundary, and the hold wait — checked every 500 ms) throws and
  the run fails closed with the measured numbers; it never silently truncates
  the fixture and never waits out a full hold on dead disk. Scoped strictly:
  only `df` on the recorded backing dir — NO inspection of other services, no
  inventories; the sampling timer is unref'd and every child is timeout-bound.
  Gate: `disk-headroom` (samples, min free ≥ floor, no abort, span recorded).
- **First disk sample gates ALL writes**: the monitor's immediate first sample
  is verified (`checkAborted`) BEFORE any populate write is created/submitted —
  an invalid or below-floor first sample fails immediately (no race needed).
  During writes, the abort guard races the SQL promise: on floor exhaustion or
  an invalid sample the write aborts PROMPTLY, gets a bounded settle window
  (2 s), and any abandoned write is RECORDED (`aborts.abandonedWrites`) — the
  run-owned fixture teardown (container removal) terminates the docker-exec
  psql client; no orphans beyond our own fixture; huge non-idempotent writes
  are NEVER retried (seed/projection `retries: 0`, analyze `retries: 1`).
- **Teardown safety**: NO bare `process.kill` on PIDs — cleanup uses the
  owned child's stop method only (`ServerProcess.stop()`: bounded SIGTERM →
  wait → SIGKILL on its OWN child); failures are recorded (fail closed),
  never ignored, and STOP is never repeated — teardown is ONE shared bounded
  promise, so no path (hold loop, hold-end settle, normal exit, crash) can
  ever repeat or overlap it. **In-flight callbacks settle at the hold end**:
  every subscribe/claim/retained callback still running when the hold ends is
  tracked, awaited with `allSettled`, and its OVERRUNS/ERRORS are recorded and
  gated explicitly (never laundered — an overrun fails the latency/in-flight
  gates; a thrown retained probe is counted, never swallowed). Normal
  socket/browser closes are awaited and gated (`teardown-clean`). Command ids
  are GLOBAL across phases (no id reuse can launder errors through server
  idempotency). Raw error text reaching console/evidence is sanitized at
  every sink — including the shared PgHarness stderr-carrying markers
  (`pg sql failed (rc=…):`, `pg script failed`, `barrier holder did not
  confirm:`) and raw Playwright error details (stacks stripped, stderr
  fragments dropped, length bounded).
- Synthetic credentials only (the lifecycle's); nothing is ever echoed.

## 4. Load model (docs/dark-forest-e2e.md "Performance checks")

- **20 healthy sockets TOTAL** — the gate verifies live server socket/sub
  counts throughout (`activeConnections`/`activeWindowSubs` via the safe
  metrics endpoint): 2 real active optimized WebGL2 Playwright contexts
  (SwiftShader software rendering only — the pinned Chromium; behavior/
  calibration, NOT hardware frame verification) + 1 warm-subscribe sampler +
  1 dedicated claim socket + 16 other authenticated raw sessions. A socket
  connection failure aborts the phase (never silently fewer clients).
  ONE deliberate **stalled reader** is IN ADDITION: it connects, watches, then
  stops ACKing/consuming; gate: the server disconnects it within the bounded
  stall window (close 1008 / `stalledDisconnects` ≥ 1), the disconnect is
  actually observed, healthy clients keep meeting their latency budgets
  through the disconnect (proved with samples around it), and no unbounded
  buffer growth occurs.
- **Frame handling + strict ACK contract (continuous observers):** every raw
  socket installs a continuous frame observer (the additive
  `RawWsClient.observeFrames` API) BEFORE its hello frame — setup frames
  (welcome / `m2.supported`) can never be missed by a one-shot waiter (the
  same race-free observer is used for the stalled reader's handshake). Each
  window-slot frame is delivered EXACTLY ONCE and ACKed IMMEDIATELY with the
  ACTUAL UTF-8 wire bytes, per the wire contract pinned by
  `tests/server-contract.test.mjs` against the server/wire sources:
  `m2.opened`/`m2.chunk` carry a **watermark** (NOT `through`) — the ACK's
  `through` is that watermark; `m2.patch` ACKs with its `through`;
  `m2.ready` is a CONTROL frame and is **NEVER ACKed** (never credited);
  `m2.historyPage` ACKs with `through = "0"`. The server matches strict FIFO
  on bytes + through + subId + generation — a wrong value is an ignored ACK
  (`ackMismatch`). **Current-generation ACKs are accounted per socket
  (`acksCurrent` — every one must match a live ledger entry); LATE ACKs for
  already-superseded previous generations (`acksSuperseded`, in-flight frames
  after an advanced-generation re-watch) are legitimate mismatches the
  server counts — the gate allows `ackMismatch <= supersededAckTotal` and
  nothing more** (pre-clock metrics snapshot anchors the server-side
  ACK-byte audit so setup ACKs are excluded).
  **Resets, stale/future generations,
  seq discontinuities, missing chunks, duplicates, bad counts, unexplained
  ignored ACKs and closures of healthy clients are ANOMALIES that fail the
  run** — there is no silent resync path (`catch(() => {})` laundering
  removed). The bounded
  pending queue's overflow is a hard measurement failure; lost setup frames,
  observer overflow/errors all fail the sockets gate.
- **Independent window equivalence (validation socket, both phases):** a
  dedicated socket runs the five window checks BEFORE the clock and is
  disconnected before it. The watch depth is the wire maximum (`WATCH_DEPTH =
  64`, WindowSpec.MaxDepth) so the deepest fixture row (40) is never
  maxDepth-filtered; the expected mask mirrors the ACTUAL production wire
  mask — the EXTENDED read bounds (before/after + the production overscan
  formula `max(0, min(32, floor((500 - (before+after+1))/2)))`) and the actual
  depth bound — and entity identity comes from the geometry ∪ overscan slots
  (contiguous, disjoint), with the LABELS part pairing every geometry chunk
  (same slots/ids; claims ride on labels/overscan — the geometry band strips
  them). The top-window expectation is computed INDEPENDENTLY from the
  overscan formula (never from the server's own row count).
- **Setup BEFORE the clock:** all 20 healthy sockets connect and complete
  their first window watch, both browsers mount, and in-flight setup work is
  awaited; a settle-then-snapshot PRE-CLOCK metrics monitor verifies live
  server counts at exactly 20 connections + ≥20 window subs and anchors the
  ACK-byte audit baseline. ONLY THEN does the hold clock start and the paced
  ingest begin — the full overlap (20 healthy mounted + window-subscribed +
  50/s ingest) is sustained for the whole hold in EACH phase, and every
  sampler records RAW timestamps (gates measure durations from those spans,
  never from a caller-supplied value).
- **Continuous browser motion — CAMERA-based proof:** both real browsers stay
  active; RAF is sampled CONTINUOUSLY while real gestures run throughout the
  hold (ctrl-wheel zoom in/out — a plain wheel is PAN — plus the zoom
  buttons). Movement is counted ONLY from samples where the app reports the
  ACTUAL readiness phase (`data-phase == "live"`) both before and after the
  gesture AND the EXPECTED camera attribute changed: zoom gestures must move
  `data-camera-scale`, pan gestures must move `data-camera-x`/`data-camera-y`/
  `data-world-top` (pan direction alternates so content-clamping cannot mask
  every pan). ACTIVE DOM row identities are recorded alongside. Retained-byte
  and node-COUNT signals are explicitly NOT movement proof (they can stay
  constant across a zoom). Zero zoom-movement or zero pan-movement fails the
  gate. SwiftShader output is NON-HARDWARE calibration evidence only, and the
  artifacts say so.
- **Synthetic ingest at 50 events/s** — NO real ingest path, no HTTP
  `/ingest`: deterministic SQL events committed at 50/s (10 events per 200 ms)
  through a PERSISTENT run-owned psql session under the lifecycle (one
  `docker exec`, not 3000x), running CONCURRENTLY for the whole hold in EACH
  phase. Each batch is ONE transaction with **NO per-batch temp-table DDL and
  NO full scans** (the previous `DROP/CREATE TEMP TABLE` per batch was pure
  catalog churn — first-live defect ~1.9 s/batch, ballooning a 120 s profile
  into a 1140 s “hold” at ~5.32 events/s):
  1. **head-first journal in ONE statement** (the documented A0.4 hook order,
     head row locked first): `WITH h AS (UPDATE forests SET head = head + 1 …
     RETURNING head) INSERT INTO journal … SELECT … FROM h JOIN conversations …`
     — the journal's `commit_head` IS that increment atomically, carrying the
     dense root's CONVERSATION id (never its node id) with the conversation's
     CURRENT `claim_rev`/owner;
  2. event append (`INSERT INTO node_events …`);
  3. **batch-bounded** activity refresh — driven ONLY by the batch's OWN
     events (a bounded `VALUES` list of `(node_id, source_time)` pairs
     INNER-joined to `node_flat` by PK, visible nodes only), a GENUINELY
     `WITH RECURSIVE` walk **UP** the ancestor chain from each event node
     (indexed PK parent lookups, bounded by tree height, VISIBLE ancestors
     only), then the EXACT `GREATEST(nf.latest_activity, agg.m)` update
     (correct for append-only monotone synthetic visits AND for any
     pre-existing higher value; never a blind overwrite). NO per-batch
     descendant walk (`desc_of`) and NO rejoin of the full `node_events`
     history — the remaining first-live ~1.9 s/batch root cause. Under the
     append-only invariant this equals the A0.4 `refreshEventActivity` result
     for the batch; correctness is enforced INDEPENDENTLY after the hold (see
     `ingest-activity-exact`), never by the ingest loop's own bookkeeping;
  4. `pg_notify('darkforest_journal', 'main')`; COMMIT.
  The `batch-done` marker is the FINAL line and ENDS IN A NEWLINE (the
  persistent stdin stays open; without it psql may never flush and the batch
  hangs). A scoped psql error/exit FAILS LOUDLY AND PROMPTLY (every pending
  marker rejects with the truncated stderr; no silent hangs). PACING: a batch
  is issued at every fixed slot k×200 ms from t=0 THROUGH the deadline, so the
  FINAL batch is issued AT the deadline and its REAL ACK lands at/after it —
  the hold is never weakened and the measured span is never fabricated; if
  ACKs run slower than the interval, elapsed slots are SKIPPED so the loop
  stays wall-clock-bounded at the deadline (the hold is never stretched by
  slow batches — the rate gate fails honestly instead). Errors/closures
  interrupt the hold promptly; the persistent session is stopped on EVERY path
  (no lost children). EXACT SQL deltas are validated after each hold:
  `journalInRange == headDelta`, activity rows `== batches`, other-op rows
  `== headDelta - batches`, load-event rows `== batches × 10`, measured rate
  inside the 45–55/s band — PLUS the INDEPENDENT post-hold projection-
  activity equivalence (`postHoldActivityCheckSql`, gate
  `ingest-activity-exact`): the expected `latest_activity` of every node in
  the TOUCHED dense families (batch b → root b % denseRoots) is recomputed
  from the SOURCE tables only (`nodes` + `node_events`; RUN = own-event max,
  ROOT = whole-family visible-subtree max) and compared with `node_flat` —
  ANY mismatch fails the gate; a row MISSING from `node_flat` is itself a
  mismatch (never a vacuous skip). Output is ONE bounded summary line
  `mismatchCount|checkedRowCount|sampleIds` (sample ≤ 5 ids): the checked-row
  count must EQUAL the exact expected coverage (touched families × (1 +
  denseRunsPerRoot)) — a vacuous/missing-rows pass is impossible; the ingest
  loop's own bookkeeping is never the expected side.
- **M1 test-session bucket** (20 burst / 20-per-60s per peer): the harness
  logs in at most once per synthetic actor (`ana`/`ben`/`rae`) and REUSES the
  scoped session across that actor's sockets — no identity mixing (every
  socket keeps its own actor's cookie), bucket never exhausted, server
  unchanged.
- **Real authenticated claim cycles:** claim → release → reclaim → FINAL
  release on the claim-target roots via M1 command frames over a dedicated
  progressive socket. Latency is measured by an IN-PAGE observer at the ACTUAL
  badge change in the OTHER real browser (observer armed BEFORE the command is
  sent; timestamp read host-side against the conservative earlier command
  timestamp — the commit itself is not directly observable). EACH cycle
  requires EXACTLY FOUR command outcomes — the FINAL release is sent BEFORE
  the effects queries so its rows are INCLUDED — with FOUR distinct command
  ids, STRICT outcomes per command (`claimed`/`released`/`claimed`/`released`;
  `'unchanged'` NEVER passes — a NoChange reply writes no journal row), and
  production-correct revisions (release ADVANCES the rev:
  R→R+1→R+2→R+3→R+4). Each cycle's DB effects are SQL-ATTRIBUTED: exactly
  four journal rows (claim/release/claim/release with the exact
  rev/owner sequence and `commit_head` on every row), four audit rows (exact
  outcome + rev_before/rev_after per command id), four receipt rows (exact
  outcome per command id) — keyed to THIS cycle's command ids and revision
  window, no cross-cycle mixing (command ids are global across phases, so
  base-vs-10x count deltas cannot launder errors).
- **Claim eligibility + actor/session evidence (regression defense):** the claim
  targets are seeded `Failed`+unclaimed so the cycle is eligible under
  `core/Policy.scala:50` (a `Growing` target is `IneligibleLifecycle` ⇒
  `Blocked` — the live defect). READ ONLY is ENFORCED IN THE SEEDED GRANTS:
  `rae` receives ONLY `'Read'` (NEVER `'Claim'`/`'Plant'`); `ana` (claimer) and
  `ben` (observer browser) keep Read+Claim+Plant. The claim cycle runs ONLY over
  the DEDICATED claim socket (never a reader socket); readers (incl. `rae`) stay
  READ ONLY (connect + watch only — they never send claim commands). ACTOR
  IDENTITY is enforced from the OBSERVED server `welcome` frame (the proof),
  never the hardcoded constructor value: the claim session's observed actor must
  equal the intended actor (fail closed on mismatch), and the observed actor
  DRIVES both the owner check (`claimCycleOnce expectedOwner`) and the visible
  badge check (the badge's `data-claim-owner` must equal the observed claim
  actor DURING the claim hold — exact visible Ana+rev, not just the revision).
  The observed claim actor + stable separate claim session
  (`claimActorObserved`, `claimSessionSubId`) and the per-socket observed actors
  (`m.sockets.observedActors` — distinct actor sessions) are recorded. A
  CLAIM-ELIGIBILITY LIVE PREFLIGHT (independent NAMED SQL checks — a SEPARATE
  function, not the validation suite) runs at BOTH phase boundaries BEFORE the
  claim cycles: exact target conversation/root state (Failed + unarchived +
  non-hidden), exact per-actor grants from the ACTUAL config actor IDs (`rae`
  READ ONLY; EVERY other configured actor — claimer `ana` + observer `ben` —
  holds Claim), and OWNER FREE (`owner_id IS NULL`) at the boundary — the
  revision is NOT constrained (after successful full cycles the phase-2 rev has
  ADVANCED, NOT necessarily 0). Any mismatch fails closed — the bounded
  `count|sample` summary is parsed STRICTLY (a bare integer ZERO count AND an
  EMPTY sample; parseInt junk like `0abc` is NEVER accepted). EVERY failed claim attempt's SANITIZED metadata is
  persisted (`m.claim.failedAttempts`: cycle, timestamp, kind, sanitized detail)
  — not just the last cycle — and its count is gated to ZERO (missing count
  evidence fails closed). Actor `ana` owns ALL correct outcomes with matched
  journal/receipt/audit attribution.
- **Client-side socket-close diagnosis (observation ONLY):** each load socket
  records BOUNDED, SANITIZED close evidence for UNEXPECTED closures (a close
  while NOT stopping — normal teardown closes are excluded) — EXACT close timing
  (a bounded `waitForClose` watcher settled on shutdown, not the 5 s poll), the
  protocol close CODE (a server close frame carries only a code; NO private
  server reason string is ever recorded — the reason field is a client-side
  protocol constant or null), the last-received-frame idle span, the socket
  IDENTITY (role / observedActor / subId) and counters at close — plus ONE
  first-failure server-metrics snapshot (bounded numeric subset; the
  first-failure callback fires ONLY for unexpected closures, so there is NO
  shutdown race). The initial live evidence recorded NO socket ids, so "all 16
  closures were idle" remained a HYPOTHESIS — this per-socket evidence is what
  confirms/refutes it next run. The 16 measured closures are a FACT; the idle
  cause is C's domain (Ember idle handling / stall semantics / read amplification)
  and is NOT asserted here. The harness NEVER masks a closure: no client
  reconnects, no dummy/keep-alive traffic, no silent resync — a closure stays a
  failure.
- Healthy load stays up for the full ten minutes of each phase; the stalled
  reader is injected mid-phase; claim cycles repeat throughout.

## 5. Projection build — bounded-batch SQL, BOTH phases (JRE-only; performance-corrected)

The installed Java 21 runtime is a JRE (NO `javac`), so there is NO JVM
launcher and NO in-JVM `ProjectionOps.rebuild` (which would also load the
entire forest model into the heap — an OOM risk at 1M nodes). Instead, BOTH
phases build the projection with the bounded-batch set-based SQL builder
(`harness/seed.mjs buildSqlProjectionScript`):

- **base phase:** 22 committed batches (claim/wide/deep/failed families +
  dense roots in 500-root chunks), level-iterative rank/path/path_ids
  computation and hidden-aware `vdc`/`latest_activity` aggregates mirroring
  the PUBLISHED `ProjectionOps.computeAll` semantics exactly. **PERFORMANCE
  FIX:** the per-node event maxima are materialized **ONCE per batch**
  (`df_scale_ev`, one indexed join over `node_events`) and every level's
  aggregate reuses that temp table — the previous script recomputed the SAME
  `max(source_time)` scan over the 1M seeded events at EVERY level (41× for
  the deep-chain batch alone; the first-live base setup measured ~660 s).
  Parent/child staging uses the indexed `nodes`/`parent_id` lookups
  (`idx_nodes_children`); there are no full-forest scans.
- **repeat phase (10x):** **EXTRA ROOTS ONLY** — ONE COMBINED statement per
  bounded batch (18 batches × 50,000 rows): `INSERT … RETURNING` CTEs seed the
  extra conversations + nodes AND project each childless, eventless root's
  COMPLETE depth-0 `node_flat` row in ONE transaction, deriving the flags from
  the TRUE inserted source columns (no base-table re-read). **NO delete, NO
  DROP/ALTER, NO base rebuild:** the base 100k projection rows (including the
  base phase's live ingest activity) are preserved; no row is ever
  blanket-deleted or updated; a duplicate id FAILS LOUD (plain INSERT).

The result is NOT trusted: it is compared against INDEPENDENT expected
order/aggregates — source-table spot checks (deep chain depth/path, wide-root
vdc, first-child rank/path, root sort key, extra-root shape) PLUS the
independent **grants / V5-visibility validation** (§7 `seed-validation`) and
the five-window server equivalence comparison (§4/§7) — and ANY mismatch is
a hard failure. Credentials never travel through this path (psql runs under
the lifecycle); nothing is logged on success.

## 6. Measurements (run-specific; no fake values, fail closed on missing)

Recorded under `target/verification/<run-id>/` (sanitized: numbers, ids of
synthetic fixture rows, EXPLAIN text, timings — never cookies, headers, env
values or event bodies):

- `measurements.json` — per phase: seed counts (validated against CONFIG
  constants, not phase-supplied values), RAW telemetry spans (ingest batch
  span, metrics poll span, resource sample span), the five-window equivalence
  results, ingest rate/head/journal deltas, subscribe p95 (warm subscribe →
  first usable window), claim commit→visible-badge samples + p95, per-
  generation TOTAL geometry-band wire bytes vs ALL transmitted detail bytes,
  server `peakQueuedBytes`, browser retained bytes (probe
  `data-retained-bytes`), live connection/sub counts (min/max/end), metrics
  integrity (invalid-sample count, ignored-ACK and reset deltas, pool-wait /
  drop / reset / byte counters), peak + steady CPU/memory scoped to the
  run-owned server pid and PG container (plus browser process), continuous
  software-RAF intervals + gesture/movement evidence, renderer string,
  loopback RTT, `EXPLAIN (ANALYZE, BUFFERS)` text for the production-shaped
  statements (top/startPage, deep + dense dual keyset seeks with the actual
  anchor structural keys, aggregate-band root-level start — all carrying the
  live ancestry-visibility subplan and the row-value keyset comparisons),
  journal-contention and claim-lock sampling, the run-level bounded disk-monitor
  summary (samples, min/max free, abort state, span), and the base-vs-10x
  bounded-buffer comparison. In-hold measurement ticks (subscribe 15 s,
  retained 10 s, claim cycles) are scheduled STRICTLY INSIDE the hold window:
  the first tick fires at HALF the interval (phase shift), then every interval
  while the tick start is strictly before the half-open hold end — plain
  `setInterval` would fire its LAST tick EXACTLY at the hold end for
  intervals dividing the hold evenly (15 s/10 s over 600 s), a timing
  boundary artifact where observations start at the END instead of INSIDE.
  Holds and cadences are UNCHANGED; every started observation is retained;
  ATTEMPTED overlaps (a tick firing while a previous callback is still in
  flight) are RECORDED as error/overrun counts (never silently lost), and
  every in-flight callback is tracked by its ACTUAL promise so the hold-end
  settle genuinely awaits it.
- `gates.json` + `junit.xml` — every gate below, pass/fail with the measured
  value; a MISSING measurement is a gate FAILURE (never a skip). On the CRASH
  path the evidence is NOT an empty skeleton: each phase's gates are evaluated
  and retained AS THE PHASE COMPLETES, so an incomplete run still reports the
  COMPLETED phases' REAL gates plus the crash gate for the phase that was
  running — and `junit.xml` is emitted from the SAME report (fail closed:
  `gatesOk` stays false; nothing is laundered).
- `meta.json` — commit, seed, pinned versions, profile, acceptance flag.
- `explains/*.txt`, `sql-evidence.json` — query plans and independent SQL
  results (synthetic fixture only).
- `progress.json` — **sanitized progress metadata, written EARLY and rewritten
  at every stage boundary, on crash AND on watchdog timeout** (the first live
  attempt was killed with NO persisted evidence): stage names + durations —
  each stage's span is its OWN measured time (the stage marker opens the
  stage BEFORE its operation, never after),
  phase results (running/completed/failed — the running entry is persisted
  BEFORE the phase runs, so early evidence survives later failures);
  **an invalid seed FAILS BEFORE the expensive hold** (throw, never continue),
  and the BOTH-holds admission preflight runs before the first hold;
  **MEASURED spans and numeric counts per phase** (clock/ingest/metrics/
  resource spans, ingest batches/events/rate, subscribe samples, claim cycles,
  activity-equivalence counts — all from real telemetry, never the configured
  requested duration alone), deadline constants and a sanitized numeric
  failure record ONLY — never raw stderr, env values, PG state, headers,
  URL/session/user data, event bodies or secrets (raw stderr fragments are
  stripped; credential material is redacted; the file is replaced atomically
  so a kill can never tear it). NO raw error stack/string reaches ANY console
  log or artifact: every sink goes through the sanitized short form.

## 7. Gates (fail closed; no retry laundering)

| gate | budget (docs/dark-forest-e2e.md) |
|---|---|
| `phase-present` | every phase produced measurements; a crashed/shortened phase fails |
| `seed-nodes` / `seed-conversations` / `seed-events` | exact node/conversation counts; **TOTAL** scale-id events (seed 1M + paced-load additions) — the base phase requires EXACTLY 1M total AND zero load additions, both phases require the **seed-payload count to be EXACTLY 1,000,000** and ZERO unexpected payloads; independent SQL validation required |
| `seed-projection` | node_flat rows == source rows |
| `seed-validation` | HARD fail-closed: `sqlValidationOk === true` AND **every** independent spot check ok (deep depth/path, wide vdc, child rank/sort key, root sort key; **+ extra-root shape on 10x** — 5 base / 6 repeat) AND the independent **true-DFS / grants / V5-visibility validation** — **NAMED-check presence, not merely a count**: EVERY required id (`true-dfs-deep-chain`, `true-dfs-branching`, `grants-read-eligible`, `visibility-flags`, `chain-hidden-recursive` — one shared constant `REQUIRED_VALIDATION_CHECK_IDS`) present AND zero-mismatch. Source-table true-DFS recursion (deep chain full shape + branching families with sibling window), **grants** (every scale row readable by EVERY config actor on its own workspace, `'Read'`), **visibility flags** (`node_flat.hidden` == source truth) and the **V5 chain-visibility** recursive source walk (`chain_hidden` derived from CURRENT visibility). Every check returns ONE bounded `count|sample` summary line (sample ≤ 5 ids — never a massive row dump); the chain walk emits the **CHILD id** at each recursive step (never the parent — that repeats the walk forever), includes the **current child's resolved hidden at every level** (V5 resolvedHidden semantics — aggregated with **`bool_or`**, the correct boolean OR since PostgreSQL has NO `max(boolean)`; the conversations join is **folded into the MATERIALIZED `base_src` exactly once** — the forest-scoped resolved flag and the exact-identity `scope_ok` flag are computed per base row there, so the anchor/step read flags **solely from the materialized subset** and never re-scan the 908,752-row repeat-phase conversations table per depth; scope-invalid — wrong forest, wrong workspace, or missing conversation — is an explicit independent mismatch class reading the folded `scope_ok`), is **depth-guarded** (bounded visits / cycle safety), **isolates the 900k extra leaf roots from the recursion** (flat set-based check — coverage unchanged, no repeated 1M-row scans) and enforces REAL coverage over walked ∪ isolated leaves: missing visits, duplicate visits and projection rows absent from `node_flat` are all mismatch classes (no vacuous pass). Counts alone can pass a BAD projection, so this gate requires the full validation. Missing/malformed evidence fails (never a skip) |
| `sql-validation` | FIVE independent window checks per phase (top / wide-clipped / deep / anchored-before-after / badges): canonical slot order over geometry ∪ overscan slots with NO missing or extra rows, true production window order matching the ACTUAL wire mask — the window is FOREST-WIDE keyset order (`root_sort_key, root_id, path`; `PgStore.regularWindow` — NOT root-scoped; verified live: a deep anchor's window spans neighbouring families) with EXTENDED bounds = before/after + the production overscan formula and depth bound = the actual watch depth; labels overlay pairing per geometry chunk; wire badge (LABELS/OVERSCAN bands) == DB-authorized claim STATE (conversation rows are roots and ALWAYS carry the claim-state badge — an unclaimed root wires `{owner:null, claimRev:<ACTUAL DB rev>}` — a released/unowned root KEEPS its ADVANCED revision after claim cycles (e.g. "4": claim 0→1, release 1→2, reclaim 2→3, final release 3→4), so `checkBadges` compares the ACTUAL SQL `claim_rev`, NOT a hardcoded "0" (the old rev-0 expectation was a 10x-phase FALSE POSITIVE once the base claim cycles had advanced the target revs; badge presence alone is NOT "claimed"); ALL must pass, in BOTH phases |
| `subscribe-p95` | warm subscribe → first usable window ≤ **500 ms** (p95 over real samples, min count scaled to hold time); **ZERO invalid/timeout samples** — invalid samples are retained and fail the gate explicitly (never laundered through a `.filter`); the RAW latency array is rejected on any non-finite/negative entry EVEN IF filtered away upstream, the full retained series is checked sample-by-sample, `invalidSamples === 0` is REQUIRED EXPLICITLY (missing evidence fails), and hold-end **overruns / ATTEMPTED overlap attempts / in-flight callbacks must all be ZERO** (recorded, never laundered; missing overlap evidence fails) |
| `commit-badge-p95` | claim commit → ACTUAL badge change observed in the other browser ≤ **250 ms** (p95, conservative SEND-to-visible bound, in-page observer); **ZERO invalid/negative badge samples** (retained, gated explicitly) AND **explicit `invalidSamples === 0`** (missing evidence fails); claim cycles still in flight at the hold end AND **attempted tick overlaps** fail (recorded, never laundered). Reported as a conservative upper bound — commit start is unavailable in-browser; budgets are NOT lowered |
| `claim-db-effects` | every cycle's audit/journal/receipt effects SQL-ATTRIBUTED and present; **ZERO failed claim attempts** — every failed attempt's sanitized metadata is persisted (`m.claim.failedAttempts`) and its count gated to ZERO (missing count evidence fails closed, never a zero-that-passes) |
| `geometry-total` | TOTAL geometry-band raw wire bytes PER GENERATION ≤ **256 KiB** (not an arbitrary part); a missing geometry band is itself a failure; **ZERO invalid/negative byte samples** (gated explicitly) |
| `window-detail` | transmitted DETAIL (all bytes per window) within the absolute sanity bound; growth gated across the repeat; **ZERO invalid/negative byte samples** (gated explicitly) |
| `outstanding` | server peak queued/unacked ≤ **1 MiB** (metrics must have real samples) |
| `retained` | browser retained scene cache ≤ **32 MiB**, sampled throughout the hold (min sample count scaled to hold time); **ZERO invalid probes** — null/negative/non-finite retained samples are counted, never laundered to 0 (every probe result is recorded; a both-null probe is an invalid sample, never silently dropped); **THROWN probes are counted** (`probeErrors === 0` required — never silently swallowed), **attempted probe overlaps fail** (recorded, never silently lost) and probes in flight at the hold end fail (recorded, never laundered) |
| `teardown-clean` | all NORMAL socket/browser closes are awaited and their failures **recorded** (`m.teardown.closeFailures`); any failure — or missing teardown evidence — fails closed. Never ignored, never repeated |
| `sockets` | 16 raw + 2 browsers + warm + claim == 20 healthy; ZERO protocol anomalies (reset / stale / future / seq-gap / duplicate / patch-gap / bad-total / anchor-loss / unexpected-closure / malformed — a closure counts ONCE per socket, never per poll iteration); no lost setup frames; observer overflow/errors are failures |
| `live-counts` | live server `activeConnections` ≥ 20 in EVERY valid sample (stalled reader adds ≤ 1 transiently, ≤ 21 max) and exactly 20 at phase end; `activeWindowSubs` ≥ 20 throughout |
| `stalled-reader` | disconnected within the bounded stall window; counter ≥ 1; disconnect actually observed; healthy budgets hold through it |
| `ingest-rate` | measured 45–55 events/s |
| `ingest-atomic` | `journalInRange == headDelta`; activity rows == batches; other-op rows == headDelta − batches |
| `ingest-events-exact` | SQL load-event delta == batches × batch size == **the harness's own event counter** (`ing.events`) — a divergent harness count can never pass on the SQL delta alone |
| `ingest-activity-exact` | INDEPENDENT post-hold projection-activity equivalence: source-table (`nodes`+`node_events`) recomputation of `latest_activity` over the touched dense families equals `node_flat` with ZERO mismatches (RUN = own-event max, ROOT = family max); **families == min(batches, denseRoots)** exactly (a wrong family count fails — never a narrower check) AND **exact checked-row coverage** (checked == families × (1 + denseRunsPerRoot) — a vacuous/missing-rows pass is impossible); missing evidence fails |
| `metrics-integrity` | zero invalid metrics samples (every sample carries all 24 published numeric fields finite and non-negative); `ackMismatch` ≤ the harness's own late superseded-ACK count (current-generation ACKs all match; resets of ANY reason == 0 for healthy clients); pool-wait / drop / reset / byte counters present |
| `server-ack-recorded` | metrics `ackBytes` delta ≥ the harness ACK-byte sum (the global counter also carries the two real browsers' ACKs; the STRICT check is the full sum recorded + zero `ackMismatch` — strict FIFO matched every ACK) |
| `resource-samples` | real scoped samples throughout (own-JVM RSS/CPU via the direct child pid, PG container, browser process) with positive peaks |
| `resource-cpu-calibrated` | CLK_TCK calibration recorded as a **positive integer** (the bounded `getconf CLK_TCK` jiffies→seconds divisor); valid `pageSizeKb` (the statm pages→KiB unit — **no bytes-vs-KiB numeric fallback**: a missing page size leaves RSS samples ABSENT); exact `cpuUnits` string; `serverCpuPeakPct` AND `serverCpuSteadyPct` finite and ≥ 0 where **100% = ONE logical CPU** (Docker convention — NOT the old invalid `raw-jiffies×100/2` figure that read e.g. 2830%); >0 CPU samples |
| `disk-headroom` | run-level bounded disk monitor: ≥ scaled min valid samples across the WHOLE run (including populating), min free ≥ the 2 GiB floor, NO prompt abort, span recorded, **ZERO invalid samples** (a failed df sample is an unmeasured window — fail closed, never an tolerated exception); missing/empty disk evidence fails (never a skip) |
| `contention-sampled` | real DB/claim-lock contention samples (not best-effort empty) |
| `hold-duration` | measured from RAW telemetry spans (ingest batch span ≥ required hold; poller spans within their sampling-interval tolerance) — caller-supplied durations are NEVER trusted; shortened runs fail |
| `evidence-honest` | software RAF MEASURED (intervals > 0); REAL ctrl-wheel zoom movement AND pan movement demonstrated via CAMERA attributes at stable actual readiness (`data-phase == "live"` samples); **RAW timing completeness: the complete comparable interval series plus omission accounting that must AGREE with it** (every consecutive delta is an interval or a recorded omission; a failed read-out or invalid raw frame fails explicitly — nothing silently dropped); renderer recorded, WebGL2, SwiftShader named; hardware frame budget explicitly NOT verified and marked as such; RTT measured |
| `repeat-*` | at 10x offscreen nodes, same viewport: bytes-per-window / retained / outstanding ≤ base × 1.25 AND within the absolute budgets; `repeat-10x-actual` requires a TRUE 10x count (not ≥9x) |
| `event-growth-exact` | repeat TOTAL scale-id events == base TOTAL (exactly 1,000,000 seed, validated before any ingest) + base MEASURED ingest events — the repeat adds NODES only, never events; the seed-payload count is EXACTLY 1,000,000 in BOTH phases; growth off by one fails |
| acceptance separation | acceptance is DERIVED from the profile name (only `full` is accepted; `quick` is a NON-ACCEPTANCE diagnostic that can NEVER be accepted; an unknown profile fails closed); phases must be exactly the ordered pair [base, 10x] |

MISSING, empty, NaN, null or invalid measurements fail their gates (never a
skip, never a zero-that-passes). SwiftShader frames are recorded as
CALIBRATION ONLY; the gate set never claims a hardware frame budget was
verified, and no measurement is ever downgraded or faked to pass.

## 8. Self-tests (runnable WITHOUT build/PG — only under a separate grant)

`tools/scale/tests/*.test.mjs` are pure-logic tests (`node --test`, pinned
Node v24.22.3) over the deterministic parts — TEN files (the counts below
are from the last AUTHORIZED run; this round added/changed tests and they are
NOT yet executed — the next authorized selftest reports the fresh counts):

- `config.test.mjs` — fixture composition, budgets, profiles, metric-field
  list, protocol mirror constants (WATCH_DEPTH covers the deepest fixture row),
  bounded disk-monitor configuration;
- `deadline.test.mjs` — the overall foreground deadline: budget constants
  (watchdog < 1650 s, ~150 s cleanup reserve, 1800 s hard kill), MONOTONIC
  remaining-budget computation under wall-clock jumps, fail-closed
  `check`/`checkHoldStart` (a hold that cannot COMPLETE is never started; the
  hold is never cut to fit), watchdog timer delay, invalid-input rejection;
- `run-contract.test.mjs` — PURE source pins for the run script and the
  harness error sinks: the overall clock starts BEFORE the flock wait (total
  duration incl. lock acquisition is bounded) with a fail-closed re-check;
  the SHARED guard API exactly (absolute ROOT + LIFECYCLE before sourcing;
  `refuse_prior_pg_tracking` after the lock AND before launch — exactly two
  calls; the `status` verb never used as an exclusivity probe;
  `record_owned_run scale` only after a successful start; `PG_CID` from the
  guard-verified `PG_OWNED_ID`; `stop_owned_run_once` on trap + signals +
  main flow with D's INT→130/TERM→143 signal contract preserved; NO own
  replacement-prone stop helper, no PG_STARTED_BY_US/PG_STOP_TRIED remnants);
  the node backstop at deadline + 60 s with -k 20; the post-build hold
  preflight (both holds + post reserve) before startup; bounded prerequisites;
  main.mjs NEVER dumps raw stacks/strings (every console sink goes through
  the sanitized short form, incl. the PgHarness stderr-carrying markers),
  progress phases carry MEASURED spans/numeric counts with the running entry
  persisted first, stage labels open each stage BEFORE its operation, an
  invalid seed FAILS before the expensive hold, the both-holds admission
  preflight exists, and the teardown is one shared promise (never repeated)
  with in-flight callback settling at the hold end.
- `seed.test.mjs` — seed/SQL generation (bigint event-time cast: `g.n::bigint
  * 7919` — int4 overflows near event #271k; projection DELETE scoped to the
  scale family so the server's M1 production rows survive), bounded-batch
  projection batch counts (base 22 / **repeat 18 COMBINED batches — extra
  roots ONLY**), event maxima materialized ONCE per batch (22 materializations
  / 22 event scans in the base script; no per-level `ev` CTE), repeat build is
  ONE combined statement per batch (seed + project via `INSERT … RETURNING`
  CTEs) performing NO delete / no DROP / no ALTER / no base rebuild (preserved
  base rows and live changes can never be clobbered; plain INSERT — a
  duplicate fails loud), extra-root complete depth-0 projection
  shape, anchored-window DFS SQL (EXTENDED mask + depth filter + validated
  inputs), badge SQL, bounded TRUE-DFS validation (source-table recursion +
  sibling window; **REGRESSION pins: the deep-chain recursive term emits the
  CHILD id — never the parent — and every recursion is depth-guarded; every
  check returns the bounded `count|sample` summary**), grants/V5-visibility
  validation checks (**REGRESSION pins: the chain walk emits the CHILD id,
  includes the current child's conversation hidden at every level, is
  depth-guarded and enforces missing/duplicate/absent-row coverage; grants
  actors come from config**), the scale-event summary SQL (total seed+load
  counts, exact 1M seed payload, zero unexpected payloads), post-hold
  activity-equivalence SQL (touched-family bound, RUN/ROOT expectations,
  **missing rows are mismatches, `mismatch|checked|sample` summary output**,
  invalid-input rejection), determinism, no injection surface;
- `load.test.mjs` — the atomic batch SQL as TEXT (ONE head increment; head
  increment + journal INSERT in ONE `WITH h AS (UPDATE … RETURNING) INSERT …
  SELECT … FROM h` statement, head locked FIRST; **NO temp-table DDL anywhere**;
  **batch-bounded refresh** — the walk is driven ONLY by the batch's own
  bounded `VALUES` input (INNER indexed join, visible nodes only), genuinely
  RECURSIVE UP the ancestor chain (visible ancestors only), EXACT `GREATEST`,
  NO `desc_of` descendant walk and NO `node_events` history rejoin — the
  remaining ~1.9 s/batch root cause; events appended before the refresh in the
  SAME transaction; conversation-id journal row with current claim_rev/owner;
  newline-terminated final marker), claim-cycle contract pins (four outcomes
  incl. the FINAL release before the effects queries, exact-4 windows, no
  `'unchanged'` pass), paced-slot loop pins (batches from t=0 through the
  deadline, prompt abort, measured span);
- `budgets.test.mjs` — gate evaluation INCLUDING negative cases: missing
  phase/profile, empty measurements, zero/negative/NaN/malformed values,
  mixed invalid samples, wrong counts vs CONFIG (phase-provided expectations
  ignored), journal/head mismatch, shortened runs measured from RAW telemetry,
  silently fewer clients, every anomaly class, unexplained ignored ACKs (late
  superseded ACKs tolerated up to the accounted count)/resets, live-count
  violations, missing resource/metrics-counter samples, geometry/detail
  overflow, unproven stall, missing ack/contention samples, dishonest or
  non-WebGL renderer, zero camera movement, unknown profile, unordered phases,
  non-exact event growth, non-true-10x, disk-headroom (missing evidence /
  prompt abort / below floor / too few samples / zero span), seed-validation
  (bad sqlValidationOk / failed / missing / short spot checks / **missing or
  short true-DFS/grants/visibility evidence, any mismatch row, malformed
  mismatch counts, missing/mismatched seed-payload event count, nonzero base
  load additions, unexpected payloads**), **ingest-activity-exact (missing
  equivalence evidence / any mismatch row / malformed counts / zero checked
  families / missing or short checked-row coverage / coverage not scaling with
  families)**, invalid or
  negative badge/geometry/detail/retained/subscribe samples (never filtered),
  teardown-close failures and missing teardown evidence);
- `windowcheck.test.mjs` — canonical slot order over geometry ∪ overscan,
  labels-overlay pairing per geometry chunk (no duplication; claims only on
  labels/overscan), the production overscan formula, empty-frames-never-pass
  (the vacuous `.every` bug), seq gaps/duplicates, slot holes, geometry-band
  claim violations, badge equivalence, aggregate fail-closed;
- `server-contract.test.mjs` — pins the harness against the ACTUAL server /
  wire / core / postgres / lifecycle sources (read-only): every polled metric
  field exists in `M2Metrics.snapshotJson` (numeric ABI) and the lists match
  EXACTLY; opened/chunk carry `watermark` (not `through`), patch carries
  `through`, ready is a control frame, strict-FIFO EXACT matching (through AND
  bytes — C's ACK-ledger fix; history rides through 0; foreign/superseded
  slots release nothing; matched bytes counted ONLY on match), ready never
  credited, stall disconnect, browser per-frame ACK drains, workspace/grant
  revalidation on the ACTUAL current scope, gauge acquire/release semantics;
  the overscan formula mirror, the server bounds (ScreenRows /
  MaxNodesPerPart / MaxWindowReadRows / MaxOverscanRows / WindowSpec.MaxDepth),
  the snapshot band interleaving (geometry ↔ labels, overscan after, disjoint
  slots, geometry claims stripped), and the production keyset (row-value
  comparisons, live ancestry-visibility subplan, grant check, Root-mirror
  LEFT JOIN, depth bounds); lifecycle source invariants: NO standalone volume
  deletion anywhere (--rm auto-removal is the only path), exact run-ownership
  verification (all three labels) on stop AND start, 64-hex live-mount volume
  confirmation, scale-only BACKING recording, unchanged default tmpfs line;
- `sample-evidence.test.mjs` — EXPLAIN shapes (production eligibility +
  row-value keyset + extended limits), metrics-snapshot validation,
  sanitization, evidence serialization, **the atomic sanitized `progress.json`
  writer and `sanitizeProgressFailure` (raw stderr stripped, credential
  material redacted, bounded single-line summary)**, the bounded disk monitor
  (pure `df` parsing, headroom verdict, prompt-abort checkpoint, honest
  summary, `raceAbort` guard contract) and pure RAF `intervalStats` evidence;
- `lifecycle.test.mjs` — BEHAVIORAL tests of the PG lifecycle (real functions
  extracted from `tools/engine/pg-lifecycle.sh` run against a MOCK docker):
  `container_label` (cid,key) contract, exact three-label ownership
  verification (9 mismatch classes reject), bounded disappearance helpers,
  and `cmd_stop` (success only on verified removal; failed removal / lingering
  container / foreign labels / lingering volume / unconfirmable ownership all
  fail closed, keep tracking, never delete volumes).
- `frameCorrelation.test.mjs` — PURE, fake-only tests for
  `harness/frameCorrelation.mjs` (passive `m2.patch` PER-CYCLE correlator):
  a CLAIM matches the DEDICATED `op:"claim"` op OR an upsert node-claim
  (`op:"upsert", node:{claim:{owner,claimRev}}`) — when both are in the SAME
  patch the dedicated op is PREFERRED (exact nodeId / owner — a release owner
  is EXPLICITLY `null`, NEVER defaulted from `undefined` — / `claimRev`
  decimal string); matches keyed by (action, cycle) so a prior/late action's
  match is NEVER reused; unrelated traffic is counted SEPARATELY (not a miss);
  bounded field extraction (the raw frame payload is NEVER returned); explicit
  per-action miss reasons (not-armed / malformed-or-non-patch-frame /
  timeout-no-matching-frame); host-event clock labelled DISTINCT from page-DOM
  latency (never substituted); and a defensive `attachPatchCorrelationToContext`
  (null/malformed ws is a no-op). Injected EventEmitter fake — no Playwright,
  no real e2e helpers.
- `attemptStage.test.mjs` — PURE, fake-only tests for `harness/attemptStage.mjs`
  (per-attempt stage tracking): mutable in-place stage mutation (`setStage`),
  the SYNCHRONOUS decoupled cutoff snapshot (`copyPendingStages` copies
  pending-only stages into NEW objects — the snapshot is NEVER overwritten),
  the SEPARATE eventual success/failed record (`recordFinal` / `finalRecord`),
  bounded views, invalid-input handling. NO Promise restructuring.

`./verify scale --selftest` runs all fifteen without touching docker/build/PG.

## 8b. M2-INVALIDATION-1D instrumentation (patch-gap breakdown, routing metrics, cadence, ACK strictness)

Authoring-only round (`M2-INVALIDATION-1D-20261223-1212`, STATIC isolated mirror
`target/verification/m2-F-instrument-1201/`). ADDITIVE: NO existing measurement
key, threshold, cadence, hold, deadline, overlap/invalid/teardown gate was
changed; every addition is a NEW key/gate that fails closed.

### Per-(role/sub/generation) patch-gap breakdown (REPAIR)

The aggregate `patchGap` counter ALONE could not be reconstructed per
role/sub/generation (only the first-five bounded facts + the aggregate were
visible — the original 356-gap sum was irrecoverable per role). The m2.patch
handler now ALSO maintains a per-generation breakdown:

- `freshPatchGapEntry(genNum)` / `applyPatchBreakdown(entry, d)` (PURE,
  exported, `harness/load.mjs`) are the SOLE logic the m2.patch handler uses
  (single source of truth; deterministic-replay tested). Each entry records:
  `patches`, `baseBehind` (base < expectedBase — stale DB), `baseAhead`
  (base > expectedBase), `nextNotBasePlus1` (next !== base + 1),
  `throughDecrease` (through regressed), `totalPatchGap` (== the sum of the
  four), + FIRST/LAST counter summaries.
- The THREE gap conditions remain INDEPENDENT increments (a frame violating
  several counts several times — NO laundering, NO merged counter); the bounded
  first-five FACTS are UNCHANGED (the cap bounds FACTS, never counters).
- EVERY generation with patch activity is retained up to
  `MAX_PATCH_GAP_GENERATIONS = 256` (derived from the hold profile: a bounded
  number of re-watch generations per hold). Overflow is an EXPLICIT signal
  (`patchGapOverflow`), never silent / never unbounded.
- `m.sockets.patchGapByGeneration` (per role + subId labelled) +
  `m.sockets.patchGapOverflow` expose the breakdown; gate
  `patch-gap-generation-bound` FAILS CLOSED on overflow OR a missing
  measurement.

### Strict browser ACK parser (`m2.applied`)

`harness/wsTelemetry.mjs parseM2Applied` now validates `subId` by TYPE + BOUND
(not mere presence): a non-empty STRING of length ≤ `MaxSubId` (64) with NO
control characters (< 0x20 or == 0x7f), mirroring the server's
`bounded(fields, "subId", 64)`. `bytes` respects the BOUNDED Int range
(`WireCodec.intField`: an integer ≥ 0 AND ≤ `Int.MaxValue` 2147483647), not
merely "a safe integer". The raw payload is never returned or logged.

### Routing metrics (C's `/dark-forest/m2-routing-metrics`)

`harness/routingMetrics.mjs` (PURE) consumes C's FIXED synthetic loopback
endpoint via its stable INTERFACE (the class-path may be pending). The EXACT
counter set: `routingDecisions`, `routingSkips`, `routingRefreshes`,
`windowReadsAvoided`, `journalProofQueries`, `windowReads`, `forcedRefreshes`,
`readWaitCount`, `readWaitNanos`, `windowReadNanos`.

- START/END snapshots are taken at each hold boundary; `m.routing` reports the
  per-counter DELTA + guards for missing / invalid / regressing / inconsistent
  counters. Invariants (LOGICAL): `routingDecisions == routingSkips +
  routingRefreshes` and `windowReadsAvoided == routingSkips`.
- `windowReadsAvoided == routingSkips` counts LOGICALLY SUPPRESSED refresh
  calls — it is NOT a claim of PHYSICAL DB-read savings (singleflight may
  coalesce physical reads). NO hardware promises are made.
- Gate `routing-metrics`: FAILS CLOSED on EVERY defect — a missing measurement,
  an UNAVAILABLE/absent endpoint snapshot, an invalid snapshot (not EXACTLY the
  ten OWN keys, each a numeric safe-non-negative via `strictRoutingSnapshot`), a
  regressed counter, an invariant violation, or ZERO routing decisions. The
  delta is RECOMPUTED IN THE GATE from the two strict snapshots (a pre-baked
  `m.routing.delta` is never trusted). There is NO endpoint-pending pass: until
  C's `/dark-forest/m2-routing-metrics` lands the gate FAILS — a pending
  endpoint is a real gap, never laundered into a pass.
- Gate `patch-gap-generation-bound` ALSO requires the per-(role/subId/
  generation) breakdown reason totals to RECONCILE with the INDEPENDENT
  `patchGap` anomaly counter (`m.sockets.patchGapReconciliation.matches`); a
  mismatch (laundering) or any overflow FAILS. The breakdown sums are
  recomputed from the per-generation entries, never taken on trust.

### Claim-cycle cadence (scheduled vs actual)

`startHoldTicker` now passes each tick's SCHEDULED time to its callback (the
cadence itself — first tick at half interval, then every interval, half-open —
is UNCHANGED). `claimTick` records `claimCycleTiming` (`{cycle,
scheduledAt, actualAt, driftMs}` per cycle — `actualAt` is the ACTUAL start,
keyed by the cycle id). The PENDING-at-cutoff count is
`m.claim.inFlightAtHoldEnd`; the post-hold `allSettled` is the EVENTUAL
SETTLEMENT of those cycles (`m.attribution.inFlightCutoffAndSettlement`). At a
45 s cadence over a 120 s hold this yields ticks at 22.5 / 67.5 / 112.5 s (the
cycle started at 112.5 s may still be PENDING at the cutoff and settles later).

### B's VISIBLE claim-badge verification (M2-B round-2)

B's released `harness/badgeVisibility.mjs` (hash-verified) is wired for BOTH
the CLAIM and the FIRST RELEASE actions: each cycle ARMS the passive in-page observer
(`armBadgeVisibility`) BEFORE the command (`armAtMs <= commandSentAt`) with the
ACTUAL canonical expected rev, then awaits the verdict (`awaitBadgeVisibility`,
pure `checkBadgeVisibility`) against the ACTUAL action-specific `commandSentAt`
with `timeoutMs <= 15000`. The verdict proves the badge is on the VISIBLE
progressive surface with EXACT node/conv/owner/rev identity (not M1 fallback,
not hidden / off-screen / occluded, not revision-only).

- Legacy `installBadgeObserver`/`readBadgeTimestamp` (`m.claim.badgeMs`, gate
  `commit-badge-p95`) is RETAINED as ADDITIONAL required evidence — NOT
  replaced, and its timestamp is NEVER used to pass B's check earlier.
- B's visible latency is a SEPARATE distribution (`m.claim.visibilityMs`), gated
  by `claim-visibility-p95` (p95 <= 250 ms, ZERO invalid samples, ZERO visibility
  failures, `timeoutMs <= 15000`); NEVER pooled with `badgeMs`.
- Fail-closed: a timeout / no-visibility / callback rejection FAILS the cycle
  (recorded in `m.claim.visibilityFailures`, sanitized — never a raw payload /
  header / error string) and the run.
- FIRST RELEASE visibility is now WIRED: `claimCycleOnce` gained an additive
  `onReleased` hook (AWAITED between the RELEASE commit and RECLAIM — required
  before reclaim) carrying real `releaseCommandSentAt` / `releaseResultAt`;
  main.mjs arms a SEPARATE release observer (genuine expected rev =
  `claimedRev + 1`, `owner: null`) at the end of `onClaimed` and awaits its
  verdict against the real release send time. The release latency is a SEPARATE
  distribution (`m.claim.releaseVisibilityMs`), gated by `release-visibility-p95`
  (p95 <= 250, ZERO failures, `timeoutMs <= 15000`) — NEVER pooled.
- Pre-clock GENUINE page scroll: before the hold, Ben's page is scrolled
  (`scrollIntoView`) so ALL claim targets are in the viewport & viable (B's
  verifier requires the badge ON-SCREEN); fail-closed if a target is missing or
  cannot be brought onscreen. NO camera/state/DOM forcing.
- ADDRESSED (were explicit gaps, now closed — never laundered): (a) the
  sanitized passive Playwright `framereceived` telemetry IS matched to the
  actual M2Codec claim/upsert shape in Ben for claim & release patches
  (bounded; no raw payload/error/header capture; host-reception vs page-DOM
  offsets reported DISTINCTLY — never conflated); (b) a per-cycle in-flight
  ACTION-STATE capture at the cutoff IS now persisted as
  `pendingAtCutoff.actionFacts` — a SYNCHRONOUS bounded copy of PENDING cycles
  only (`outcome === null`) with `null` for unobserved stamps, achieved WITHOUT
  any cycle-promise restructure (the true pending state + eventual settlement
  remain captured via `pendingAtCutoff.claimStages` + real `settleResults`).

### Tests (pure, no stack)

`tests/load.test.mjs` (+9 deterministic-replay breakdown tests: clean frame,
base BEHIND vs AHEAD, multi-anomaly same frame, > 5 anomalies, generation
rollover, FIRST/LAST summaries, through-decrease, null-entry overflow no-op,
ready-watermark baseline); `tests/wsTelemetry.test.mjs` (+2: subId type/bound,
bounded-Int bytes); `tests/budgets.test.mjs` (+2: patch-gap generation bound,
routing-metrics gate); `tests/routingMetrics.test.mjs` (NEW, 7: exact counter
set, strict parse, malformed/absent, invariants, delta/regression, report,
extra fields ignored). All test files are wired into the `run` selftest list.

## 8c. Round-19 corrections (frame correlation, attempt stages, four review findings)

**New PURE modules** (fake-only testable; no Playwright / no real e2e helpers):
- `harness/frameCorrelation.mjs` — passive `m2.patch` PER-CYCLE correlation.
  A CLAIM matches the DEDICATED `M2PatchOp.Claim` (`{op:"claim", nodeId, owner,
  claimRev}`) OR an upsert node-claim (`{op:"upsert", node:{claim:{owner,
  claimRev}}}` — `M2Codec.scala:560/581/595/599`); when BOTH appear in the SAME
  patch the DEDICATED op is PREFERRED. A release is `owner === null`
  (EXPLICITLY null, NEVER defaulted from `undefined`); `claimRev` is a wire
  DECIMAL STRING. Matches are keyed by (action, cycle) — the FIRST match per
  (action, cycle) wins and a prior/late action's match is NEVER reused;
  unrelated traffic is counted SEPARATELY (never a per-action miss). Arms the
  expected observation by action/cycle/nodeId/owner/rev BEFORE each send; a
  bounded matched record + host `Date.now` `receivedAt` labelled
  `clock:"host-event"` (NEVER mixed with / substituted for the page-DOM visible
  ts). Explicit per-action miss reasons. Bounded fields only — the raw frame
  payload is NEVER retained.
- `harness/attemptStage.mjs` — mutable per-attempt stage object updated in place
  by an `onStage` callback inside `claimCycleOnce` (NOT a Promise
  restructuring); `copyPendingStages` takes a SYNCHRONOUS decoupled snapshot of
  the pending attempts at the half-open cutoff BEFORE any await; the eventual
  success/failed stage is tracked SEPARATELY (`recordFinal` / `finalRecord`).

**Viewport pre-clock hardening** (`main.mjs`): ALL THREE claim targets must
render BOTH `span[data-claim-rev]` AND `span[data-claim-owner]` (B's frozen
badge contract) AND pass a CENTER HIT (`document.elementFromPoint` at the row
centre resolves to the row or a descendant — a FULLY visible row, not a
partial/clipped/covered one). Genuine layout inspection ONLY — no
camera/state/DOM forcing; fail closed per-target.

**Crash telemetry snapshot** (`main.mjs`): a bounded CURRENT-telemetry snapshot
provider is installed after socket-telemetry attachment and invoked in the
crash handler BEFORE teardown, written to `sqlEvidence.crashTelemetrySnapshot`.
Works on PRECLOCK / midhold / raw teardown error (stays null before
attachment). Each intentional close boundary RETAINS its own checks.

**Four review findings:**
- **3a — Ready watermark baseline** (`load.mjs`): the `m2.ready` watermark is
  validated (`canonCounter`) and seeds `lastThrough`, so the FIRST patch's
  `through` compares against the REAL Ready watermark (not the `-1` sentinel).
- **3b — gate-recomputed patch-gap reconciliation** (`budgets.mjs`): the
  `patch-gap-generation-bound` gate RECOMPUTES totals from
  `patchGapByGeneration` entries (six non-negative integer counters each) and
  reconciles against the independent `anomalies.patchGap`; the precomputed
  `.matches` flag is NEVER trusted.
- **3c — per-counter routing positivity** (`budgets.mjs`): every routing delta
  (`POSITIVE_ROUTING_COUNTERS` + `routingDecisions`) must be `> 0` per load
  hold (a zero delta is a distinct violation).
- **3d — sanitized routing snapshot** (`main.mjs` / `routingMetrics.mjs`):
  `fetchRoutingMetricsSafe` returns `sanitizeRoutingBody(raw)` — EXACTLY the
  ten safe own numeric counters via `strictRoutingSnapshot` on the ORIGINAL
  object, or `null` (an extra/secret/missing/malformed key FAILS via `null`,
  it is NEVER stripped). `m.routing.start/end` therefore carry a VALIDATED
  snapshot (or null), never a raw body; `parseRoutingMetrics` feeds ONLY the
  bounded report.

`run` selftest inventory extended to FIFTEEN test files (+ `frameCorrelation.test.mjs`,
`attemptStage.test.mjs`).

## 8d. Review-repair round (hold-loop ordering, truthful claim result, per-cycle patch gate)

Three review blockers repaired in the SAME isolated mirror (no real-tree edits):
- **Hold-loop ordering** (`main.mjs`): `routingStart` is awaited BEFORE the
  paced ingest starts; `holdStartedAt`/`holdEndsAt` and the three hold tickers
  are laid down contiguously (no I/O between); after the full hold the tickers
  are stopped and the outstanding counts / promises, the decoupled action-stage
  copies (`copyPendingStages`) and the actual cutoff are captured SYNCHRONOUSLY
  BEFORE ANY await (incl. `ingestPromise` / `ingest.stop` / `routingEnd`); the
  unconditional `finally { await ingest.stop() }` is preserved. A source
  ORDERING guard pins this in `run-contract.test.mjs` (execution deferred to
  integration). Mandatory holds, admission, overlap, workload and fail-closed
  behaviour are UNCHANGED.
- **Truthful claim result** (`main.mjs`): a claim cycle returns an explicit
  `{ ok }` result; `recordFinal` records `failed` on a thrown / caught / DB
  mismatch (never an unconditional `success`). The mutable `claimSeqGlobal` is
  snapshotted ONCE per tick (`const cycleId`) and never re-read after an await;
  the initial stage is set BEFORE the first `pg.conversationRow`, observer
  arming and internal initial SQL; `observedRev` uses the canonical
  `canonRevOrThrow` (never a bare `parseInt` of junk). No retries.
- **Per-cycle patch correlation + gate** (`frameCorrelation.mjs` /
  `budgets.mjs`): matches are keyed by (action, cycle); a missing MATCH for an
  action is an EXPLICIT failed gate (`patch-frame-correlation`) with the
  per-cycle reason; unrelated traffic is NOT a failure. Each executed cycle is
  required to carry a CLAIM + FIRST-RELEASE inbound-patch match.

## 8e. Follow-up review round (evidence hardening)

Five review items repaired in the SAME isolated mirror (no real-tree edits):
- **Routing evidence sanitize** (`routingMetrics.mjs` / `main.mjs`): the new
  PURE `sanitizeRoutingBody(raw)` runs `strictRoutingSnapshot` on the ORIGINAL
  body and returns EXACTLY the ten safe own numeric counters, or `null` — an
  extra/secret/missing/malformed key FAILS via `null`, it is NEVER stripped.
  `fetchRoutingMetricsSafe` returns it (null on non-200 / unparseable /
  invalid), so `m.routing.start/end` never persist a raw invalid field.
- **Canonical revs + staged waits** (`load.mjs`): the initial + all four SQL
  rev rows use the strict canonical safe-decimal `canonCounter` (rejects
  `'1junk'`, leading zeros, malformed, unsafe increments — never a bare
  `parseInt`); the initial action stage is set BEFORE the internal row fetch.
- **Paced-ingest readiness + hold window** (`main.mjs`): ONE explicit AWAITED
  `ingest.start()` (idempotent — no duplicate psql) runs BEFORE the paced start
  + half-open tickers, so the window opens on a TRULY READY ingest and ACTUAL
  pacing aligns with the tickers; a readiness failure is RECORDED (the
  unconditional `finally { ingest.stop() }` still runs — no lost child). The
  saved `holdWindow` now carries the ACTUAL `holdLoopEndedAt` (not just the
  planned end); the redundant SECOND `ingest.stop()` after the `finally` is
  removed. Cadence, budgets, hold duration/overlap, retries, workload UNCHANGED.
- **Per-cycle action facts** (`main.mjs`): BOTH the CLAIM and the FIRST-RELEASE
  callback persist a BOUNDED action fact — cycle/action, intended node +
  conversation, canonical rev + EXPLICIT owner (claim = actor, release = null),
  host send + result + matched host receipt + send→result / send→matching-patch
  offsets (HOST clock), and the page-DOM visible ts + conservative
  send→visible (PAGE clock). Host and page-DOM clocks are SEPARATE (never
  pooled); commit is NOT observable and NO result-before-match order is
  asserted. A missing match is recorded null (the gate fails it explicitly);
  the legacy observer is RETAINED.
- **First-wins correlation + independent gates** (`frameCorrelation.mjs` /
  `budgets.mjs`): the correlator stores the FIRST match per (action, cycle)
  ONLY (a recorded miss is final — a late frame is NEVER reused), captures
  `Date.now` at the ACTUAL Playwright `framereceived` event, and rejects a
  wrong-action owner, a missing/wrong upsert conversation, `generation < 1`, a
  non-contiguous watermark (`next != base + 1`) and an invalid/stale host
  clock. The DEDICATED claim op is still preferred. The
  `patch-frame-correlation` gate now INDEPENDENTLY validates each matched
  record (safe host time + `host-event` clock, generation, contiguous
  watermark, bounded subId, EXACT cycle, owner shape, canonical rev) + UNIQUE
  cycle ids — a shallow `{matched:true}` is NEVER accepted. The new
  `claim-action-facts` gate validates the persisted action facts (unique
  cycles, exactly one claim + one release each, safe host + page-DOM times,
  non-negative offsets, correct owner shape, canonical rev). All existing
  gates, the 250/500 budgets, the four actions and the measured workload are
  PRESERVED.

## 8f. Narrow static correction round (evidence capture; NO execution)

AUTHORING-ONLY round (no Node, no `--check`, no execution of ANY kind — source
reads / grep / diffs / hashes / backups / file ops only). It corrects the
evidence CAPTURE (not the design); cadence / budgets / holds / overlap / retries
/ workload are UNCHANGED.

- **actionFacts rev semantics CORRECTED** (`main.mjs`): the CLAIM fact records
  `rev = String(partial.claimedRev)` (the CLAIMED rev, NOT the PRE-claim
  `observedRev`); the RELEASE fact records `rev = String(partial.releasedRev)`
  (the RELEASED rev, NOT the PRE-release `claimedRev`). Visible stamps are B's
  ACTUAL verdict (`domVisibleTsMs = visVerdict.ts` / `relVerdict.ts`,
  `sendToVisibleMs = visVerdict.latencyMs` / `relVerdict.latencyMs`) — NOT the
  legacy observer ts, NOT derived. Legacy badge samples stay SEPARATE; the
  actionFacts SCHEMA is otherwise PRESERVED.
- **Clock-domain honesty** (`main.mjs` + this contract): the attribution clock
  domain is HOST-event (send / result / receipt) vs PAGE-DOM (visible) — a
  CROSS-clock conservative bound, NEVER pooled as "one client clock"; commit is
  NOT observable / NEVER claimed.
- **`claimCycleTiming` keyed by cycle** (`main.mjs`): each record is
  `{ cycle, scheduledAt, actualAt, driftMs }` (`actualAt` replaces the former
  bare `actual`; `actualAt` has NO external consumers).
- **Explicit attempt stages** (`main.mjs` / `load.mjs`): `setStage` markers run
  BEFORE observer install (`observer-install`), claim/release arm (`claim-arm`
  / `release-arm`), each wait incl. the legacy observer (`legacy-visible-wait`),
  B's visible verdict (`claim-visible-wait` / `release-visible-wait`), the
  passive patch wait (`claim-patch-wait` / `release-patch-wait`) and the effects
  SQL (`effects-sql`); the FINAL successful stage is `db-effects`.
- **Cutoff action-state capture** (`main.mjs`): `pendingAtCutoff.actionFacts` is
  a SYNCHRONOUS bounded copy of PENDING cycles only (`outcome === null`), each
  carrying known per-action send / result / patch / visible stamps with `null`
  for unobserved — NO cycle-promise restructure.
- **Ingest startup guard + safe increments** (`main.mjs` / `load.mjs`):
  `ingest.start()` is AWAITED before the tickers; a startup failure is recorded
  and re-thrown INSIDE the `try` so the UNCONDITIONAL `finally { ingest.stop() }`
  still runs. The rev ladder is guarded (`safeRevPlusOne` + a
  `Number.isSafeInteger(observedRev + 4)` ladder check) BEFORE any `+1..+4`.
- **Item 2 COMPLETE (correlator watch identity + as-it-occurs pending facts)**:
  `frameCorrelation.mjs` now passively binds the LIVE Ben subscription by
  observing `framesent` `m2.watch` on the FIRST attached socket (later sockets'
  data is rejected; the bound socket's `close`/`error` invalidates) -> `framereceived` matching
  `m2.ready` (v1: real `subId` STRING, canonical positive-decimal `generation`,
  ready `watermark`). `arm()` binds the cycle to that READY identity and returns
  `false` (explicit reject — never a false success) when no ready watch exists,
  or it was replaced / reset / stale; `onSend(action, cycle, sendAt)` activates
  the action ONLY when that action+cycle is ARMED, the watch is still READY and
  activation is not yet taken (a rejected activation THROWS in `main.mjs`), with
  the EXACT `commandSentAt` / `releaseCommandSentAt` recorded in `load.mjs` (NOT
  a second `Date.now()`), and a patch is matched only at/after
  that instant on the bound `subId`+`generation` with an EXACT upsert
  `node.conversation === convId`. Pre-send / not-activated / stale-or-other-watch
  / wrong-conv / missing-or-bad host clock all REJECT (NO fabricated timestamp
  fallback); first match wins; a late frame after a final miss is never reused;
  `m2.reset` / `m2.unwatch` / watch replacement / bound-socket close-error all
  invalidate the identity and arm (watch/ready require `generation > 0`). `load.mjs` fires `onResult(action, ts)`
  at the actual result timestamps BEFORE DB verify. `main.mjs` persists each
  instant AS IT OCCURS (`cycleActionState` fed by `onSend`/`onResult`/B's verdict
  `ts`), so `pendingAtCutoff.actionFacts` is one `{cycle, claim, release}` per
  PENDING cycle with `sendAt`/`resultAt`/`visibleAt` as-occurred plus `patchAt`
  from `getMatch` (ALREADY-matched receipt only — no waiting, no retrospective
  values), `null` for anything unobserved; claim/release revisions + explicit
  owners stay SEPARATE (completed `m.claim.actionFacts` unchanged). Both
  correlator arms are now fail-loud in `main.mjs` (a rejected arm throws).
  `snapshot()` cycles carry `watchSubId` (STRING) + `watchGeneration` (positive
  safe number) per D's gating schema, and each matched record's `subId`/`generation`
  EQUAL them. The 17 fake tests were adapted to a GENUINE fake watch+ready+send
  setup and EXTENDED with pre-send / wrong-sub / wrong-gen / unready / missing-bad
  host clock / replacement-watch / late-frame / wrong-conv / first-win / reset
  controls (every prior assertion retained). Source-order pins in
  `run-contract.test.mjs` / `load.test.mjs` were re-verified against the actual
  implementation — no pinned anchor moved, none weakened.

## 9. Honest limitations (reported, not asserted as run)

1. Nothing in this suite has been executed against a live stack yet (static
   phase). The ONE historical live attempt is recorded as a FAILURE, never a
   pass: `./verify scale --quick` (seed 21627) was **EXTERNALLY KILLED at the
   1800 s tool timeout** with a disposable fixture attached and cleanup
   blocked (not touched since; resolve only via the ownership-verified
   lifecycle stop). Provisional findings: base setup ~660 s incl. the initial
   projection; pacing held ~1140 s instead of 120 s (~5.32 events/s from
   ~1.9 s/batch); disconnects; warm subscribe p95 599 ms (budget 500 ms). No
   full persisted evidence exists for that attempt. ALL corrections in this
   contract (deadline, fixture performance, batch SQL) were authored AFTER
   the failure and are **static-only, unverified**: no syntax check, no
   selftest and no live run has been executed against them. The pacing/telemetry
   corrections E made after the failure are likewise still unverified.
2. Commit time is not directly observable from the harness; badge latency is
   measured by the in-page observer at the ACTUAL badge change against the
   conservative earlier command-send timestamp.
3. Hardware frame budget is NOT verified (SwiftShader only); the run records
   renderer + calibration numbers and says so in the evidence.
4. The 900k-row phase-2 inserts and the bounded SQL projection build are run
   inside the isolated 1g/1.0-cpu container; per-batch transactions keep WAL
   bounded. If the fixture does not fit, the run fails closed with the
   measured numbers — it never silently truncates the fixture.
5. **Lifecycle (RESOLVED this round):** the pg-lifecycle scale profile now
   provides a safe ephemeral isolated fresh Docker ANONYMOUS volume for PGDATA
   (--rm auto-removal, run-scoped ownership, ≥16 GiB measured free-disk guard
   on the Docker backing fs before start; the default profile is untouched).
   If the fixture still does not fit, the run fails closed with the measured
   numbers — it never silently truncates the fixture.
6. **JRE-only:** the installed Java 21 has no `javac`, so there is no JVM
   projection launcher; the SQL projection equivalence is validated against
   independent expectations (spot checks + five-window comparison) rather
   than against a JVM-side diff run.
7. The server `ackBytes` counter is GLOBAL (it also records the two real
   browsers' ACKs), so the harness gate is "full harness sum recorded + zero
   `ackMismatch`" rather than exact counter equality.
8. **Deadline feasibility risk (reported, not resolved):** the full profile
   needs 2 × 600 s holds inside the 1620 s watchdog, leaving ~330 s of margin
   for sbt + populate + validation + teardown AFTER the fixture-performance
   fixes. Those fixes are static-only and UNMEASURED: if the next live run
   shows populate still overruns, the run FAILS CLOSED at the hold-admission
   gate (or the watchdog) with sanitized `progress.json` evidence — it never
   cuts a hold, never launders a shortened run and never reaches the 1800 s
   hard kill with cleanup blocked.
9. **Cleanup blocker (historical, RESOLVED by the coordinator):** the fixture
   left by the killed first attempt was NOT touched by any worker (ownership
   unverifiable after the external kill). The coordinator authorized and
   completed a ONE-OFF historical cleanup at 07:06:55Z: the exact container
   `d057d393e566…` and its volume were verified unused and the volume was
   removed non-force; absence was verified and the helper reconciled; the
   hold was lifted. **No such handling exists in any scale code path and it
   must never be performed by the suite** — the code only ever refuses to
   launch over pre-existing tracking (shared guard) and stops ONLY its own
   verified run (`stop_owned_run_once`). The full `./verify scale` run is
   being prepared after D's slot.
10. **Hold-end settling (new this round, unmeasured):** in-flight subscribe /
    claim / retained callbacks are now SETTLED at the hold end and their
    overruns/errors are gated explicitly — the first live runs will show
    whether any real overrun occurs; the gates fail closed if they do.
11. **Warm subscribe p95 599 ms** (budget 500 ms) was OBSERVED in the
    historical attempt. Its cause is **NOT independently measured**: a
    server-side bottleneck is a POSSIBLE explanation but none is asserted as
    the measured cause (client-side pacing, fixture size or renderer timing
    are not excluded either). The harness measures and gates the budget
    honestly (fail closed) — it never adjusts the budget and never launders
    the breach.
12. **Unexpected socket closures (new this round; client-side diagnosis only):**
    the last full live run closed 16 of the raw load sockets UNEXPECTEDLY while
    the warm/claim sockets and both browsers stayed healthy (0 ACK mismatches;
    the closed sockets were the COLD-IDLE raw viewers, the surviving ones were
    ACTIVE). FINDINGS (measured, client-side): the closures are real and are
    counted ONCE per socket. HYPOTHESIS (NOT asserted; server-side cause is C's
    domain — Ember idle handling / stall semantics / read amplification): an
    idle-connection timeout closes sockets that receive no frames for a while.
    CRITICAL DISTINCTION: the INITIAL live evidence recorded NO socket ids, so
    "all 16 were idle" was NEVER confirmed — it remains a hypothesis. The harness
    now records bounded per-socket close evidence FOR UNEXPECTED CLOSURES ONLY
    (normal teardown closes excluded): EXACT close timing (a `waitForClose`
    watcher settled on shutdown — the first-failure callback fires only for
    unexpected closures, NO shutdown race), the protocol close CODE (a server
    close frame carries only a code; NO private server reason string is recorded),
    the last-frame idle span, and the socket IDENTITY (role / observedActor /
    subId) — plus ONE first-failure metrics snapshot. This per-socket evidence is
    what confirms/refutes the idle hypothesis next run. The harness NEVER masks
    a closure (no reconnects / dummy traffic / silent resync); a closure stays a
    gate failure. No fix is claimed here — C owns all server-side changes.
13. **Claim eligibility fix + enforcement (merged; syntax + pure-selftest
    verified, LIVE pending):** the claim-target conversations/nodes are seeded `Failed`
    (matching `core/Policy.scala:50`) so the real four-command cycle is eligible;
    `rae` is READ ONLY in the SEEDED GRANTS (Read only, never Claim/Plant); actor
    identity is enforced from the OBSERVED welcome frame (not hardcoded); the
    visible badge owner (`data-claim-owner`) is verified during the claim hold;
    and an independent NAMED-SQL claim-eligibility preflight runs at BOTH phase
    boundaries (exact target/grant state from the ACTUAL config actor IDs + owner
    free; rev NOT constrained; the bounded `count|sample` summary is parsed
    STRICTLY — bare integer zero + empty sample, no parseInt junk). Target
    conv/root/owner checks are EXACT on forest AND workspace; claimCycleOnce
    enforces observed_owner NULL on every Claimed/Released receipt via the SQL
    `IS NULL` flag DIRECTLY (production `Receipt.from`/`ReplyKind.observedOwner`
    stores None for both — never a coalesced empty string, which cannot
    distinguish NULL from ''), the FOUR exact `observed_rev` values linked to
    command + actor + outcome, and the WIRE-delivered badge (claimed = issuer
    at the new rev; released = owner NULL) verified from the ACTUAL result
    frame — not only the DB rows — plus ACTUAL-claimant actor attribution on
    every audit/receipt row (no other-actor result hidden).
    Syntax
    checks (`node --check`, `bash -n`) and the pure `--selftest` suite pass
    against this merge, but NO live run has been executed (live scale is NOT
    authorized under this grant). The claim cycles, exact eligibility, observed
    actor identity and per-attempt failed metadata will be confirmed on the next
    authorized live run; the gates + preflight fail closed if any of these
    regress.
14. **Harness time-budget design (RECOMMENDATIONS ONLY):** the 600 s holds and
    the cleanup/deadline reserves are NEVER trimmed by this contract or by any
    harness change — a shortened hold is a run FAILURE, never a budget edit.
    Any proposal to reconcile the 2 × 600 s holds with the 1800 s hard kill
    (e.g. populate/teardown efficiency, or profile scoping) is a RECOMMENDATION
    for the coordinator/D to weigh; the harness itself only measures, gates and
    fails closed (hold-admission gate / watchdog / deadline) and never launders
    a shortened run.
15. **Round follow-up (this grant): SQL fold + CPU gating + receipts/wire
    verification (STATIC-ONLY authored; no execution yet):**
    (a) The forest-scoped conversations join, the resolved hidden value
    (`node.hidden OR coalesce(c.hidden,false)`) and the exact-matching
    workspace `scope_ok` are folded into the MATERIALIZED `base_src` EXACTLY
    ONCE; the chain anchor/step read the resolved flag SOLELY from the
    materialized subset (no conversations join inside the recursion — the
    908,752-row repeat-phase conversations table can no longer be re-scanned
    per walk level, the repeat-validation timeout defect class); scope-
    mismatch detection stays explicit and independent for ALL base rows
    (`WHERE NOT n.scope_ok`, emitted regardless of walk or chain values);
    extras coverage, hidden-value checks, `bool_or`, duplicate/missing-visit
    detection and the 5-id sample limit are all preserved.
    (b) The sampler's page-size lookup FAILS CLOSED — the
    `getPageSizeKb() ?? 4096` bytes-vs-KiB fallback (a 1024× RSS error) is
    GONE: a missing page size leaves RSS samples ABSENT; the
    `resource-cpu-calibrated` gate now requires a positive-integer `clkTck`,
    a valid `pageSizeKb`, the exact `cpuUnits` string, and finite non-negative
    calibrated peak AND steady CPU. No hardware claim is made or implied.
    (c) The claim-cycle receipts query selects `observed_rev` and checks
    `observed_owner IS NULL` DIRECTLY in SQL; the four exact revisions are
    linked to command + actor + outcome; and the WIRE-delivered result badge
    (claimed = issuer at the new rev, released = owner NULL) is verified from
    the ACTUAL result frame, not only the DB.
    All of this is authored under a STATIC-ONLY grant: NO execution has been
    performed (no syntax check, no selftest); the pure-check pass is the next
    required step before any live authorization.
16. **Quick-diagnostic follow-up (this grant): badge-state correctness,
    patch-gap evidence, crash-path detail, fail-loud repeat seed (STATIC-ONLY
    authored; NO execution yet).** The `--quick` NON-ACCEPTANCE diagnostic
    (rc=1) confirmed the fold fixed the repeat-validation timeout (26.4 s ok)
    and the claim fix works (3 cycles, `claim-db-effects` ok), and surfaced:
    (a) **`checkBadges` badge-state fix + STRICT wire/DB comparison** — an
    unclaimed root's wire `claimRev` is the ACTUAL DB revision (a released/
    unowned root keeps its ADVANCED rev, e.g. "4" after the base claim
    cycles), NOT a hardcoded "0"; the old rev-0 expectation raised a 10x-phase
    FALSE POSITIVE. The comparison is now STRICT both ways: the DB side must be
    GENUINE (owner a non-empty string or explicit `null`; `claim_rev` a
    canonical decimal — `canonRev`) else it FAILS; a CLAIMED badge requires
    `wire.owner === db.owner` (strict equality) + canonical `claimRev === db.rev`;
    an UNCLAIMED badge requires `wire.owner === null` STRICTLY (a MISSING field
    normalized via `??` can never pass; the wire codec always emits an explicit
    `owner` — `null` or a string) + canonical `claimRev` equal to the ACTUAL DB
    rev. Positive (released rev 4) + negatives (missing wire owner, non-
    canonical rev `"00"`/numeric/absent, missing DB owner, malformed DB rev,
    claimed-DB-but-wire-null) are unit-tested; the DB exact-state SQL selects
    the ACTUAL `owner_id`+`claim_rev`. Preflight + attributed DB effects kept.
    (b) **Bounded sanitized patch-gap facts + RESTORED per-condition counter**
    — the FIRST FEW gaps per raw socket record (cap 5) record observed base,
    expected base, next, through, prev through, generation and reason
    (numeric/protocol fields ONLY, never payloads); wire counters are parsed
    with a canonical decimal guard (`canonCounter`: digits only, no sign /
    leading zero / decimal / exponent / whitespace, `Number.isSafeInteger`,
    POSITIVE for generation — junk is `malformed`, NEVER a coerced
    `Number(null)->0` or a truncated value). The anomaly COUNTER counts EVERY
    violated condition with the ORIGINAL per-condition semantics: THREE
    INDEPENDENT checks (`base===projNext`, `next===base+1`, through
    nondecreasing) — a frame violating several conditions increments
    `patchGap` SEVERAL times, and EACH violated condition records a bounded
    fact carrying its ACTUAL reason (`base-mismatch` / `next-not-base+1` /
    `through-decrease`); the facts mirror the counter (no laundering) — the
    5-fact cap bounds the FACTS, never the counter.
    (c) **Crash-path detailed evidence** — the crash handler now ALSO persists
    `sqlEvidence` (window-validation results incl. badge-comparison problems +
    the DB exact-state SQL; seed/preflight summaries) and `explains` (captured
    plans), so a pre-clock bad-window-check or repeat-phase crash is diagnosable
    from the run's OWN evidence, not only the progress.json failure string.
    (d) **Fail-loud repeat seed** — the guaranteed-fresh extra-root family is
    inserted with PLAIN INSERT (NOT `ON CONFLICT DO NOTHING`): a duplicate is a
    real bug that must roll the batch back, never be silently skipped; PK
    constraints still enforce uniqueness; batch discipline + base loads are
    preserved (no index/schema/policy altered).
    (e) **Pre-clock window validation FAILS CLOSED before the hold** —
    `runWindowValidation` captures ALL FIVE named checks (top / wide-clipped /
    deep / anchored-before-after / badges) into a bounded sanitized
    `checkSummaries` (name, ok, detail capped at 200 chars), stores them in
    the phase's `sqlEvidence` (`checks`) BEFORE throwing, and THROWS
    `pre-clock window validation (<label>) FAILED` if ANY check is bad — so a
    bad window is diagnosed from the run's OWN persisted evidence and the
    expensive hold NEVER starts on a failed pre-clock validation. Pinned in
    `run-contract.test.mjs`.
    **WI2 IMPLEMENTED this round (was PROPOSED in the prior report):** the
    bounded-batch `INSERT … RETURNING` extra-leaf projection — the repeat load
    is now ONE combined statement per batch (seed + project together, reusing
    the true inserted source flags, avoiding the 2×900k PK probes) as the
    setup-time lever; `buildSqlProjectionScript` is base-only now (a repeat
    phase fails loud — no dormant duplicate repeat code); the two former
    stages merged into ONE honest `repeat-seed-project` stage. That stage is
    capped at the **ORIGINAL REPEAT bound** (`SCRIPT_BOUND_MS.repeat` =
    600,000 ms, NO retries) — the former 2,400,000 ms **SUM** of the two bounds
    was **REMOVED** because it **EXCEEDED the entire foreground watchdog**
    (`WATCHDOG_BUDGET_MS`), so the stage timeout could only ever fire AFTER the
    overall deadline (wrong layering); the combined statement is FASTER than the
    old split, so the single REPEAT bound comfortably covers it. The unused
    `repeatProjection` bound is removed too. The 1620 s watchdog, reserves,
    held workloads and thresholds are UNCHANGED.
    **WI3 IMPLEMENTED this round (dedicated static-only slot):** passive
    browser WebSocket telemetry for BOTH real contexts (ana, ben) in
    `harness/wsTelemetry.mjs` — PURE logic tested with a fake event emitter
    (`node:events`), **NO real Playwright import, NO browser monkey patches,
    NO dependency changes**. Attached via
    `context.on('page', page => page.on('websocket', ws => ws.on('close'/
    'socketerror'/'framesent'))))` **BEFORE `openM2App`** (captures the app
    page `context.newPage` creates + ANY later page/reopen). Per phase, a
    **fresh bounded single-socket counter per role** must observe **EXACTLY
    ONE socket per context** — an **explicit fail-closed gate** on ANY anomaly:
    missing telemetry (0 sockets), reopen/reconnect (>1), additional page
    navigation, `socketerror`, or an **EARLY close** before the intentional
    boundary. The anomaly gate fires at the **pre-clock** (before the hold) AND
    **at EACH ACTUAL close boundary** — **Ana's gate IMMEDIATELY BEFORE
    `anaContext.close()` and Ben's IMMEDIATELY BEFORE `benContext.close()`**
    (AFTER the raw socket shutdown), **NOT both beforehand** (the former
    combined pre-teardown gate is REMOVED). `startTeardown()` is set at each
    role's **actual boundary** (just before its `context.close()`), so the
    intentional final close is **distinguished** from an early close. A failing
    boundary gate **PERSISTS the sanitized telemetry evidence (bounded numeric
    snapshot + anomalies) into the run's `sqlEvidence` BEFORE throwing**, so the
    failure stays diagnosable from the run's OWN artifacts. Playwright's
    `ws` close event exposes **NO close code** (confirmed in the installed
    `playwright-core/types/types.d.ts`), so it is labelled `"unavailable"`
    HONESTLY — its absence is **NOT** a failure condition. **NO URL / headers /
    tokens / raw payloads / socketerror strings are captured or logged** —
    evidence is a bounded numeric/label snapshot only. Passive `framesent`
    observation **strictly validates** outbound `m2.applied` frames (exact field
    set `{v,type,subId,generation,through,bytes}`, `v===1`, canonical counters,
    non-negative safe `bytes`) and records their count/byte sums as a
    **browser-only DIAGNOSTIC** (preclock start vs the end captured at each
    context's OWN close boundary + delta; **NO equality claim across sampling
    skew**). ALL **raw server-side ACK byte gates are UNCHANGED** and remain the
    authoritative audit.
    **Per-sample passive attribution (this grant):** each subscribe sample also
    records `phaseMs` = arrival offsets (**opened / geometry / detail / ready**)
    from the watch SEND time, stamped by the ScaleSocket frame observer on the
    SAME client clock (mutually comparable; the gated `samplesMs`/`ms` series is
    UNCHANGED). Each claim cycle records a PARALLEL bounded `attribution` series
    with **send→result** (claim RESULT frame) AND **send→visible** (other-browser
    DOM) offsets (the gated `badgeMs` series is UNCHANGED); the other-browser
    inbound-patch→DOM-visible sub-segment is conservatively bounded by send→
    visible (not separately timed in this slot). `m.attribution` states the
    **EXPLICIT clock domain** (send/result/receipt are HOST-event stamps; the
    DOM-visible stamp is PAGE-DOM — a CROSS-clock conservative bound, NEVER
    pooled as one clock; **server/commit clocks are NONCOMPARABLE and NEVER
    claimed**) + the
    **in-flight cutoff/settlement** already enforced. All attribution is BOUNDED
    (one value per phase/sample/cycle — **no frame logging**) and ADDITIVE
    (**no gate/byte/ACK coupling; thresholds/budgets/holds/cadence UNCHANGED**).
    **No timers/budgets/holds/cadence were modified; same data/workload/client/
    session/safety bounds.** NO execution has been performed under this
    grant; the pure-check pass (`node --check` + `bash -n` + `./verify scale
    --selftest`) is the next required step.
