# DarkForest M2 server contract — progressive forest (server side)

**Owner: executor C (`server/src/**`, this file). Status: PUBLISHED — static correction
phase after coordinator review (implementation + tests written; NO build/test executed,
per the coordinator's build-slot rule). Builds against `browser/m2-contract.md` (AMENDED)
and `tools/engine/m2-reads.md` (A, PUBLISHED; A's `Reads.scala` interfaces —
`WindowNode.conversationId`, `WindowPage.topRoot`, `ForestReadStore.covers` — are LANDED
and used directly).**

This document is the server-side integration record for the M2 progressive stream:
capability negotiation, the two subscription slots, single-read staged snapshots, keyed
live patches, credit/backpressure, recovery (reset/gap) steps, revalidation, metrics,
and the outstanding first-build risks ('single-read' = normally ONE bounded
REPEATABLE READ call per request and ALWAYS ONE consistent snapshot per
delivery — bands are NEVER stitched; see the §3 M6 exception for the single
bounded unpublished-replacement case). M1 behavior (`server/contract.md`) is untouched:
every M1 frame, bound, race semantic and test assertion is preserved.

---

## 1. Transport and capability

- One WebSocket per tab: `/dark-forest/stream` (unchanged). `WsSession` remains the
  single socket owner; M2 frames are routed by the top-level `type` prefix **before**
  M1 decoding (`darkforest.wire.M2Codec.routesToM2`), exactly the reference pattern in
  B's contract §1. The M1 codec never sees an `m2.*` frame and vice versa.
- **Capability:** an M1 `hello` whose `clientId` starts with `m2:` gets `welcome` and
  then `m2.supported` **only if** the injected store is a `darkforest.core.ForestReadStore`
  AND the single journal watcher is running (`ServerApp.start` starts it before binding).
  Any other client — including raw M1 harnesses and `TestForest`-backed M1 tests —
  never receives `m2.supported` and stays on the exact M1 flow.
- **No dual views:** a progressive client sending an M1 `watch` is refused
  (`badRequest`) and closed; mutations (`command`/`lookupReceipt`) stay on the M1 family
  and keep working on progressive sockets (claim/result/receipt semantics unchanged;
  expiry is checked before any request/change).
- `m2.supported` advertises `stages=[aggregate,compact,full]`, `maxRows=499`,
  `historyLimit=200`, `budgetBytes=33554432` (32 MiB retained, contract §4).
- **Rate limiter:** M2 frames (ACKs included) pass through the SAME per-connection
  frame bucket as M1 frames (`TokenBucket.wsFrameBucket`: 60 burst / 20 sustained per
  second) — no bypass, no open limit. The bucket admits real ACK traffic under the e2e
  budget (20 sockets, 50 events/s aggregate ⇒ far below 20 frames/s per socket);
  exhaustion produces the documented `rateLimited` refusal + close.

## 2. Subscription slots (per connection)

Exactly ONE window slot and ONE independent history slot (`M2Session`):

| slot | frames in | frames out |
|---|---|---|
| window | `m2.watch`, `m2.unwatch`, `m2.applied` | `m2.opened`/`m2.chunk`/`m2.ready`/`m2.patch`/`m2.anchorLost`/`m2.reset` |
| history | `m2.history`, `m2.applied` | `m2.historyPage`/`m2.reset` |
| (socket) | `m2.resolve`, `m2.unwatch` | `m2.resolve` |

- **Generations:** a `m2.watch` whose generation is ≤ the current window generation is
  ignored (superseded/stale — no frames, no state change). A newer generation cancels
  the in-flight snapshot fiber (`droppedGenerations`), **drops the superseded queued
  content from the outbound buffer** (not just state), releases its credit and replaces
  the slot. Every emitted frame re-checks exact `(subId, generation)` before send; the
  credit reservation itself is atomic with a slot-liveness check, so a frame can never
  be reserved or queued for a dead slot. `m2.unwatch` is generation-safe (a stale
  unwatch never ends a newer slot); ending a slot drops ALL queued content for its
  subId — no frames may follow for it, ever.
- **Reset semantics:** after any `m2.reset` the slot is `purged` — the client re-watches
  at `generation + 1` (contract §9). Purged slots never resurrect; their queued content
  is dropped and their credit released.

## 3. Staged snapshots (plan §4.3, contract §4) — ONE read

One window request produces, in order, from **ONE short REPEATABLE READ** (a single
bounded `ForestReadStore.window` call with the extended request — normally ONE bounded
read per request; ALWAYS ONE consistent read per delivered snapshot, never combining
rows from multiple reads; the unpublished-conflict exception is below):

1. **geometry** band parts — the visible region (anchor area + ~one screen, server
   policy `ScreenRows=32`) in A's DFS order with absolute `slot`s, chunked at ≤128 nodes
   AND ≤ min(256 KiB, socket bound) per part; geometry records carry **NO labels**
   (`badge=""`, `assignment=null`, `claim=null`);
2. **labels** band parts — the SAME ids/slots enriched with label fields (claim badge on
   roots); the client places records by slot, so the labels record REPLACES the geometry
   row of the same id — no row is duplicated in the projection;
3. **overscan** band parts — the remaining surrounding rows of the SAME read (the rest
   of the requested window plus the extended ±32-row margin, including before/after),
   absolute slots, DFS order — **never appended off-order**.

The extended request keeps `before + after + 1 ≤ 500` (engine bound). `m2.ready` carries
`watermark` = `WindowPage.head` (DB head — the ONLY watermark; journal seq is coverage,
never a watermark), `anchorHit` (`true` for `anchor=null` top windows),
`anchorNeighbor`, `hasMoreBefore/After`.

**M6 exception — bounded unpublished replacement (REAL round, coordinator
record; the normal-path rule above — normally one bounded read per request, always
one consistent read per delivered snapshot — remains in force):** normally ONE bounded REPEATABLE READ call per request and ALWAYS ONE
consistent snapshot per delivery — bands are NEVER stitched. The ONLY
exception: while the SAME valid checked `viewEpoch` holds, a newer published
`claimWrites` overtakes an otherwise-eligible exact pending INITIAL window
BEFORE publication (after capture or the optional roots probe) ⇒ discard the
WHOLE unpublished attempt and take **at most ONE replacement** via the SAME
throttled path within the SAME generation. A stale page is NEVER allowed; a
SECOND collision ⇒ exact `staleBase` reset; NO retry once publication starts;
NO access/expiry/uncertainty/per-frame guard is weakened. Any other failure
RETAINS the fail-closed paths — no scale retry, no budget change. **Both new
deterministic tests** (H, `M2ProtocolSpec`): controlled publication-latch
collision — first collision expects the bounded unpublished replacement with
NO premature reset before the expected fresh Ready; second collision expects
exact `staleBase` with NO successor second read (pre-fix run
`M6-real-race-r1` was red 66/68 with exactly these two failing — ledger
REAL-7).

**Baseline for diffs:** the ENTIRE bounded read (geometry + overscan) is the diff base;
every refresh re-reads with the SAME exact extended request (`slot.extended`).

**Aggregate stage:** rows are ROOTS ONLY, with `aggregateRuns`←`descendantCount` and
`aggregateActivity`←`latestActivity`, and NO claim/labels (contract §5).

**Record mapping (contract §4):** `born`←`birth`, `state`←`status.toString`
(**historical — `status.toString` is NOT authoritative as of M6; current
semantics: `browser/m2-contract.md` §M2NodeRecord clarifications — wire
`born`/`HistoryRow.t` milliseconds, enriched non-Aggregate `state` is the
exact detailed lower-case `RunInfo.state`**),
`conversation`←A's `WindowNode.conversationId` **sent ONLY on root records** (else the
conversation selector duplicates), `claim` only on roots at non-aggregate stages (always
present when free, per the M1 observation rule), `folded` from the request's per-view
fold set. Wire `layout="workspace-v1"` maps to core `WindowLayout.Indented`; wire `depth`
maps to `WindowRequest.maxDepth`.

## 4. Snapshot race close (coordinator correction, round 2)

- **No polling until baseline complete:** the slot carries `snapshotPending` while the
  snapshot fiber runs; signal/tick refreshes skip it.
- **Atomic ready-install:** parts + `ready` are sent, then ONE state step installs the
  baseline with `page.head` as the cursor AND the coverage sampled **with the read**
  (before it). A coverage read after sending would drop commits between read and
  delivery — it is never done. A commit between read and delivery is therefore caught
  by the next wake (deterministic test: held window read + external commit ⇒ tail patch
  with base 0, next 1).
- **Shared watcher samples the real HEAD:** `M2Runtime` publishes `(head, coverage)`
  pairs — a head advance with unchanged coverage (pure head advance / gap injection) or
  coverage pruned to empty is still published. Coverage seq is a wake hint only.
- **Immediate claim wake:** every append (claims included — M1 `submit` journals
  atomically with the head increment) notifies the watcher's `awaitJournalChange`.
- **Bounded blocking executor:** ALL store work (head, coverage, `covers`, window,
  history, resolve) runs on the runtime's fixed-thread blocking pool — never the
  compute pool, never unbounded.
- **Tail after baseline incl. startup overlap:** commits before the read are inside it;
  commits after the read are caught via the read-time coverage cursor.
- **Gaps reset BOTH slots** (window + history/inspector) — EXACTLY ONCE per live slot:
  a slot already purged for a generation has already received its `m2.reset`, so a
  second reset path winning the same signal tick (window pass + history pass) never
  re-emits a stale duplicate Reset for a dead generation (strictly monotone reset
  generations). Both in-flight work fibers are canceled on reset (the purged slot never
  keeps occupying a read permit), and the unACKed history reservation is released by the
  reset (credit never leaks across a gap). **Same race fix for history:**
  pages carry the same-snapshot `HistoryPage.head`; an UNCHANGED re-read (fingerprint on
  rows+cursor+hasMore) is NEVER re-emitted — only the cursor state is adopted.
- **Timer-driven staleness:** the server-wide CLOCK tick (`DF_M2_PROJECTION_TICK_MS`,
  default 2000 ms) lets every live baseline re-read + diff WITHOUT any head/coverage
  change (timer-driven stale-badge patching; the store carries no clock — m2-reads.md
  §5 known-limits (4)). It is ONE server-wide timer, never a per-client polling loop;
  idle per-socket ticks still cost ZERO database reads. Production writers journal+head
  together, so in production this tick is a bounded safety net; the deterministic test
  injects badge drift directly (non-journal claim mutation hook) and asserts a Claim
  patch with UNCHANGED head.

## 5. Live patches (plan §4 "Compute the right delta")

- **ONE change-signal reader for the whole server** (`M2Runtime`): a single fiber
  samples (head, coverage), publishes on change, and awaits the wake hint; per-connection
  pollers merge signal wakes + a periodic SIGNAL SWEEP + the clock tick + a local idle
  timer. Ticks are serialized per socket under a TRUE tick lock (one in-flight refresh;
  a concurrent tick is coalesced — rapid changes produce ONE coalesced patch); acquisition
  and release are ONE uncancelable step, so a cancellation can never leak the lock (a
  leaked flag would silently stall every later tick) and the flag is released on normal
  exit, error AND cancellation. The discrete wake is lossy
  under the tick lock by design, so the sweep re-runs the pass every `windowPollMs`:
  each pass reads the CURRENT published signal (free) and every slot re-checks its own
  cursor state — a coalesced wake is re-seen on the next sweep (never lost), and an
  unchanged signal costs ZERO database reads.
- **Diff (`M2Diff`, pure):** operations are emitted in the NEW DFS order (including
  displaced nodes): removals first, then per surviving row `upsert` (shape OR slot
  change — a slot change MOVES the row, no global re-sort), `claim` (badge), `reorder`
  (severity/parent change; `before` = the row FOLLOWING it in the new order, `null` =
  last — the client inserts immediately before that id, exact DFS placement), `summary`
  (aggregate count/activity). All indexes are keyed by ID, never by record identity.
- **Offscreen NewRoots (bounded high-water key):** each deep window slot carries ONE
  bounded key — the immutable birth of the newest AUTHORIZED root (`newRootsHighWater`,
  an `Option[Long]`; never an unbounded set/map). The baseline read of a deep window
  anchors the key with a COMPLETE ordered roots-only probe (≤33 rows, depth 1; first
  depth-0 row = newest authorized root under birth DESC / id ASC). An UNANCHORED key
  (failed probe, or a top-level window) anchors on the next probe and announces NOTHING
  that pass. A refresh then announces
  `count = #{probe roots with birth > key} \ visible-page ids`: a SINGLE insertion above
  a deep anchor with many pre-existing offscreen roots yields EXACTLY 1 (the
  pre-existing roots sit at/below the key). The key advances when a hint patch actually
  ships OR when IN-PAGE new roots absorb their birth into an emitted upsert patch
  (oversize/saturated => re-announce next refresh; the key NEVER regresses): a root
  inserted INSIDE the retained window is announced by its upsert (never the hint), and
  absorbing its birth guarantees that a LATER DISPLACEMENT of that root (newer insertions
  pushing it out of the bounded page) can never re-announce it — no double count of one
  and the same root. A DELETION never inflates or announces (the key is unchanged, so
  older roots that rise into the probe have birth ≤ key and are not "new"); a rescan
  re-anchors the key at the current newest root and is idempotent (no re-announce). A failed
  probe OR a probe that STRADDLES the window read (a commit landed between the two reads:
  probe head ahead of the window read's head — the visible-page subtraction would be stale
  and could double-count an in-page root) DELAYS detection (key stays unanchored /
  count 0 / no absorption) — it is never guessed. A DELAYED pass arms a BOUNDED per-slot
  retry flag (`probeDelayed`): the top-unchanged guard that normally skips the probe NEVER
  skips while the flag is set, so the retry runs on the next refresh even when the top
  root is unchanged — the guard's "newest root unchanged" assumption is never
  load-bearing for a delayed detection. The flag clears the first time a consistent probe
  succeeds: at most the straddle/failed-probe storm's extra probes, never a per-refresh
  probe. Roots already visible in the fresh page are announced by their upsert instead. The hint is COUNT ONLY — it carries
  no slot information and never shifts actual slots: a row surviving in the fresh page is
  moved (`upsert`/`reorder`), never removed+re-added, and the page `hasMore` flags stay
  page-derived (revalidated on the next read near an edge, never recomputed from ops).
- **Anchor loss:** retained anchor absent from the fresh page ⇒ `m2.anchorLost` with
  A's `anchorNeighbor` (or null ⇒ client-side nearest fallback).
- **Projection counters:** baseline is ZERO after ready, independent of the DB
  watermark; `next` is strictly `base + 1` and advanced ONLY when a patch is emitted.
  `through` = `WindowPage.head` (DB head axis), nondecreasing. Claim revisions stay on
  their own axis.
- **Oversize:** a patch with >256 ops (`MaxPatchOps`) or >256 KiB encoded triggers
  `m2.reset{reason=oversize}` + purge — never a truncated patch.

## 6. Credit, bounds, stalled readers (coordinator correction, round 2)

- **Reserve-before-enqueue:** every ACKed frame (`opened`/`chunk`/`patch` window slot,
  `historyPage` history slot) has its ACTUAL encoded UTF-8 byte count reserved
  atomically BEFORE enqueue (same state step also checks slot liveness and the parts
  cap). `ready`/`reset`/`resolve`/`anchorLost`/`supported` are control frames: never
  ACKed, never credited (buffer depth still bounds them).
- **Strict FIFO ACK:** window and history are INDEPENDENT ordered ledgers. Each
  `m2.applied` is checked against the FIRST outstanding entry for that EXACT slot/tag
  (subId + generation + kind) and releases it ONLY on an EXACT match: the frame's
  `through` (history pages ride `through="0"` — a history ACK with ANY other through is a
  mismatch) AND the frame's exact encoded UTF-8 byte count. A later entry with the same
  bytes NEVER matches out of order; a future/incorrect through never matches; a foreign
  or superseded slot releases NOTHING. No exact match ⇒ the ACK is ignored and counted
  (`ackMismatch`) — never an over-release, never a credit leak. Matched bytes are counted
  (`ackBytes`) ONLY on a successful match — never before validation. ACK processing is
  independent of idle/tick counting. The ledger counters (`ackBytes`/`ackMismatch`) are
  SEPARATE from the command-reserve / total-bytes / queue enforcement (`reservedBytes`
  vs `DF_M2_PAYLOAD_BUDGET_BYTES`, `queueBytesTotal`/`peakQueuedBytes`, buffer depth)
  below — a matched ACK releases credit but is never itself the bound check.
- **Bound:** queued+in-flight payload per socket ≤ `DF_M2_PAYLOAD_BUDGET_BYTES`
  (default 1 MiB) INCLUDING the command reserve (M1 command results ride the same
  outbound buffer; the reserve = min(256 KiB, budget/4) keeps them inside the bound).
  `queueBytesTotal`/`peakQueuedBytes` count ALL outbound bytes — M2 parts AND M1
  fallback traffic (`WsSession.emit` records every frame's UTF-8 size), so the queue
  metrics reflect the REAL bound usage. The outbound buffer itself is depth-bounded
  (`WsLimits.OutboundQueueDepth=256`) for M1 AND M2 frames — an M1 subscriber cannot
  allocate arbitrarily many huge queues either. Per-socket parts cap: 128 outstanding
  entries. ACK bandwidth: M2 frames (ACKs included) share the per-connection frame
  bucket (60 burst / 20 sustained per second) — a full watch (parts + ACKs ≈ 15 frames)
  and fast zoom/replacement fit the burst; sustained abuse is rate-limited, never
  unlimited, never bypassed.
- **Stall policy:** ONE persistent watchdog fiber per socket checks a **stall deadline**
  (`stallDeadline`) against `DF_M2_STALL_TIMEOUT_MS` (default 10 s). THREE distinct
  transitions govern it so NO server-side activity can MASK a no-ACK reader: (1) the FIRST
  outstanding reservation ARMS it (ledger empty ⇒ `now + timeout`); LATER reservations
  NEVER re-arm — a server that keeps shipping to a reader that ACKs NOTHING can no longer
  push the deadline out, so the watchdog still cuts it after the full timeout from the
  first un-acked frame. (2) Cleanup (release / supersede / unwatch / reset purge) CLEARS
  it only once the ledger is EMPTY; otherwise it is LEFT UNCHANGED — releasing or purging
  an UNRELATED slot never re-arms and never masks a reader stalled on a DIFFERENT slot.
  (3) ONLY a matched strict-FIFO ACK (genuine forward progress) RESETS it; stale /
  foreign / mismatched ACKs never reach this path, so they can NEVER re-arm it. The
  watchdog fires the explicit disconnected-reader decision once the deadline passes with
  credit still unACKed — **even when under budget** (a reader that ACKs nothing is stalled
  by definition). A continuously ACKing client keeps pushing the deadline out — it is
  never cut. Deduplicated (`stalledDisconnects` counts once). A momentarily full bound
  makes the emitter WAIT for ACK credit up to the timeout — a healthy ACKer drains and
  proceeds. The reservation step is atomic with a slot-liveness check: a frame can never
  be reserved for a dead/superseded/purged slot.
- **No ACK wait on the inbound stream:** history read+emit runs on a generation-guarded
  fiber (like snapshots) — the credit wait can never block the ACKs that release the
  credit. A saturated emission never silently drops and advances state: patches/history
  pages re-emit on the next wake, and when NOTHING is outstanding (the frame can never
  fit the bound) the slot gets an explicit `reset{oversize}` + purge (`saturatedRecovery`
  is the single recovery path). Patches larger than the socket bound are pre-checked
  (`bytes > budgetBytes` ⇒ `reset{oversize}`). The projection counter advances ONLY on
  a successfully emitted patch.
- **Throttles:** every M2 read takes the global DB semaphore (`DF_DB_CONCURRENCY`) and
  a per-connection read permit (2) — outstanding reads/requests are capped; pool wait
  is measured (`poolWaitCount`/`poolWaitMaxNanos`). Watch requests coalesce via the
  generation rule. Client message bound (64 KiB), fragment bounds and Origin/Host policy
  are the M1 ones, unchanged. History pages are truncated to the socket bound (order
  kept, `hasMore` honest, cursor re-pointed at the LAST RETURNED row — see §8) — one
  frame never exceeds the bound.

## 7. Recovery: reset and gap steps (REQUIRED behavior)

| trigger | server action | client expectation |
|---|---|---|
| journal no longer covers the cursor: `covers(lastThrough, head)` false, head regressed, OR coverage regressed below `lastCoverage` (incl. **empty coverage after pruning**; pure head advance detected via the watcher's head sampling). A regression-looking PUBLISHED signal is a hypothesis only — it is verified against a FRESH watermark/coverage sample (`sampleNow`) before any reset: a merely delayed sampler (a refresh/snapshot that read newer than the sampler published) never resets; a failed verification never resets (retry next wake). Fires even with an UNACKed history page outstanding (control frames are never credit-gated) | `m2.reset{reason=journalGap}` EXACTLY ONCE per LIVE slot on BOTH slots (a purged slot never receives a duplicate stale Reset), slots purged, queued content dropped, credit released (incl. the unACKed history reservation), in-flight snapshot AND history fibers are canceled ONLY under the EXACT `(subId, generation)` identity — a SUPERSEDED slot's reset never cancels a successor's in-flight fiber NOR clears the successor's `snapshotFiber` handle; the purge is IDENTITY-SCOPED by exact `(subId, generation)` so a newer generation that superseded a captured slot is never purged or canceled | resnapshot: re-`m2.watch` at `generation + 1` (strictly monotone generations; a re-watch at the purged generation is ignored — never resurrects, never duplicates) |
| stale/cross-scope history cursor (`CursorScopeMismatch`) | `m2.reset{reason=staleBase}` on the history slot, history purged | re-`m2.history` (fresh cursor) |
| patch oversize (>256 ops / >256 KiB) | `m2.reset{reason=oversize}`, window slot purged | resnapshot at `generation + 1` |
| scope loss at revalidation — ACTUAL `workspacesFor(actor)` lost ANY handshake workspace (even with other Read remaining) OR the Read grant was revoked | cancel BOTH work fibers, atomically invalidate, drop queued data + release credit, purge BOTH slots, `m2.reset{reason=accessRevoked}` per active slot | purge UI state, reauthorize on reconnect; queued work is rechecked (never executed); independent sessions (teammates, valid unexpired access) are unaffected |
| session expiry (bounded re-auth check, progressive sockets; also before any M1 request/change) | `m2.reset{reason=accessRevoked}` then normal close | reconnect with fresh authorization (cookie) |
| outbound buffer full / stalled no-ACK | explicit disconnect (close 1008) | reconnect; unsettled commands recover via M1 `lookupReceipt` — never blind replay |

Revalidation runs at most once per `DF_M2_REVALIDATE_MS` (default 30 s) per progressive
socket (one small indexed workspace + grants query; idle ticks never reach the DB). It
compares the ACTUAL current `workspacesFor(actor)` set against the handshake scope passed
from `WsSession`: ANY lost workspace — even with other Read remaining — revokes (a cached
page may reference the lost scope); a transient read failure NEVER revokes (retry next
window). Session-expiry checks are free (local clock vs the cookie's expiry) and run
before requests/changes and promptly on idle ticks. M1 sockets are unaffected.

## 8. History and resolve

- **History** is an independent authorized read (`ForestReadStore.readHistory`): the
  node must be visible and its owning conversation readable; denial yields an EMPTY
  page (no rows, no existence detail). A's keyset pages FORWARD by seq; the server
  renders each page **newest-first** (source time desc, then seq desc) per contract §4,
  passes A's opaque scoped cursor through (`≤512` chars) and never re-emits an unchanged
  page. **Bound honesty:** when a page is truncated to the socket bound, the cursor is
  RE-POINTED at the LAST RETURNED row (A's opaque scoped cursor, encoded with the SAME
  scope every store uses — `ReadPolicy.historyScope`); the next request continues exactly
  where the page ended — rows are never silently lost behind an original page-end cursor.
  A STRICTLY older history generation is ignored; a newer generation replaces the slot
  (cancels its fiber, drops queued content, releases its credit). A re-watch at the SAME
  generation as a LIVE slot is legitimate pagination (cursor advance) and replaces it; a
  re-watch at the SAME generation as a PURGED slot is a DEAD generation — it is REJECTED
  (never resurrects the slot, emits nothing), so after a reset the client MUST advance to
  `generation + 1`. Every purge/reset is IDENTITY-SCOPED by exact `(subId, generation)`: a
  stale or unrelated generation's reset NEVER cancels a SUCCESSOR's fiber nor purges a
  newer slot, and the in-fiber stale-base reset purges WITHOUT self-cancelling (the fiber
  ends on its own after the durable purge — no cancel-waits-for-itself deadlock; credit is
  released by the purge, never leaked). A WINDOW-only `m2.unwatch` never touches the
  INDEPENDENT history slot's fiber. Live update: on coverage/head change the LAST request
  is re-read (bounded: only the last request; reset/reconnect purge applies).
- **Resolve** maps ANY node (child run included) to its nearest owning conversation +
  the claim revision observed at resolve time (`ResolveResult.Resolved`), or
  `Unavailable` with `conversationId=null` and `observed=null` (decode-enforced, never
  an owner/revision leak). Results correlate by `commandId`, independent of camera
  generation; late-result guarding is client-side (contract §9.3).

## 9. Metrics (safe, numeric-only)

`GET /dark-forest/m2-metrics` → 200 JSON of numbers only (no ids, payloads, actors or
session material) — for E's future `./verify scale`:

`activeConnections`, `activeWindowSubs`, `activeHistorySubs` (gauges);
`peakQueuedBytes` (actual peak of reserved/unACKed bytes), `partsEmitted`,
`patchesEmitted`, `resnapshots`, `droppedGenerations`, `discardedLateFrames`,
`resetStaleBase`, `resetJournalGap`, `resetAccessRevoked`, `resetOversize`,
`stalledDisconnects`, `poolWaitCount`, `poolWaitMaxNanos`, `journalWakeups`,
`idleTicks`, `projectionTicks`, `ackMismatch`, `supersededDropped`, `readsTotal`,
`ackBytes`, `queueBytesTotal`.

Every counter is rendered as a JSON NUMBER: ujson 4 deliberately converts `Long` to a
string (JS precision safety), so `snapshotJson` wraps each value in `ujson.Num` —
integral values render without a fractional part. The same values are readable
in-JVM from `M2Metrics.snapshotJson` (test harness).
Budgets to calibrate against (docs/dark-forest-e2e.md): 20 sockets + 50 events/s,
claim-visible p95 ≤250 ms, first geometry ≤500 ms warm — the design targets these
(single watcher wake ⇒ one bounded re-read ⇒ one coalesced patch; geometry part ≤
256 KiB sent first; projection tick bounded at 0.5 reads/s per live baseline).

## 10. Test seams and coverage (server/src/test)

- `M2TestForest` — in-memory `ForestReadStore` + `ForestReads` stand-in over the shared
  `SyntheticSeed` + `SyntheticForest` fixtures, folding the same `Policy`/`Decision`/
  `ReadPolicy`/`WindowEngine` as the real interpreters. `covers` implements A's landed
  interface (empty range trivially covered; head==seq per append here). Test-only hooks:
  `pruneJournalUpTo`, `injectHeadGap` (PURE head advance, coverage unchanged — proves
  the watcher's head sampling), `revokeRead`, `mutateClaimWithoutJournal` (timer-driven
  stale-badge injection), `holdWindowRead`/`releaseWindowRead` (deterministic snapshot
  tail-race gate), `addNodesBatch`/`updateSeveritiesBatch` (single-commit batch
  mutations for oversize tests), bounded read counters. build.sbt is NOT touched.
- `M2TestSupport` — real Ember app on a loopback random port + dual-family JDK WS
  client (M1 frames for claims, M2 frames for the progressive surface; byte-accurate
  ACK helper for the strict-FIFO ledger).
- `M2DiffSpec` — pure keyed-diff unit tests (DFS-ordered op groups incl. displaced
  nodes, slot moves as upserts, claim ops, reorder `before`=following row, summaries,
  anchor loss, empty diff).
- `M2ProtocolSpec` — capability negotiation, single-read staged snapshot (geometry
  without labels, labels overlaying the same slots, DFS order, aggregate roots-only),
  adjacent-window overlap agreement, generation cancel/drop of QUEUED content, claim
  patches with strict +1 counters, reorder/removal patches, NewRoots set-difference
  semantics (+ no inflation on root removal), in-page NewRoots absorption on a
  DETERMINISTIC countable layout (a fresh anchor + exactly 27 newer rows; the 5 in-page
  insertions are absorbed into the key, then a displaced batch yields EXACTLY 8 offscreen
  hints — never the erroneous 13 — with reshuffled survivors excluded via the trusted
  prior-ID set, not relaxation), straddling roots-probe DELAYS (never a guessed in-page
  hint) with a bounded retry that re-probes even when the top root is unchanged, and the
  straddle test demands POSITIVE evidence — BOTH the raced and the consistent patches are
  present and Y arrives by upsert (never vacuous absence), AnchorLost, snapshot tail race
  (held read + external commit ⇒ base-0/next-1 tail patch), timer-driven stale badge
  with UNCHANGED head, oversize reset (>256 ops), history paging/cursors/staleBase/
  unchanged-never-re-emitted/unauthorized-empty, resolve pinning/denial, journalGap via
  pure head advance + prune-to-empty (BOTH slots), gap reset with an unACKed history
  page (exactly-once resets + monotone generations + stale re-watch ignored + tail
  coverage), history dead generation (positive journal coverage is established
  DETERMINISTICALLY via `awaitJournalChange` before the prune — never racing an unobserved
  commit; re-watch at a purged generation is rejected; generation+1 is served a REAL fresh
  HistoryPage because the history store survives the journal prune — a Reset is NEVER
  tolerated as recovery), grant revocation purge, idle-tick zero-DB, strict-FIFO ACK mismatch
  accounting, stalled-reader disconnect + healthy client convergence, unwatch,
  numeric-only metrics endpoint.
- ALL M1 suites (`WsProtocolSpec`, `ClaimFlowSpec`, `HttpRoutesSpec`, `HttpSessionSpec`,
  `JdbcSessionStoreSpec`, `ServerTestSupport`) are untouched; the M1 stack (`TestForest`,
  not a `ForestReadStore`) keeps the identical M1 path (no `m2.supported`, no watcher).

## 11. Outstanding first-build risks (reported, NOT asserted as run)

 NOTHING was compiled or executed this phase (no build slot). Static review only
 (brace/paren/bracket balance verified on every touched file). Expected first-build
 items:

1. **A's landed interfaces are used directly** (`conversationId`, `topRoot`, `covers`) —
   the `M2CoreBridge` seam remains but now only forwards. If A's exact shapes drifted
   after landing, only `M2CoreBridge`/`M2Records`/`M2TestForest.covers` need adjustment.
2. **M2Session/M2Diff/M2Records API surface** against B's `M2Protocol`/`M2Codec` as read
   from the checkout (Limits incl. `MaxPatchOps`, `M2WindowRequest.validate`, exact frame
   shapes, `Counter` equality). ujson/`Counter`/`ClaimBadge` usage follows the M1
   precedent; expect ordinary first-compile corrections.
3. **FS2/CE API details**: `SignallingRef.discrete` (emits the current value on
   subscribe — harmless at hello time), `Deferred` handshake in `OutboundBuffer`,
   `IO.async` on the bounded blocking pool, `IO.whenA/guarantee` — all follow M1-verified
   patterns; any drift is localized.
4. **Documented interpretations** (honest, per "do not claim guarantees not present"):
   overscan comes from the SAME extended read (not a second read); history pages forward
   by A's keyset and render newest-first; the projection tick is a bounded per-socket
   re-read on a server-wide clock (idle ticks remain zero-DB); a frame already popped by
   the send stream at supersede time may reach the socket (the client's exact-generation
   rule discards it — at most ONE frame; buffer-level drops cover the rest).
5. The `server` project's build entry is unchanged (A-owned); no new dependencies were
   added (the M2 test stand-in lives in `server/src/test`, build.sbt untouched).

---

## Slot M2-AFC-SCALE-REPAIRS-D-E2E-20261223-0858 — idle keepalive + scoped singleflight + covers-skip correction

> STATIC-ONLY scratch slot. No real-tree edits, no builds/tests/fixtures/executions.
> All authoring is confined to `target/verification/m2-C-scale-0858/server/**`; the real
> tree is FROZEN. This section documents the three approved changes + their tests. It is
> NOT live proof (no build/test ran in this slot).

### 1. Bounded server-level RFC6455 idle keepalive (transport liveness ONLY)

**Problem (evidence-corrected).** The 16 unexpected idle disconnects in the scale run were
NOT exonerated from the server by app-timer inspection alone: http4s **Ember applies its own
`idleTimeout` to WebSocket connections** independently of any application timer. Confirmed
statically against the EXACT pinned dependency (`http4s-ember-server_3:0.23.30`, locally
cached): `EmberServerBuilder` exposes `idleTimeout`/`withIdleTimeout`, and
`org.http4s.ember.server.internal.WebSocketHelpers` applies an `idleTimeout` `Duration`
directly to the WS connection. This app sets only `withShutdownTimeout` — so the WS idle
expiry falls through to Ember's default (`org.http4s.server.defaults.IdleTimeout`), a
binary-encoded literal NOT recoverable without a decompiler (no `javap`, no sources jar).
**The numeric default is recorded as an UNVERIFIED constant / required live proof — not
guessed.** The test client `e2e/harness/wsclient.mjs` is a CUSTOM RFC6455 client over
`node:http` (NOT the Node `ws` package): it answers a real Ping (opcode `0x9`) with a real
Pong (`0xa`) and never silently reconnects.

**Change.** ONE real `WebSocketFrame.Ping` per `m2WsKeepAliveMs` per AUTHENTICATED socket,
offered through the SAME depth-bounded outbound buffer and NEVER forced:
- `ServerConfig.m2WsKeepAliveMs` (env `DF_M2_WS_KEEPALIVE_MS`, default `10000`, validated
  range `[500, 600000]`).
- `WsSession.keepAliveStream(interval)`: `Stream.awakeEvery(interval).evalMap(offerPing).drain`
  — a Ping carries NO application payload, reserves NO credit, and NEVER resets the stall
  deadline. NOT a dummy application heartbeat, NOT a client-side reconnect.
- `ServerApp.wsUpgrade`: the send stream is
  `takeOutbound.unNoneTerminate.concurrently(pollStream).concurrently(keepAliveStream)` —
  `concurrently` cancels the keepalive when the send stream ends on its sentinel, so
  TERMINATION and every other bound (finite stall deadline, auth, revalidation, queue cap)
  are UNCHANGED. Keepalive is a TRANSPORT liveness probe below the idle expiry ONLY.

**Cadence constraint (OPEN — needs a build/runtime slot).** The cadence MUST stay below the
effective transport idle expiry. Because the Ember default `IdleTimeout` is not readable from
the pinned binary, the default `10000` ms is CONSERVATIVE (below common 30 s+ idle timeouts)
and CONFIGURABLE. The build/runtime slot MUST verify (a) the actual
`org.http4s.server.defaults.IdleTimeout`, and (b) that an outbound Ping actually transmits
under `withFilterPingPongs(true)` (believed RECEIVE-side only; the keepalive test is the
runtime proof). If the effective idle expiry is below the cadence, lower
`DF_M2_WS_KEEPALIVE_MS` or explicitly `withIdleTimeout`.

### 2. Scoped in-flight-only coalescing (singleflight) for IDENTICAL live-refresh WINDOW reads

**Change.** `M2Runtime.windowSingleFlight(key, read)` coalesces CONCURRENT identical window
reads. The LEADER alone owns the DB permit + per-connection read permit and runs the read;
identical WAITERS share its result WITHOUT a permit of their own.
- **Scope key** `M2Runtime.WindowReadKey(actor, forestId, request: WindowRequest, signalHead)`
  — the EXACT actor (authorized workspace/grant context), forest, the ENTIRE `WindowRequest`
  (incl. folds + workspace scope) and the requested signal/watermark HEAD. Different actor /
  request / epoch / forest => DIFFERENT key => NEVER shared.
- **WINDOW reads ONLY** (`M2Session.refreshWindowSlot` via `windowReadCoalesced`). Baseline
  snapshot, the roots-only probe, history/resolve, commands and revalidation are NOT
  coalesced.
- **IN-FLIGHT ONLY / no cache after completion**: the registry entry is removed the moment the
  leader finishes (success, failure OR cancellation, via `guaranteeCase`) — a later identical
  read is a FRESH independent store read.
- **NO HANGING FOLLOWERS**: the leader ALWAYS completes the shared result — on success, on
  failure, AND on cancellation (a canceled leader completes it with a cancellation error so
  waiters fail fast; their caller skips the tick and retries on the next wake).
- **SAFE SATURATION**: the registry is BOUNDED (`MaxInFlightWindowFlights = 512`); at the cap
  a new identical read proceeds UNCOALESCED — never unbounded growth, never a dropped read.
- **INDEPENDENT PER-SLOT GATES**: only the raw window READ is shared. Every waiter STILL runs
  its OWN generation/coverage/current/auth gates, forced stale-badge freshness and the
  UNCONDITIONAL journal-gap `covers` proof on the shared page.
- `M2Metrics.snapshotJson` is UNCHANGED (the 24-key contract holds); the coalescing counter
  (`windowFlightJoins`) is a `private[server]` observability/test barrier, NOT a metric key.

### 3. Covers-skip correction: EQUAL heads skip; a REGRESSED head FAILS CLOSED

`M2Session.refreshWindowSlot` classifies the coverage range `(lastThrough, page.head]` via the
pure `M2Session.m2CoverageClass`:
- `Empty` (`page.head == lastThrough`): trivially covered => the redundant `covers` DB read is
  SKIPPED.
- `Regressed` (`page.head < lastThrough`): NEVER "covered" => the caller FAILS CLOSED with a
  `journalGap` reset (the previous `<=` shortcut would have treated a regression as covered
  and shipped a regressed `through`).
- `Forward` (`page.head > lastThrough`): NON-EMPTY range => the `covers` read is paid
  UNCONDITIONALLY (journal-gap detection preserved exactly).

Extracted as a PURE function so the fail-closed regression branch is directly unit-testable (a
session-path regression is masked by the signal path's own `sampleNow` verification, so an
integration test of this branch alone would be vacuous).

### Tests added this slot (33 => 39; NOT yet run — static-only slot)

- `covers classification: EQUAL heads skip, a REGRESSED head FAILS CLOSED, FORWARD pays covers`
  — PURE unit test of `m2CoverageClass` (positive evidence for all three branches).
- `M2 idle keepalive: the server sends real RFC6455 Pings to an idle authenticated socket` —
  barrier `awaitPing` + `pingsObserved >= 1` (positive evidence the Ping reaches the observer).
- `M2 idle keepalive: Pings do NOT mask a no-ACK reader; a healthy idle survivor stays
  connected` — the no-ACK reader is still cut by the stall watchdog while the healthy idle
  survivor (observing Pings) stays connected.
- `singleflight: concurrent IDENTICAL window reads coalesce to ONE store read` — leader/waiter
  over a gated read; `reads == 1`, shared page, `joins == 1` (deterministic `awaitJoins`
  barrier).
- `singleflight: DIFFERENT actor / request / signal epoch are DIFFERENT flights (never shared)`
  — each scope reads independently; `joins == 0`.
- `singleflight: a COMPLETED flight is never cached — a later identical read is fresh` —
  sequential identical reads => `reads == 2`.

Test-client support (`M2TestSupport`): `M2WsClient` now overrides `onPing` (counts + answers a
real Pong, never silently), with `pingsObserved` / `awaitPing` / `awaitClosed` barriers and a
`wsKeepAliveMs` test-config knob.

### Tests STILL NEEDED (not live proof — require a build/test slot)

1. RUN the 39-test `M2ProtocolSpec` + the full `server/test` suite (baseline 72 passed) and
   confirm no M1 regression.
2. RUNTIME proof of the Ember idle expiry: confirm the effective
   `org.http4s.server.defaults.IdleTimeout` and that `DF_M2_WS_KEEPALIVE_MS` (default 10000)
   is below it; confirm an outbound Ping transmits under `withFilterPingPongs(true)`.
3. A scale-run re-measurement proving the idle survivors persist (F's bounded close
   timings/codes: `1008` => server policy/rate-limit; `1000/1001/1006` => client/network
   idle). The 16 closes remain UNEXPLAINED until then — hypotheses only, no exoneration.
4. `purgeWindowSlot` same-class residual: it still clears `snapshotFiber = None`
   unconditionally (reported, NOT fixed blind in a static slot). **RESOLVED in the
   integration slot below** (blocker 3: identity-scoped, re-computed inside `state.update`).
5. Singleflight under a CANCELED leader (verify waiters fail fast, never hang) — covered by
   construction (`guaranteeCase`) but not exercised by a dedicated test yet. **RESOLVED in
   the integration slot below** (blocker 1: dedicated canceled-leader / failed-leader tests).

## Slot M2-C-INTEGRATION-BLOCKERS-20261223T083515Z — review-blocker fixes (static-only)

> STATIC-ONLY integration slot. No real-tree edits, no build/test/fixture/execution; the real
> tree is FROZEN (re-verified). Authoring confined to this scratch. Mirrors the four REVIEW
> BLOCKER fixes concisely. NOT live proof.

**Blocker 1 — singleflight ATOMICITY.** `M2Runtime.windowSingleFlight` is now ONE
`IO.uncancelable { poll => ... }`: the registry `modify` (registration) AND the `guaranteeCase`
(finalizer arming) are BOTH inside — NO cancellable gap between "key registered" and
"finalizer armed" that could strand followers. ONLY the leader `read` / follower `wait` are
`poll`ed (followers stay independently cancelable). The finalizer matches
`cats.effect.kernel.Outcome` (`Succeeded`/`Errored`/`Canceled` — NOT CE2 `Exit`) and inside a
nested `IO.uncancelable` removes the EXACT entry BEFORE completing the shared `Deferred` (a
completed flight is never re-joined). A canceled/failed leader ALWAYS clears its registration
and releases waiters (cancellation/error result — never a hang).

**Blocker 2 — FULL auth scope in the key.** `WindowReadKey` is now
`(actor, forestId, request, signalHead, workspaces, grants)`; `windowReadCoalesced` reads the
session's CURRENT `workspacesAtWelcome` + `grantsAtWelcome` from `state` AT CALL TIME, stored
canonical (distinct+sorted, `M2Runtime.canonicalScope`). Same-actor reads are NEVER shared once
their authorized scope differs (e.g. revalidated/revoked between). All independent
coverage/generation/auth gates preserved (NO weakening).

**Blocker 3 — `purgeWindowSlot` stale-cancel (mirrors `purgeHistorySlot`).** Identity-scoped:
cancels the snapshot fiber ONLY when `cancelFiber && isLiveTarget` (exact `(subId, generation)`
still live); clears `snapshotFiber` ONLY when `windowStillCurrent` is RE-COMPUTED INSIDE
`state.update` (never a stale flag clearing a SUCCESSOR's handle / leaking its permit); cancel
runs LAST. `emitPatchOrOversizeReset` (signal/tick fiber) => `cancelFiber = true`;
`saturatedRecovery` (may run ON the snapshot fiber) => `cancelFiber = false` (self-cancel would
deadlock; stillCurrentWindow-guarded). RESOLVES 0858 item 4.

**Blocker 4 — chronology recheck (STATIC; NO changes).** The three prior tests are SOUND (no
sleeps; no time increases; assertions preserved): root displacement (exact arithmetic +
trusted-prior-ID exclusion), raced watermark probe (`holdWindowRead` + bounded `await(5s)` latch
+ `awaitSettled`, baseline BEFORE release, POSITIVE X+Y upsert evidence), both-slot recovery
(`resetJournalGap` delta == 1 + 2 distinct resets, stale-re-watch negative paired with a
POSITIVE gen-2 tail follow-up).

**Tests (39 => 43; NOT run).** Added: different workspaces/grants/FOREST => different flights
(`joins == 0`); CANCELED leader releases joined follower + later fresh read; CANCELED follower
does not disturb leader; FAILED leader releases waiter with shared error + fresh retry. The
cancel/failure tests bound with `M2TestSupport.runIOTimeout` (hard bound) + deterministic
`awaitJoins` — no sleeps; no-hang is STRUCTURAL. RESOLVES 0858 item 5.

**Compile-safety (static vs pinned cats-effect 3.5.7).** `M2ProtocolSpec` lacked
`cats.syntax.all.*` (`*>`/`.void`/`.as`) + `cats.effect.syntax.*` — added (matches the proven
`WsSession`/`M2Runtime` pattern; `.start` is a direct `IO` method). REMOVED `awaitFiberDone`
(it used `Fiber.isCompleted`, which does NOT exist on `cats.effect.kernel.Fiber` — verified
against the pinned jar); those tests use `runIOTimeout` + direct `join`. `joinPage`/tests match
`cats.effect.kernel.Outcome` (aliased `CEOutcome`; the `darkforest.wire.Outcome` import is
shadowed).

## Slot m2-C-static-corrections-20261223T102543Z — tick-lock exclusion + slot-scoped credit + once-only teardown (REAL tree)

> STATIC-ONLY correction slot (REAL `server/**`). NO build/test/execution in this slot —
> compile + GREEN are deferred to the follow-up exclusive focused build grant. Documents the
> three CRITICAL production defects (independent coordinator) + their fixes + deterministic
> tests. NOT live proof.

### Defect 1 — `M2Session.withTickLock` never actually locked.
`tickBusy.modify { case false => (false, true) }` left the flag FALSE: two concurrent ticks
(a forced projection tick + a signal tick) BOTH "acquired" and ran together — the lock
excluded NOTHING (double-emit with the same base / a skipped baseline). **Fix:** acquisition
SETS `tickBusy := true`; the acquire + release registration is ONE `IO.uncancelable` step
(`poll(action).guarantee(tickBusy.set(false))`) — TRUE exclusion, a concurrent tick is
COALESCED (skipped; the periodic sweep re-sees it), and the flag is released on normal exit,
error AND cancellation (a leaked flag would silently stall every later tick). Wake coalescing
+ bounded retry are preserved.

### Defect 2 — `releaseCreditFor` / `releaseCreditForSub` partitioned backwards.
Scala `List.partition(p)` yields `(matches, non-matches)`; destructuring as `(kept, dropped)`
KEPT the target slot's entries (a credit leak) and subtracted the OTHER slots' bytes (corrupt
`reservedBytes`). **Fix:** destructure `(dropped, kept)` — the target is dropped, the OTHER
slots' credit (FIFO bytes + independent deadlines) is retained. The stall deadline was ALSO
split into three transitions (§6): a reservation only ARMS on the FIRST outstanding entry,
cleanup only CLEARS once the ledger is empty, and ONLY a matched strict-FIFO ACK RESETS — so a
continual update or an unrelated slot's purge can never MASK a no-ACK reader, and a stale /
foreign ACK never re-arms.

### Defect 3 — `shutdown` cancelled its OWN `stallFiber` before the gauge decrements.
The old `shutdown` cancelled `stallFiber`/poller BEFORE decrementing the gauges + cleanup, and
`WsSession.terminate` ran `session.shutdown` BEFORE `hub.unregister` — a worker-triggered
self-cancel (stall watchdog on `stallFiber`, grant loss on `pollerFiber`) interrupted its own
teeardown, leaking `activeConnections`/sub gauges + the hub registration. **Fix:** (a)
`terminate` unregisters the hub BEFORE the session teardown. (b) `shutdown` finalization is ONE
`IO.uncancelable` step gated by an atomic `shuttingDown` flip (ONCE-ONLY): it clears
`window`/`history`/`creditLedger`/`reservedBytes`, then decrements `windowSubStopped` /
`historySubStopped` / `connectionStopped` EXACTLY ONCE (using the PRE-clear slot state). Fiber
handles are deliberately LEFT for a subsequent best-effort cancel phase (a self-cancel there is
harmless — finalization is done). (c) BOTH worker streams terminate on their OWN via
`isLive`/`takeWhile` once `shuttingDown`, so shutdown never awaits (or cancels) the fiber it
runs on. Clearing `window`/`history` makes every LATER decrement path (unwatch /
access-revoked / reset purge / superseded) see no live slot — no double decrement across
shutdown + those paths (the SEQUENTIAL cases; see risks).

### Tests (M2ProtocolSpec 43 => 45; 55 total with M2DiffSpec; NOT run).
- **Tick lock** (`windowPollMs = 10`): `holdWindowRead(PostCapture)` holds a refresh; commit X
  triggers the held read, commit Y lands DURING the hold (coalesced). After release: BOTH X and
  Y upserts are present (the coalesced wake is re-seen — POSITIVE, never vacuous), patch bases
  are UNIQUE (no double-emit with a shared base), `next > base` + `through` nondecreasing
  (strict protocol), and NO Reset.
- **Slot-scoped credit, BOTH directions:** hold window + history credit without ACK.
  (A) unwatch WINDOW ⇒ the byte-accurate HISTORY ACK still succeeds (`ackBytes` delta > 0) and
  the unwatched slot goes silent. (B) unwatch HISTORY ⇒ the byte-accurate WINDOW ACK (its
  watermark) still succeeds. The released slot's credit is removed; the other's is NEVER lost.
- **Keepalive / stall-teardown gauges:** the existing "Pings do NOT mask a no-ACK reader" test
  now takes `M2Metrics.resetAllForTests()` for a clean baseline, and after the stalled reader's
clean `onClose(1008)` cut a BOUNDED poll asserts `activeConnections`/`activeWindowSubs` return
to the survivor-only baseline (1/1) — the stall teardown decrements the gauges EXACTLY ONCE,
independent of the healthy survivor.

### Unresolved risks (reported, NOT asserted as run).
- A narrow CONCURRENT window remains for a gauge double-decrement: if `shutdown` interleaves
  BETWEEN `onUnwatch`'s `state.get` (capturing `windowGone = true`) and its separate
  `windowSubStopped` decrement, both can decrement once (a transient gauge undercount;
  metrics-only, no functional impact). The SEQUENTIAL shutdown-then-path and path-then-shutdown
  cases are provably safe (finalization clears `window`/`history`). Making the decrement
  decision atomic with the slot-clear (one `state.modify`) is a follow-up candidate for a
  build-verified slot.
- NO build/test ran in this slot (STATIC-ONLY). Compile + GREEN are deferred to the exclusive
  focused build grant.

## Slot m2-C-lifecycle-corrections-20261223T104326ZZ — transport-owned lifecycle + atomic slot removal + deadline model (REAL tree)

> REAL-tree correction slot under an EXCLUSIVE FOCUSED BUILD GRANT. Addresses the review
> finding that the previous slot's teardown fix was INCOMPLETE: `shutdown` still cancelled the
> work fibers SYNCHRONOUSLY ON THE WORKER FIBER ITSELF (a self-cancel `takeWhile` cannot save),
> and `WsSession.terminate` had a cancellation gap on the first `closed`-flag flip. Splits the
> lifecycle into a once-only uncancelable SHORT close transition (NO self-await) + a
> transport-owned cancellation/join finalizer; makes slot removal ATOMIC; extracts the stall
> deadline as a PURE, drift-proof model; and strengthens the tick / slot-scoped / deadline tests.

### Defect 4 — `shutdown` cancelled the work fibers ON the worker (self-cancel).
`shutdown`'s trailing cancel phase (`stallFiber.cancel`, poller, snapshot, history) ran on
WHATEVER fiber called it — including the stall watchdog on `stallFiber` ITSELF. Cancelling the
fiber you are running on interrupts the phase mid-way (the remaining cancels are skipped) and
`takeWhile` cannot rescue a fiber blocked awaiting itself. **Fix:** `shutdown` is now a SHORT
once-only uncancelable close transition — the atomic `shuttingDown` flip, the state/credit
capture-and-clear and the gauge transitions happen in ONE step with **NO fiber cancels, NO joins
and NO self-await ANYWHERE**, so ANY fiber (watchdog, revalidation, transport finalizer) may run
it safely. The actual worker cancellation + JOIN moved to a transport-owned finalizer
(§Defect 5). `shutdown` deliberately LEAVES the fiber handles intact so the finalizer can reach
them.

### Defect 5 — `WsSession.terminate` had a cancellation gap; no transport-owned worker join.
`terminate`'s close branch was cancellable: after the `closed` flip was set, a cancellation
could skip the close frame / end-of-stream sentinel / hub unregister / `session.shutdown`.
And NOTHING cancelled+joined the M2 worker fibers on connection end (an async orphan could
outlive the socket). **Fix:** (a) `terminate` is now ONE `IO.uncancelable` step — the `closed`
flip, `hub.unregister` (FIRST), the forced close frame + sentinel (`offer(force = true)` is a
pure Ref step, cannot suspend), and the M2 `session.shutdown` — NO cancels/joins/self-await.
(b) A NEW transport-owned finalizer `WsSession.onConnectionEnd` (wired at `ServerApp` as the
receive-stream `onFinalize`, so it ALWAYS runs — even when `closed` was already flipped by a
worker-triggered terminate) runs the once-only `terminate(Normal)` (idempotent) and THEN
`M2Session.finalizeWorkers`: cancel ALL work fibers (snapshot / history / stall / poller) FIRST,
then JOIN them — on the TRANSPORT fiber, never on a worker, so nothing ever waits on itself.
No async orphan outlives the connection; no double finalization (every step is once-only or
idempotent: cancelling/joining an already-ended fiber is inert).

### Atomic slot removal (closes the previous slot's "narrow CONCURRENT window" risk).
- **`onUnwatch`** is now ONE `state.modify`: the removal decision AND the state mutation are
  atomic (the old `state.get`-then-`state.update` pair let a concurrent shutdown/supersede race
  the stale captured flags — a double gauge decrement or a cleared successor handle). Drops and
  credit releases are EXACT-TAG scoped (`removedWindowTag` / `removedHistoryTag` =>
  `releaseCreditFor`): a surviving slot sharing the subId keeps its queued content AND credit.
  The captured WINDOW snapshot fiber is CANCELLED too (its handle used to be cleared WITHOUT a
  cancel, orphaning the fiber). The single-caller `releaseCreditForSub` / `dropQueuedForSub`
  helpers are RETIRED. The `modify` result is ALWAYS a tuple (never `Option`) — no LUB hazard,
  total match.
- **`accessRevokedPurge`** is an atomic capture-and-clear in ONE `state.modify`: the captured
  slots decide the Reset emissions AND the gauge decrements. GAUGE EXACTLY ONCE PER EXISTING
  SLOT — every slot that exists at purge time still holds its install increment (the purges
  themselves NEVER decrement; unwatch REMOVES the slot; shutdown is once-only), so EVERY captured
  slot is decremented, purged or not. The old `!purged` filter skipped exactly the slots whose
  increment would otherwise LEAK. A purged slot never receives a duplicate Reset.
- **Post-shutdown install guard:** `checkSession` returns false once `shuttingDown`, and the
  `onWatch` / `onHistory` install paths re-check `shuttingDown` INSIDE their `state.modify` — a
  new slot is NEVER installed after shutdown began (it would leak its gauge increment and run
  work on a dead session).

### Pure stall-deadline model (drift-proof, deterministically testable).
The three transitions (`touchStallDeadline` / `armStallDeadline` / `resetStallDeadline`) now
DELEGATE to ONE pure function `M2Session.m2StallDeadlineDecision(transition, deadlineSet,
ledgerEmpty, shuttingDown): M2StallDeadlineAction` (`Clear` / `Arm` / `Reset` / `Keep`). The
live defs map the pure action onto the state, so the model and the behavior CANNOT drift.
Semantics pinned: ARM only on the FIRST outstanding entry (a LATER reservation KEEPS —
continuous-reservation masking resistance); TOUCH never re-arms (cleanup with an outstanding
ledger KEEPS; clears only when the ledger is empty); only a MATCHED strict-FIFO ACK RESETS;
ANY transition CLEARS while shutting down.

### Tests (M2ProtocolSpec 45 => 48; 58 total with M2DiffSpec).
- **Tick lock** (strengthened): in addition to the existing positive X+Y / unique-base /
  nondecreasing-`through` / no-Reset assertions, the bases must be CONTIGUOUS FROM ZERO
  (`projCounter` starts at 0 and advances exactly +1 per emitted patch, so bases == {0..n-1})
  and `next` must be EXACTLY `base + 1` (strict +1 projection counter — never a jump, never a
  repeat). The overlap is created by the `holdWindowRead` BARRIER (commit Y lands WHILE the held
  refresh is inside `withTickLock`), never by impossible timing.
- **Slot-scoped credit, THREE paths** (strengthened): (A) unwatch WINDOW, (B) unwatch HISTORY —
  each now asserts a BYTE-EXACT `ackBytes` delta (ONLY the surviving slot's ACKed bytes were
  counted). (C) NEW — SUPERSEDE the WINDOW slot (gen 1 -> 2): the supersede path releases the
  OLD tag's credit via the same tag-scoped `releaseCreditFor`; the HISTORY slot's byte-exact ACK
  must still succeed (a supersede that leaked/desynced credit would make it mismatch).
- **Stall deadline** (NEW, two tests): (1) a PURE unit test of `m2StallDeadlineDecision` pinning
  all transitions (arm-once, touch-keep, reset-on-match, clear-on-empty/shutdown) —
  deterministic, no timing. (2) a LIVE test: a MISMATCHED-ACK reader (correct slot + watermark,
  WRONG byte count) — the `ackMismatch` counter must rise (the bad ACK is processed and REJECTED,
  not silently dropped) and the watchdog must STILL cut it with a clean `onClose(1008)` (a
  wrong-byte ACK never resets the deadline).
- **Lifecycle settle-to-zero** (NEW regression — the explicit slot requirement "gauge must settle
  to zero after both clients close"): connect TWO clients, each opens a window slot; assert the
  POSITIVE baseline (activeConnections == 2, activeWindowSubs == 2, AND `hub.count` == 2 — never
  a vacuous 0==0); close BOTH; assert the gauges AND the hub registry settle to EXACTLY zero
  (bounded check-first poll — the teardown decrement is asynchronous to Close delivery, never a
  fixed-sleep guess). This is the direct regression proof that the transport-owned
  `onConnectionEnd` teardown unregisters + decrements each connection and each live window sub
  EXACTLY ONCE: a leak would strand a count > 0. It also exercises `finalizeWorkers`' cancel+join
  completing WITHOUT an async orphan (worker finalization itself is internal — fibers are private
  — so the gauge/hub settle-to-zero is the observable evidence of a fully-torn-down connection).

### Build status.
This slot held an EXCLUSIVE FOCUSED BUILD GRANT (`server/testOnly darkforest.server.M2ProtocolSpec
darkforest.server.M2DiffSpec`), JAVA_HOME = Java 21 (21.0.13.1),
`SBT_OPTS='-Xmx1536m -XX:ActiveProcessorCount=2'`, under `flock` + `timeout`:
- FIRST directed invocation: compiled the lifecycle/atomic-removal/deadline-model production edits
  and ran the four strengthened/new tests above — **GREEN, Total 57 (M2ProtocolSpec 47 +
  M2DiffSpec 10), zero skipped** (log `/tmp/m2-build-lifecycle.log`, JUnit 2026-12-23T11:58:31).
- SECOND directed invocation: after adding the lifecycle settle-to-zero regression test (the
  explicit slot requirement above) — **GREEN, Total 58 (M2ProtocolSpec 48 + M2DiffSpec 10), zero
  skipped** (log `/tmp/m2-build-lifecycle2.log`, fresh JUnit XML `server/target/test-reports/`,
  timestamp 2026-12-23T12:03:37). The only warnings are the two PRE-EXISTING ones
  (M2ProtocolSpec.scala:278 E121, :998 E029) on unchanged lines; `build.sbt` has no
  `-Xfatal-warnings`.
The authoritative JUnit counts / skips / hashes are recorded in
`target/verification/m2-C-lifecycle-corrections-20261223T104326ZZ/POST_FIX_SHA256SUMS.txt` and the
slot report.

## Slot m2-C-invalidation-1212 — conservative candidate routing (FIXED API)

> Staged in the private mirror `target/verification/m2-C-invalidation-1212/server/**` for
> coordinator review and the eventual BUILD slot (which must wait for A's stamp API — see
> Dependencies). Baseline backups are NOT edited; the mirror was copied from the verified baseline.

### What this slot adds (the FIXED API, three parts)

1. **A's store method (dependency, NOT authored here):** `ForestReadStore.journalRange(forestId,
   afterHead, throughHead): Option[List[JournalEntry]]` (default `None`). `Some(rows)` = a positive
   proof of the EXACT ordered one-row-per-committed-head slice over `(afterHead, throughHead]`
   (bound ≤256, NO schema change); `None` = UNKNOWN (gap / pruned / legacy / oversize / foreign)
   ⇒ refresh. The WATCHER (M2Runtime) queries it ONCE per ADVANCING head over the bounded suffix
   `(max(0, head - M2Runtime.ProofSuffixHeads = 64), head]`, carries the immutable proof on
   `M2ForestSignal.proof`, and shares it across every socket (NO per-socket journal query, NO
   unbounded cache, NO wire info). `sample`/`sampleNow` (regression verification) carry NO proof ⇒
   a fresh/regression sample refreshes as normal. An identical `(head, coverage)` is NOT
   republished/spun; a coverage-only move republishes the SAME proof (no re-query); the proof is
   NOT part of the singleflight key (`WindowReadKey` carries `signalHead: Long`).
   - **CAVEAT:** `journalRange` exists only as A's default-`None` declaration (A's mirror); the
     REAL `ForestReadStore` does NOT have it yet. `M2CoreBridge.journalRange` (the single seam) and
     `M2BlockingPool.journalRange` reference it, so this mirror COMPILES ONLY after A lands the
     method. Until then the seam is the only compile risk (isolated, reportable).

2. **`M2Invalidation` (new server object, PURE):** `canSkip(forest, afterHead, throughHead,
   entries, stage, predicates, retained): Boolean` — D's `M2InvalidationSpec` pins every branch.
   Fail-closed: `None` proof ⇒ false; the slice is NOT the EXACT contiguous forest-scoped
   `commit_head` sequence over `(afterHead, throughHead]` (holes / overrun / underrun / wrong
   forest / wrong order / oversize / negative afterHead) ⇒ false; empty trivially-exact interval
   ⇒ true. Safe ops (Full/Compact ONLY): `activity` with the SAME rev (the writer's exclusive
   effect is `latest_activity`, which is NOT projected in Full/Compact and drives NO filter/order —
   provably irrelevant, NO node-level scope needed); well-formed `claim`/`release` (+1 rev, valid
   owner transition — claim⇒Some / release⇒None, valid conversation) whose conversation is NOT any
   retained (incl. overscan) ROOT conversation and with NO owner-dependent (`Unclaimed`) predicate
   (a claim rides a ROOT conversation, moves ONLY that root's badge, NEVER descendantCount /
   latestActivity; a root is top-level, and the visible Runs beneath an offscreen claimed root stay
   Unowned). `stage == Aggregate` with a non-empty interval ⇒ false ("aggregate always
   REFRESH"/"aggregate defer" — `latestActivity` IS projected there and the writer moves the
   SUBTREE MAX). Everything else (`node-upsert` / `node-remove` / `severity` / unknown / malformed /
   claimed retained root / owner filter) ⇒ false. The journal is conversation-granular with NO node
   ids (A: `affectedNodeIds` is always None), so node/closure intersection is impossible today —
   this is WHY activity is safe via "not projected" (not via a closure proof).

3. **`GET /dark-forest/m2-routing-metrics` (new loopback endpoint, `M2RoutingMetrics`):** a
   SEPARATE internal counter group — the 24 public `m2-metrics` keys stay BYTE-IDENTICAL (precedent:
   `windowFlightJoinsForTests` is deliberately NOT part of `snapshotJson`). Exact numeric-only
   keys: `routingDecisions, routingSkips, routingRefreshes, windowReadsAvoided,
   journalProofQueries, windowReads, forcedRefreshes, readWaitCount, readWaitNanos,
   windowReadNanos`. Invariants (hold by construction — DERIVED, never independently bumped):
   `routingDecisions == routingSkips + routingRefreshes`; `windowReadsAvoided == routingSkips`
   (a skip avoids a LOGICAL subscription refresh, NOT a pre-coalescing physical DB call).
   `windowReads`/`windowReadNanos` count ACTUAL `store.window` executions (singleflight leader,
   baseline, root probes); `readWaitCount`/`readWaitNanos` aggregate read-PERMIT waits (monotonic
   nanos sum + count); `journalProofQueries` counts the watcher's proof queries — ONCE per
   ADVANCING atomic attempt (the watcher's single atomic `routingUpdate` read; non-advancing /
   regressed / coverage-only iterations NEVER count — no fake counts); `forcedRefreshes` counts the
   CLOCK-driven forced path (NEVER skip-routed). Known path: a
   wrong method answers 405 via the `isKnownPath` branch. No ids/payloads/heads ride the endpoint.

### Routing wiring (M2Session)

- **INDEPENDENT eval cursor:** `M2WindowSlot.journalEvalHead` — the DB head at which the slot's
  view was last EVALUATED, advanced on EVERY real read (baseline, forward refresh, no-op) AND on a
  skip. `lastThrough` stays the honest client-delivered watermark (advanced ONLY on a real patch).
  A skip advances `journalEvalHead` to the proven `throughHead` WITHOUT touching `lastThrough`,
  WITHOUT emitting any patch/ACK, and WITHOUT changing any client-visible counter/credit/hint.
- **Signal gate** (`onWindowSignalFresh`) now gates on `journalEvalHead` (NOT `lastThrough`); the
  regression guard (`onWindowSignal`) checks `head < journalEvalHead` TOO (a stale sampler that
  slipped past is verified fresh / reset, never refreshed on a stale head). `signal.head >
  journalEvalHead` ⇒ `routeOrRefresh`: filter the shared suffix proof to the slot's interval
  (in-memory), call `canSkip`; skip ⇒ advance ONLY the eval cursor (atomic identity + eval-cursor
  re-check inside the update) + `routingSkip()`; otherwise `refreshWindowSlot(forced = false)` +
  `routingRefresh()`. If the eval cursor lags beyond the suffix window the filtered slice no longer
  starts at `afterHead + 1`, `canSkip` rejects it, and the slot refreshes (re-anchoring the
  cursor) — pruning before the active sub conservatively suppresses skips.
- **Forced-clock path** (`onProjectionTick`) is NEVER skip-routed (timer-driven staleness is not
  journal-provable) and counts `forcedRefreshes`. History / revoke / purge are untouched.
- **Counters:** `withReads` records `recordReadWait`; `readWindowThrottled` times the actual
  `store.window` (`recordWindowRead`); the watcher counts `journalProofQuery` ONCE per advancing
  atomic attempt (the single atomic `routingUpdate` read; no fake counts).

### Test changes (M2ProtocolSpec — C-owned)

- **Tick-lock regression check in ACTUAL RECEIVE ORDER:** the base-contiguity assertion no longer
  `.sorted` — bases must be contiguous from zero AS RECEIVED (0, 1, ..., n-1 in arrival order), so
  an out-of-order or duplicated-base emission (a reordering buffer) can no longer hide.
- **NEW endpoint test:** `GET /dark-forest/m2-routing-metrics` returns 200 with EXACTLY the 10
  fixed keys, every value numeric (NO sensitive data), the two consistency invariants hold, and the
  public `m2-metrics` endpoint is UNTOUCHED (still exactly 24 keys).
- **NOT added here (dependency):** a LIVE skip/refresh protocol test requires a store that
  implements `journalRange` — `M2TestForest` is D-RESERVED, and the default store returns `None`
  (no proof ⇒ never skips). D owns `M2InvalidationSpec.scala` (the pure `canSkip` matrix) +
  `M2TestForest.scala` (the `journalRange` test double); the live skip test lands with D's spec.

### Caveats / open items

- The mirror references A's `journalRange` (not yet in the REAL `ForestReadStore`) ⇒ the seam is
  the isolated compile risk.
- "aggregate defer" is read conservatively as "Aggregate stage NEVER skips" (activity AND
  claim/release); a one-line change if the coordinator disagrees.
- Whether routing IMPROVES A/B p95 is a MEASUREMENT question (counters FIRST); the coordinator
  decides keep-vs-retire after F's harness consumption.
- The 24 public m2-metrics keys, the Hub API, and every existing assertion are UNCHANGED.
- D-RESERVED: `M2InvalidationSpec.scala` + `M2TestForest.scala` are NOT touched by this slot.
- Files staged in the mirror: `M2Invalidation.scala` (NEW), `M2RoutingMetrics.scala` (NEW),
  `M2CoreBridge.scala`, `M2Runtime.scala`, `M2SessionState.scala`, `M2Session.scala`,
  `ServerApp.scala`, `M2ProtocolSpec.scala`, `m2-contract.md`. Baseline backups under
  `target/verification/m2-C-invalidation-1212/baseline/` are NOT edited; hashes are recorded in the
  slot report.

## Slot m2-C-invalidation-1212 — stamp axis, fail-closed hardening, skip guards

> This section refines the statements above it. The mirror COMPILES ONLY after A lands the stamp
> API (see Dependencies).

### Compile-risk fix + `canSkip` hardened to the REAL core validator

- **Compile risk FIXED.** The watcher's proof branch is `case Right(proof) =>` where `proof` is
  ALREADY `Option[List[JournalEntry]]` (the `journalRange` result carried through `.attempt`) — it
  is NEVER re-wrapped in `Some(...)`. (`M2Runtime.watcherSampleFiber`.)
- **`canSkip` now delegates interval validation to the REAL core `JournalRangeProof.prove`** and
  requires a STRICTLY-POSITIVE bounded exact interval: `Some(Nil)` (the only empty case,
  `throughHead == afterHead`) is REJECTED — an empty / inverted / negative-`afterHead` /
  near-`Long.MaxValue` / oversize / hole / overrun / underrun / wrong-forest slice is UNKNOWN ⇒
  `false`. (An EMPTY interval is NOT a skip — empty ⇒ `false`.)
- **Per-entry validation hardened:** non-negative `revBefore`/`revAfter`; the +1 claim/release step
  is computed by SUBTRACTION (`revAfter - revBefore == 1L`, overflow-safe); non-blank canonical
  ids/owners (`value.trim.nonEmpty`); `claim` leaves a non-blank `ownerAfter`, `release` leaves it
  empty; and a retained root MISSING its conversation (`claim.isDefined && conversation.isEmpty`)
  makes the retained-root set incomplete ⇒ an "offscreen" claim FAILS CLOSED. `stage == Aggregate`
  is ALWAYS `false` (unchanged interpretation).
- **No stale scratch headers:** `M2Invalidation.scala` / `M2RoutingMetrics.scala` carry production
  headers (the scratch "PRIVATE MIRROR — scratch ONLY" wording is removed).

### The STAMP axis (A/C/D FIXED safety API)

A skip must satisfy TWO independent "unchanged" axes — the JOURNAL interval (`canSkip`) AND the
global-invalidation STAMP (`stampsAgree`). ANY doubt on EITHER ⇒ refresh.

- **`core/Reads.scala` (A's dependency, NOT authored here):** `final case class
  RoutingStamp(viewEpoch: Long, claimWrites: Long)`; `WindowPage.routingStamp:
  Option[RoutingStamp] = None` (NEVER on the wire snapshot); `ForestReadStore.routingSample
  (forestId): (Long, Long, Option[RoutingStamp])` defaulting to `(head, journalCoverage, None)`,
  overridden by PgStore with ONE atomic SQL. `viewEpoch` is bumped on grants / visibility / all
  topology / pruning; `claimWrites` atomically counts affected claim rows INCLUDING unjournaled
  writes.
- **`M2CoreBridge.routingSample(store, forestId)`** is the single seam (head/coverage/stamp are
  consistent BY CONSTRUCTION — one `store.routingSample` call). `M2BlockingPool.sample` uses it.
- **`M2CoreBridge.routingUpdate(store, forestId, previousHead, suffixHeads)`** (A's post-QUICK2
  addition) is the watcher's PRIMARY path: ONE atomic store read returns `(head, coverage, stamp)`
  AND the bounded validated suffix proof for `(max(0, head - suffixHeads), head]` WHEN the head
  ADVANCES over `previousHead` (else `proof = None`). It REPLACES the former THREE separate calls
  (sample + journalRange proof + bracket sample) per advancing head — the bracket race-guard is
  unnecessary on the atomic path (head/coverage/stamp/proof agree BY CONSTRUCTION). The watcher
  RE-CHECKS the suffix proof with [[JournalRangeProof.prove]] (exact ordered, forest, heads,
  validity) before publishing; an absent or invalid proof degrades to a safe no-proof refresh and
  is NEVER cached/reused after a change. `None` (store default) = unsupported ⇒ the watcher retains
  the legacy sample + proof + BRACKET path unchanged (bracket behaviour preserved).
- **`M2ForestSignal` gains `stamp: Option[RoutingStamp] = None`.** The watcher's change detection is
  on the TRIPLE `(head, coverage, stamp)`: a STAMP-ONLY move (head+coverage unchanged) republishes
  WITHOUT a stale proof (and without a re-query) carrying the fresh stamp; an identical triple never
  spins. A regressed head publishes WITHOUT a proof and WITHOUT a proof query (the session's
  regression guard owns it).
- **`M2WindowSlot.slotStamp: Option[RoutingStamp]`** records the slot's last ADOPTED stamp from the
  ACTUAL `WindowPage.routingStamp` on EVERY adopted read — baseline install, forward no-op, and
  emitted patch alike (NEVER from the lagging signal). A skip adopts the FRESH `signal.stamp`.
- **`M2Invalidation.stampsAgree(slotStamp, currentStamp, entries): Boolean` (PURE helper):** TRUE only
  if BOTH stamps are present and non-negative, `viewEpoch` is IDENTICAL, and the `claimWrites` delta
  EXACTLY equals the number of well-formed `claim`+`release` entries in the verified interval. A
  `viewEpoch` mismatch (a global invalidation) or a delta mismatch (an unjournaled claim write the
  journal proof cannot see) ⇒ `false` (never skip).
- **`routeOrRefresh` requires `canSkip && stampsAgree && sessionLive`** before the atomic skip. A
  stamp-only move at the same head/coverage is routed to `routeOrRefresh`, whose interval is EMPTY
  (`throughHead == afterHead`) so it can NEVER skip — the refresh re-reads (fresh auth) +
  covers-checks (a journal-prune coverage gap resets it). A stale published stamp behind a newer
  read simply fails `stampsAgree` ⇒ refresh (no spin, no false journal-gap).
- **Singleflight sharing is keyed on the dependency stamp** (the earlier "safe WITHOUT re-keying"
  justification is WITHDRAWN): `WindowReadKey` carries the actor, forest, the ENTIRE `WindowRequest`
  (incl. predicates), `signalHead`, the FULL canonical authorization scope (workspaces + grants), AND
  the CHECKED signal's `stamp: Option[RoutingStamp]`. An unjournaled hide / claim / grant at the SAME
  head changes the stamp ⇒ a DIFFERENT key ⇒ never shared (a same-head read joining a stale leader's
  flight would adopt a page from the wrong epoch). `None` shares ONLY with `None`. Two reads share a
  flight ONLY under an identical actor + scope + request + head + stamp.

### Delivered watermark + skip guards

- **`lastThrough` (the honest delivered watermark) is advanced ONLY by an emitted patch or the
  baseline.** The forward NO-OP branch no longer advances it (it advances `journalEvalHead` + adopts
  fresh coverage/stamp, but delivers nothing). A skip touches NO client credit / `projCounter` /
  `lastThrough`. `journalEvalHead` stays INDEPENDENT of `page.head`. Covers stays strict:
  `m2CoverageClass(page.head, lastThrough)` now covers the WHOLE forward range from the delivered
  watermark to the real patch (delivered-through → patch), never regressing the eval cursor.
- **Skip guards in `routeOrRefresh` (all fail closed):**
  - the ATOMIC skip re-checks the LIVE slot inside `state.modify` — not purged, not
    `snapshotPending`, NOT `probeDelayed` (no delayed probe), the TOP-skip hint guard
    (`anchor.isEmpty || newRootsHighWater.isDefined` — top slots carry no key by design; see the
    top-skip correction below), `!shuttingDown`, `!scopeUncertain`, eval cursor unchanged, slot
    stamp unchanged; a captured stale slot (purged/superseded) simply fails the re-check ⇒ refresh.
  - `routingSkip()` is bumped ONLY AFTER the state actually installed (`state.modify` returns
    `applied`); a non-installed skip bumps `routingRefresh()` instead.
  - `sessionExpiry` is checked NOW (an expired session never skips — `revalidateGate` owns the
    purge + terminate); a lost scope purges the slot ⇒ the live re-check fails.
  - the predicates argument is the ACTUAL request's predicate set: `canSkip` receives
    `M2Records.toWindowRequest(slot.extended).predicates` (the constructed extended request IS the
    read the skip stands in for) — never a hard-coded set.
  - the FORCED-clock path (`onProjectionTick`) is NEVER skip-routed and counts `forcedRefreshes`;
    a transient proof/store failure publishes WITHOUT proof (every socket refreshes); a journal gap
    still resets — never masked.
  - `M2RoutingMetrics` stays NUMERIC-ONLY (no ids/payloads/session material) on the synthetic-only
    loopback route; the 10 keys are unchanged; time metrics use the ACTUAL permit/read boundaries
    (`readWaitNanos` = read-permit acquisition wait; `windowReadNanos` = actual `store.window`
    execution inside the permits).

### Test changes (M2ProtocolSpec — C-owned)

- **`the CLOCK-driven forced refresh is NEVER skip-routed`** — a claim-badge mutation with NO journal
  row / NO head advance is visible only to the clock tick; the emitted stale-badge patch is the
  barrier, then `forcedRefreshes >= 1` while `routingSkips == 0` (and derived `windowReadsAvoided ==
  0`) — POSITIVE evidence the forced axis never skips.
- **`a forward head advance NEVER skips without a positive journal proof AND a matching stamp`** — one
  commit advances the head; the watcher queries the shared proof (`journalProofQueries >= 1`); the
  default store has NO `journalRange`/stamp, so the slot refreshes (`routingRefreshes >= 1`) and
  `routingSkips == 0`.
- **`stampsAgree is a PURE fail-closed stamp comparison`** — viewEpoch identity + exact claimWrites
  delta: agree on identical epoch + matching delta; disagree on a viewEpoch bump, a delta mismatch
  (unjournaled claim write), either stamp missing, negative counters; an empty interval / a
  non-claim entry contributes 0 to the expected delta.
- **STILL requiring D / the stamp API (reported, NOT added as vacuous tests):** the LIVE delayed /
  authorization / generation / coverage skip-GUARD matrix needs a store that implements
  `journalRange` + `routingSample` — `M2TestForest` is D-RESERVED and the default store returns
  `None`/no stamp, so skips can never fire in tests yet. D owns `M2InvalidationSpec.scala` (the pure
  `canSkip` + `stampsAgree` matrix) + the `M2TestForest` doubles; the two-users-disjoint-ranges +
  concurrent-updates PARITY test (plan §8.4) gates enabling skips.

### Dependencies / caveats

- **COMPILE GATE (A):** the mirror references `RoutingStamp`, `WindowPage.routingStamp`,
  `ForestReadStore.routingSample`, and `ForestReadStore.journalRange` — NONE exist in the REAL core
  yet (A landed `journalRange` offline-green 149; the stamp API is still being prepared by A).
  Until A lands them, `M2CoreBridge` / `M2Runtime` / `M2SessionState` / `M2Session` /
  `M2ProtocolSpec` (stampsAgree test) do NOT compile. This is the single isolated gate.
- STATIC-ONLY: nothing here is compiled, run, or integrated; the REAL tree is verified untouched.
- "aggregate defer" is still read conservatively as "Aggregate stage NEVER skips"; a one-line change
  if the coordinator disagrees.
- The 24 public m2-metrics keys, the 10 routing keys, the Hub API, and every pre-existing assertion
  are UNCHANGED. D-RESERVED files (`M2InvalidationSpec.scala`, `M2TestForest.scala`) are NOT touched.
## Slot m2-C-invalidation-1212 — revalidation gating, lifecycle safety, stale-page guards

### Revalidation / expiry gating

- **Gates FIRST on every path.** `sessionGates` (cheap CLOSED/expiry guard + the scope
  determination) runs BEFORE slot processing in `onWatch`, `onHistory`, `onSignalTick` and
  `onProjectionTick` — the slot list is read from the state AFTER the gates succeed (a list
  captured before the gates would be stale: revalidation may have purged or adopted). An
  expired / uncertain / lost-progress session makes NO progress, including LATE data.
- **Expiry checked NOW** on EVERY gate call (`revalidateGate`) — never throttled by the
  revalidation interval, signal / forced / idle paths alike. Expired ⇒ purge + terminate.
- **The epoch gate is REAL (not merely passed through).** `revalidateGate(forced, triggerEpoch)`
  forces a real workspace/grants determination on ANY of: the caller forces; the session is
  `scopeUncertain`; the trigger epoch DIFFERS from the recorded `scopeEpochChecked` (an ABSENT
  recorded epoch is a mismatch too, so the first checked signal always verifies — SAME-HEAD stamp
  moves included); or the revalidation interval expired. The signal paths and `sessionGates`
  (watch/history) pass the CURRENT published signal's `viewEpoch` as `triggerEpoch` (never a
  hard-coded `None`), and the ticks pass the SAME checked signal through to the slot handlers (a
  handler that re-fetched would act on an UNCHECKED newer signal — a newer signal is re-seen by
  the next sweep and gated THERE; the regression-verification path re-gates the fresh sample
  before proceeding). The recorded epoch (`scopeEpochChecked`) is updated ONLY on success and ONLY
  when a trigger epoch is defined — an interval/idle check never clobbers the epoch axis. The
  initial-handshake vs snapshot race is covered: the first determination compares against the
  handshake scope; a scope that moved is caught by the next forced/interval check (the store
  remains the per-read authority).
- **A FAILED check is never a success.** `doScopeCheck`: the auth clock (`grantsCheckedAt`) and
  the recorded epoch are stamped ONLY on a successful check. A failed query marks the session
  `scopeUncertain` (no skip, no emission until a check succeeds) and leaves everything retriable
  (the next gate/sweep retries — a stale auth result can never be mistaken for a fresh one).
  A lost-scope revocation purges BOTH slots and clears uncertainty (the scope IS verified — as
  lost).
- **Atomic guard includes `shuttingDown`** (skip atomicity) and **`stillCurrentWindow` requires
  `!shuttingDown`** — a worker handle never installs/emits after shutdown began or after slot
  replacement. (installSnapshot's `state.update` is NOT separately restructured: shutdown and
  revocation purge clear the slot ATOMICALLY (`window = None`), so a post-shutdown install is
  structurally a no-op.)

### Lifecycle safety (cancellation, registration, gauge accounting)

- **Cancellation-safe fiber registration.** `runSnapshotFiber` / `runHistoryFiber` / the poller +
  watchdog in `startPoller` launch the worker, then register its handle inside ONE `IO.uncancelable`
  step via `state.modify` ONLY while `!shuttingDown` AND (for the slot workers) the target slot is
  still the current, non-purged one. A REJECTED registration cancels the launched fiber FROM THE
  PARENT (never self-await) — a started fiber is never left unregistered/orphaned, and a worker
  handle never installs after shutdown/finalize or slot replacement. Worker liveness is checked
  before start (the gates), after the read await, and before every emit (`stillCurrentWindow` /
  `stillCurrentHistory` / `updateWindowIfCurrent`).
- **Supersede is ONE uncancelable block (mutation AND owed follow-up).** `onWatch` / `onHistory`
  run [old-fiber cancel → slot flip → owed discharge] inside ONE `IO.uncancelable` (a cancellation
  can never split the flip from its owed cleanup). The first-install gauge increment is derived
  from the ACTUAL pre-flip state INSIDE the `state.modify` (not an earlier read) and is ALWAYS owed
  exactly once on a first install — even when a concurrent revocation purge captured the slot and
  owes its OWN decrement (both execute; neither is skipped, so the gauge can never leak or
  undercount). The earlier `installedLive` re-read that gated the increment is REMOVED (it could
  skip the increment after a purge's decrement and undercount). `onUnwatch` likewise runs its
  removal mutation AND its owed cleanup (cancel, queued drop, credit release, gauge decrement) in
  ONE uncancelable block. `accessRevokedPurge` runs its entire post-purge chain (fiber cancels,
  queued drops for BOTH slots BEFORE the resets, gauge decrements) in ONE uncancelable block. No
  handler self-cancels (purge cancels LAST; workers terminate on `takeWhile`).

### WindowReadKey stamp + watcher proof bracket + stale-page guards

- **`WindowReadKey` carries the dependency stamp** (trailing `stamp: Option[RoutingStamp] =
  None`); `windowReadCoalesced` passes the CHECKED signal's stamp. The earlier "same head ⇒
  same key" justification is WITHDRAWN: an unjournaled hide / claim / grant at the SAME head
  changes the stamp, and a same-head read joining a stale leader's flight would adopt a page
  from the wrong epoch. `None` shares ONLY with `None` — never blindly across stamp presence.
- **Watcher proof bracket.** The watcher samples `(head, coverage, stamp)`, queries
  `journalRange`, then takes ONE MORE shared `routingSample`. The proof is kept ONLY when the
  bracketing sample reports the IDENTICAL head AND stamp (an unjournaled journal
  UPDATE/DELETE between the samples could have changed the proof contents); otherwise the proof
  is DROPPED and the LATEST sample is published WITHOUT proof (every socket refreshes; the next
  sweep re-proves — never a per-socket query storm). Metrics still count the real proof queries.
- **Stale-page guards in `refreshWindowSlot`.** A page whose OWN stamp epoch DIFFERS from the
  CHECKED signal's ⇒ a forced REAL authorization determination against the ACTUAL PAGE epoch
  (not the stale signal) BEFORE any adoption/emission (lost/uncertain ⇒ NO emission this tick;
  the next wake retries — a refresh whose page epoch changed never emits without authorization).
  A page whose epoch is BEHIND the checked/published epoch ⇒ an OLDER page that is NEVER emitted
  (the next sweep re-reads the current world). A page lagging the eval cursor ⇒ discarded as a
  stale coalesced page (never a false regression reset). Delivery stays separate from eval;
  forward coverage over delivered→page is unchanged.

### Top-skip guard + actual predicates + retained-root rule

- **TOP-skip guard fixed.** TOP requests (`params.anchor = None`) NEVER carry a
  `newRootsHighWater` (by design: no hint requested; `offscreenNewRoots` yields zero), so the
  old guard blocked EVERY top skip. The atomic skip guard is now
  `(w.params.anchor.isEmpty || w.newRootsHighWater.isDefined)`: top slots skip without a key;
  anchor-carrying (deep) slots skip ONLY with an ANCHORED key; a pending/delayed probe NEVER
  skips (uncertain anchoring). The atomic guard also re-checks `!s.shuttingDown` and
  `!s.scopeUncertain` against the LIVE slot.
- **Actual request predicates.** `canSkip` now receives
  `M2Records.toWindowRequest(slot.extended).predicates` — the ACTUAL request's predicate set
  (the constructed extended request IS the read the skip stands in for), not a hard-coded set.
- **`M2Invalidation` hardening.** EXACT canonical ids: non-empty AND trimmed == original
  (non-blank-but-padded fails closed). RETAINED-ROOT RULE: a retained record counts as a root
  candidate when `depth == 0` OR it carries a claim badge; ANY untrusted such root (non-canonical
  id, missing/non-canonical conversation, non-canonical claim owner) poisons the WHOLE set ⇒
  claim/release NEVER skip. An `activity` owner, WHEN PRESENT, must itself be canonical.
  Aggregate NEVER skips (unchanged interpretation).
- **Physical read accounting.** `windowReads` + elapsed time are recorded INSIDE the blocking
  task around the ACTUAL `readStore.window` call, for BOTH outcomes (a failed physical read
  still cost an attempt) — NO pool-queue / permit time contaminates the sum (permit waits ride
  the SEPARATE `readWait` axis). The 24 public m2-metrics fields and the 10 routing keys are
  UNCHANGED; routing counters stay on the separate loopback route.

### Test changes (M2ProtocolSpec — C-owned)

- `singleflight: reads under DIFFERENT dependency stamps are never shared (same head, same
  request)` — viewEpoch-moved / claimWrites-moved / unstamped variants all read independently
  (joins 0): the disjointness the withdrawn "same head ⇒ same key" justification missed.
- `singleflight: reads under the IDENTICAL dependency stamp DO share one flight` — positive
  control (stamp equality still coalesces; the DETERMINISTIC `awaitJoins` barrier, never a sleep).
- `live SAME-HEAD scope loss purges BOTH slots` — uses D's `M2TestForest(authoritativeStamps =
  true)` store (so `revokeRead` BUMPS `viewEpoch` at the SAME head — an unjournaled authorization
  change) with `revalidateMs` DELIBERATELY LONGER than every await bound: the interval path is
  DEAD, so the revocation can ONLY be caught by the epoch-forced gate (triggerEpoch ≠ recorded
  epoch) — the interval bypass is impossible by construction. Window + history live ⇒ BOTH
  `accessRevoked` resets, queued content dropped, nothing stays visible.
- `a FAILED revalidation leaves the session uncertain` — failure-injection reads wrapper with a
  DETERMINISTIC failed-call counter (`M2TestSupport.withM2Server` gained an ADDITIVE defaulted
  `readsOverride: Option[ForestReads]` parameter; every existing call site is unchanged): the test
  WAITS (bounded check-first poll) for the ACTUAL failed call to land — never a timing assumption —
  then a commit to an EXISTING authorized oak conversation makes NO progress while the check keeps
  failing AND the gate RETRIES (the counter rises). Once the failure clears, a successful check
  restores progress and the pending change is delivered as REAL data (a non-empty patch) — the
  POSITIVE evidence the silence was the gate, not a dead session.
- TOP-skip EVIDENCE (live skip firing) is D-GATED: it needs the `M2TestForest` stamp/`journalRange`
  doubles (D's opt-in `authoritativeStamps` interface) — NOT added here (no vacuous tests; the
  skip-guard matrix is D's). The pure stamp matrix already lives in the `stampsAgree` test.

### Dependencies / known limits

- **COMPILE GATE (A)**: `RoutingStamp` / `WindowPage.routingStamp` /
  `ForestReadStore.routingSample` must land in the REAL core. A's `routingSample` HAS a safe
  default `(head, coverage, None)` — an un-upgraded `M2TestForest` compiles as-is and stamp=None
  means NEVER skip (fail-safe), so the build gate does NOT additionally require D.
- The live skip-guard matrix (delayed / authorization / generation / coverage / top-skip) turns
  on only with D's `authoritativeStamps` doubles + D's parity gate (plan §8.4).
- `installSnapshot`'s `state.update` is not separately restructured with a `shuttingDown` guard
  (shutdown/purge clear the slot atomically ⇒ post-shutdown install is structurally a no-op);
  `stillCurrentWindow` carries the explicit `!shuttingDown` guard for emission/send gating.
- `(authorized, coverageOutcome).tupled` in `refreshWindowSlot` runs the covers read even when the
  forced authorization fails (rare race; one wasted throttled read); a short-circuit alternative
  would re-indent the whole emit block.
- The 24 public m2-metrics keys, the 10 routing keys, the Hub API, and every pre-existing
  assertion are UNCHANGED. D-RESERVED files (`M2InvalidationSpec.scala`, `M2TestForest.scala`) are
  NOT touched.

## Slot C POST-QUICK2 iteration 2 — combined page+coverage live read + watcher stamp admission

### A's additive core API (lands independently; this mirror authors against it)
- `final case class WindowCoverage(forestId: ForestId, afterHead: Long, throughHead: Long, covered: Boolean)` (top level).
- `WindowPage.coverageProof: Option[WindowCoverage] = None` (TRAILING field; NEVER a wire field — the wire layer enumerates its own frames).
- `ForestReadStore.windowWithCoverage(actor, forestId, request, afterHead): WindowPage = window(actor, forestId, request)` (default). PgStore overrides: it pays the EXACT actual DB covers check for `(afterHead, page.head]` on EVERY forward live read, INSIDE the identical repeatable-read page snapshot. Default `None` coverageProof ⇒ the caller pays the authoritative separate covers read.
- **LIVE refresh ONLY (incl. forced).** Initial snapshots (baseline), root probes, history/resolve and revalidation keep the plain `window` read.

### Combined live read + coverage trust (M2Session)
- `readWindowThrottled(params, coverageAfter: Option[Long] = None)`: `Some(afterHead)` ⇒ `M2CoreBridge.windowWithCoverage(...)`; `None` ⇒ plain `window`. The physical-read timing ENCOMPASSES the actual store call (the covers check included). Baseline (`runSnapshot`) and root probes pass `None` (unchanged).
- `windowReadCoalesced` supplies `Some(slot.lastThrough)` as BOTH the singleflight key's NEW trailing `coverageAfter` dimension AND the read's coverage cursor; every other key dimension (actor/forest/request/signalHead/scope/stamp) is preserved. Reads with DIFFERENT cursors are NEVER shared (their coverage proofs differ); `None` (baseline/probe) shares as before.
- `M2CoverageClass` classification is UNCHANGED (Empty⇒true, Regressed⇒false, Forward⇒trust-or-pay).
- **`M2Session.trustedCoverageVerdict(page, sessionForestId, lastThrough): Option[Boolean]`** (PURE, fail-closed): `Some(covered)` ONLY when session forest == page forest == proof forest AND `lastThrough >= 0` AND `proof.afterHead == lastThrough` AND `proof.throughHead == page.head` AND a VALID present page stamp (`M2Runtime.validRoutingStamp`). `None` (absent / malformed / mismatched / unknown stamp) ⇒ the Forward branch pays the authoritative separate `coversThrottled` read — a malformed proof is NEVER construed as covered. A correctly scoped FALSE proof FAILS CLOSED (`Some(false)` ⇒ `journalGapReset`). The eval head is NEVER substituted. Stamps and coverage are NOT authorization: the independent `authorized` (post-await re-fetch + lagsStamp) and `windowEligiblePostRead` gates apply unchanged.
- **INTERPRETATION FLAGGED:** "valid stamp" is read as the PAGE's stamp (`page.routingStamp`, the same snapshot as the coverage proof). If the checked SIGNAL's stamp is intended instead, this is a one-line change at the trust gate.

### Watcher stamp admission (M2Runtime)
- The atomic skip proof is ADMITTED onto the signal ONLY under a VALID PRESENT NON-NEGATIVE stamp (`M2Runtime.validRoutingStamp`: `Some` with `viewEpoch >= 0 && claimWrites >= 0`); an unknown/invalid stamp publishes WITHOUT the proof (no stale-metadata overclaim). An admitted proof is still RE-CHECKED by `JournalRangeProof.prove`. `journalProofQueries` STILL counts once per advancing atomic attempt (the SQL proof read happened regardless of admission).

### Covers coalescing — REJECTED (notes corrected)
Independent in-flight covers coalescing is REJECTED: it is NOT self-correcting. Once a patch advances `lastThrough` past a range, a missed pruned row in that range can NEVER be rechecked (future covers ranges start above the advanced cursor). The combined page+coverage read replaces it: page and coverage are consistent BY CONSTRUCTION (one snapshot), with NO caching and NO skipped forward proof.

### Tests (M2ProtocolSpec — additive; D owns the separate integration pair)
- Two TEST-TITLE-ONLY corrections avoid `verify_names(d)` false positives (confirmed in build-run2.log + XML): the generations test now says "have no effect" (was "ignored"); the covers test now says "unnecessary" (was "SKIPPED"). No new title contains "ignored"/"skipped" (case-insensitive). Every existing test body and assertion is PRESERVED.
- Additive: `singleflight: IDENTICAL coverageAfter cursors coalesce to ONE store read`; `singleflight: DIFFERENT coverageAfter cursors are DIFFERENT flights (never shared)`; `coverage trust gate: ...` (exact true/false, malformed forest/through/after, negative cursor, unknown stamp, missing).
- Coverage-proof-PRESENT behavior through the FULL refresh path requires a store that returns `coverageProof`; `M2TestForest` is `final` and does not override `windowWithCoverage`, so the end-to-end exact/malformed integration lands with D's separate integration pair. The pure trust-gate decisions are unit-tested above; the missing-proof fallback through the refresh path is exercised by the existing Forward-refresh tests (`M2TestForest` always yields `coverageProof = None`).

### Risks (reported, NOT asserted as run)
- Depends on A's unlanded core API (`WindowCoverage` / `coverageProof` / `windowWithCoverage`); this mirror will NOT compile until A lands it (same posture as iteration 1's `routingUpdate`). No build was run (static-only).
- The "valid stamp" interpretation (page vs signal stamp) is flagged above.
- `coverageAfter` in the singleflight key REDUCES cross-cursor window coalescing (intended: coverage is per-cursor); same-cursor collisions still coalesce.

## Slot C POST-QUICK2 iteration 3 — tick-gate serialization (drop → bounded semaphore)

### Defect + fix
The poller's `withTickLock` DROPPED a wake (discrete signal / sweep / forced clock tick) arriving while a refresh ran (`tickBusy: Ref[IO,Boolean]` → `case false => IO.unit`), deferring it to the ~`windowPollMs` sweep — a forced tick published behind a held refresh never started work until another publication or the sweep. `tickBusy` is REPLACED by `tickGate: cats.effect.std.Semaphore[IO](1L)`; `withTickLock(action: => IO[Unit]) = tickGate.permit.use(_ => IO.defer(action))` (BY-NAME) — a wake finding the gate held WAITS (serialized behind at most ONE outstanding branch — a bound on OUTSTANDING BRANCHES, NOT a wall-clock wait bound: how long a waiter waits depends on the holder's store work) then runs, body constructed LAZILY (by-name + `IO.defer`) with its `state` / `currentSignal` / `revalidateGate` (authorization) reads taken AFTER (under) the permit. The THREE refresh-producing branches (signalBus→onSignalTick, sweep→onSignalTick, tickBus→onProjectionTick) serialize on the ONE gate, each keeping its SINGLE existing `evalMap` (one outstanding eval per branch); NO new fiber / queue / poll, NO recursive spin. Signals COALESCE TO LATEST via the SignallingRef (each waiting wake reads `runtime.currentSignal` after the permit); the sweep stays a cheap SAFETY NET (delivery no longer DEPENDS on it). The idle branch (`onIdleTick`) + stall watchdog do NOT take the gate (independent). Cancellation-safe (a waiter cancelled pre-acquisition takes NO permit; released on exit / error / cancel — no leaked lock); no deadlock (no re-entrant acquisition; lock order tickGate → authGate / readPermits has no reverse path).

### `tryPermit` NOT used
There is NO compiled precedent for `tryPermit` in the repo and the CE3 `Semaphore` syntax is NOT certain (the task conditions it on certainty). The sweep uses the regular permit — it stays cheap on idle because no refresh is running then (slots skip the DB read on an unchanged signal).

### Stale comments corrected
- `WindowReadKey.coverageAfter` doc: baseline + root probes NEVER share — they call `readWindowThrottled` DIRECTLY and bypass the singleflight entirely; only the LIVE refresh supplies a cursor.
- `windowSingleFlight` "INDEPENDENT PER-SLOT GATES": the journal-gap `covers` proof is NO LONGER an unconditional separate read — a shared page's atomic `coverageProof` is valid for every sharer (same `coverageAfter` cursor = same snapshot); a separate `covers` read is paid ONLY when the proof is absent / malformed / mismatched. Per-slot generation / coverage / auth decisions stay INDEPENDENT.
- Coverage trust-gate stamp (RESOLVED): the trust gate's "valid stamp" check reads the PAGE's `routingStamp` — AUTHORITATIVE (the same snapshot as the coverage proof); iteration 2's page-vs-signal flag resolves to the PAGE stamp (not the signal's).

### Test (M2ProtocolSpec — additive; the concurrent tick-lock test is PRESERVED)
`tick gate: a claim signal published behind a held FORCED read is SERIALIZED — ...`: holds a FORCED (clock) read at PostCapture (driven via the test runtime's `tickBus`), publishes a REAL journalled claim behind the held gate (a bounded `signalBus.head` check-first barrier proves pre-release publication), releases STRICTLY inside the gate's real 5s hold (asserted post-release together with `claimHead > headBefore`), and inspects the FIRST UNFILTERED frame: it MUST BE the claim patch with EXACT slot `w` / generation `1` / base `0` / next `1` / `through` == the ACTUAL claim head / a real rev-8 owner-ana `Claim` op, then a byte-EXACT ACK with a bounded `ackBytes` delta and NO `ackMismatch` — all BEFORE the very long (60s) sweep / next clock tick; an UNEXPECTED first frame FAILS. `ackBase` is read AFTER the awaited Claimed Result (same-socket ordering guarantees openWindow's baseline ACKs are already processed — no late baseline bytes in the delta). Bounded check-first barriers only — no sleep-as-proof.

### Honest limitations
- RESIDUAL RACE (test POWER, not correctness): the "catches the OLD drop-behavior" property holds with HIGH probability, not certainty — the claim's wake must reach the gate before the test releases it. With the FIX the test is NOT flaky (the queued wake delivers the patch regardless of the exact firing instant). A fully deterministic "wake is blocked" observable would require a new test-only counter (excluded: "no extra counters", keep compact) or a sleep (excluded: no sleep-as-proof).
- `patch+ACK` is interpreted as: strict +1-counter patch + a byte-exact client ACK (`Applied`) + NO reset + connection open; server-side strict-ACK ledger acceptance is not directly observable from the client.
- No build was run (static-only). A's core API (`WindowCoverage` / `coverageProof` / `windowWithCoverage` / `RoutingUpdate` / `routingUpdate`) AND D's invalidation/forest pair are now INTEGRATED in the REAL tree — the iteration 1/2 "will NOT compile until A lands it" blocker is RESOLVED. D owns the first exclusive regression build (post-release).

## Slot C m2-C-watch-1654 — per-runtime RoutingWatch handle (removes per-wait / per-update connection churn)

### Diagnostic base (quick3 UNCHANGED, 10x — NO causal inference drawn)
Subscription 80/80, skips ~98%, six visibility p95 failures still 276–288ms vs 250. Across 12 HOST actions send→result 65–120ms, send→matching remote patch receipt 190–288ms. These are unchanged diagnostics; this slot draws NO causal conclusion from them. The observable server-side fact targeted here: PostgreSQL RE-OPENS a connection PER watcher wait (`awaitJournalChange`) AND AGAIN PER atomic `routingUpdate`.

### Goal — minimal churn removal (NO general pool)
Route ONLY the sampler's `routingUpdate` + `awaitJournalChange` through ONE lightweight forest-bound handle per M2Runtime so a watcher wait and an atomic update REUSE a single dedicated connection instead of REOPENING per call. Everything else is UNCHANGED.

### Shared core API (A's LANDED core API — integration m2-C-watch-integrate-1713)
- top-level `darkforest.core.trait RoutingWatch extends AutoCloseable`:
  - `def routingUpdate(previousHead: Long, suffixHeads: Int): Option[RoutingUpdate]`
  - `def awaitJournalChange(atLeastSeq: Long, timeoutMillis: Long): Boolean`
  - `def close(): Unit`
- `ForestReadStore.openRoutingWatch(forestId: ForestId): RoutingWatch` returns a NEW lightweight forest-bound handle.
- DEFAULT: a forwarding wrapper over the SAME store's existing virtual methods (legacy + test overrides UNCHANGED), no-op close.
- PgStore override: lazily owns ONE serialized dedicated fresh-autocommit LISTEN conn for the sampler ONLY; invalidates/closes on body/init exception, failure propagates, a next call may reopen only AFTER watcher backoff. Calls are blocking; NO direct JDBC in server code.

### Server integration (M2Runtime + M2CoreBridge + M2BlockingPool)
- EXACTLY ONE resource-scoped handle per M2Runtime instance (`watch: RoutingWatch` field), opened via `IO.blocking(store.openRoutingWatch(forestId))` — the open runs on the GLOBAL blocking dispatcher, so it is safe even when a store's open is NOT lightweight.
- Acquisition order in `resource`: bounded `M2BlockingPool` FIRST, then the handle, THEN the TWO watcher fibers — EACH installed via its OWN `Resource.make(runtime.watcherSampleFiber(pollMs).start)(_.cancel)` / `Resource.make(runtime.watcherTickFiber(projectionTickMs).start)(_.cancel)` IMMEDIATELY after its start. There is NO window where a started fiber lacks a finalizer: the former grouped `startFibers`/`stopFibers` (REMOVED — no other callers) could leak a launched sampler when the SECOND start failed before the single finalizer was registered.
- Reverse-order release: tick cancel → sampler cancel → handle `IO.blocking(w.close())` → pool shutdown. The close NEVER runs on the bounded M2BlockingPool, so closure is never lost on pool saturation/rejection.
- CANCELLATION SAFETY: `M2BlockingPool.run` is an `IO.async` with NO cancellation hook — a submitted blocking call cannot be interrupted. BOTH handle pool methods therefore wrap the submitted call in `IO.uncancelable`: fiber cancellation DEFERS until the in-flight call's ASYNC CALLBACK fires — the blocking call itself is NOT interruptible and there is NO absolute driver deadline; the usual bound is the store method's own internal wait (e.g. `timeoutMillis`), never a busy loop — so the handle close can NEVER overlap a submitted await. The mask covers ONLY the single submitted call; the sampler's error backoff (`IO.sleep`) and loop recursion stay OUTSIDE it. NO broad Task-level masking.
- The sampler's atomic path calls `blocking.routingUpdate(watch, last.head, ProofSuffixHeads)`; `publishAndLoop` / `awaitOnlyLoop` call `blocking.awaitJournalChange(watch, coverage, awaitTimeoutMs)`. Both run on the EXISTING bounded M2BlockingPool via the M2CoreBridge seam.
- M2CoreBridge gains TWO handle-based seam functions (`routingUpdate(watch, previousHead, suffixHeads)`, `awaitJournalChange(watch, atLeastSeq, timeoutMillis)`) so the RoutingWatch core dependency stays isolated in the single seam file. The store-based `routingUpdate` overload is PRESERVED; `routingSample`, `journalRange`, `covers`, `windowWithCoverage` are UNCHANGED.

### UNCHANGED (explicit)
All other reads (`sampleNow`, the LEGACY bracket `routingSample`/`journalRange` path on outer `None`), authorization, atomic admission (`validRoutingStamp` + `recheckedSuffixProof`), per-slot guards, error backoff, bounded polls, forced clock/revocation, ALL metrics, budgets, and the watchers' structure. NO new signals, NO new fibers, NO per-socket connections. Effect recursion stays DEFERRED (`IO.defer(loop …)` at every `*>` recursion site — untouched).

### Leak / ordering review
- Partial startup: a failed `openRoutingWatch` fails acquisition → the pool (acquired earlier) is released, fibers NEVER start, no handle leak. A failure AFTER acquisition still runs the handle finalizer (reverse order). EACH fiber's finalizer is registered IMMEDIATELY after its own start, so a partial fiber startup can NEVER strand a launched fiber.
- Cancellation: Resource finalizers run on cancel (reverse order) — the handle closes exactly once.
- Error backoff: a thrown `routingUpdate`/`awaitJournalChange` is caught by the sampler's `.attempt` (log + `ErrorBackoffMs` + retry); the handle is NOT closed during backoff (the sampler is still live). PgStore may invalidate/reopen its conn only AFTER backoff (core-side contract).
- Shutdown ordering: the sampler's cancel COMPLETES only after any in-flight handle call's async CALLBACK has fired (the `IO.uncancelable` wrap defers cancellation to that callback — the blocking call is NOT interruptible and there is NO absolute driver deadline; the usual bound is the call's own internal wait), so `close` NEVER overlaps a submitted call; the pool shuts down LAST.

### Tests (M2ProtocolSpec — additive; ONE shared bounded check-first poll family `pollUntil` / `pollUntilIO`; no sleep-as-proof)
- Lifecycle / reuse / ordered shutdown: the sampler must REPEAT its update AND await calls on the ONE handle; a deterministic ONE-SHOT held await (bounded NATURAL timeout — never an external helper fiber) is in-flight when the resource release begins, and the test VERIFIES the natural timeout ACTUALLY occurred (`holdRelease.await(1s)` returned false → `holdTimedOut`). Post-release proofs: the hold-specific completion is logged BEFORE close, the close event follows the last await exit (a MISSING exit must NOT pass vacuously via `-1`), `inFlightAtClose == 0`, ZERO concurrent entries, ZERO closed uses, EXACTLY ONE acquisition + ONE release.
- Atomic advancing: `authoritativeStamps=true, atomicRouting=true`; ORDERING barrier (the sampler's first update COMPLETED + first await STARTED before the claim); the ACTUAL `Reply.Claimed(8)` + revision 8; the EXACT head advance 0→1; the POSITIVE stamp `RoutingStamp(0, 1)` + proof contents (the claim row: op / commit_head / revBefore / revAfter / ownerAfter); the published signal carries EXACTLY head 1 and the SAME stamp AND proof as the advancing update (the SIGNAL is the ONLY valid barrier — `lastAdvancing` is set BEFORE publishing); positive `updateSome`; ZERO fallback `routingSample` / `journalRange` (the forest's own counters).
- Legacy fallback: `authoritativeStamps=true, atomicRouting=false`; the ACTUAL `Reply.Claimed(8)`; None counted >= 2 (initial + advancing cycle); the REAL bracket is PINNED as a CONTIGUOUS trace subsequence `sample(head=1)` → `range(0,1]` → `sample(head=1)` (ordered synchronized wrapper trace — INDEPENDENT of legal idle samples, so NO exact-sample-count assumption); EXACTLY ONE `journalRange` (idle sampling never queries); samples >= 3; the signal carries EXACTLY head 1 + the REAL stamp + the bracket proof contents; the forest's `routingUpdateCalls` stays 0 (unsupported is never counted).
- Recovery (thrown await AND thrown update): the ACTUAL failure is tracked separately from entry; a COMPLETED successful update AND await follow (await-throw requires `updateReturned >= 2` — the first update precedes the await failure, then the retry); the ACTUAL `Reply.Claimed(8)`; a FRESH advance from a known command still publishes on the SIGNAL; the SAME handle (one open, no early close, finalized exactly once).
- All previous tests / title fixes PRESERVED; no weak assertions; the test-local helper classes are `private[server]`.

### Risks / limitations (reported, NOT asserted as run)
- The core API (`RoutingWatch`, `openRoutingWatch`) is A's LANDED API (integration m2-C-watch-integrate-1713). `RoutingWatch` is referenced by BOTH M2Runtime.scala AND M2CoreBridge.scala, so the single-file seam isolation is PARTIAL for this new type.
- The test-local store wrapper delegates ~18 `ForestStore`/`ForestReadStore` methods to `M2TestForest` (final — cannot be subclassed); the signatures were read from the traits at authoring time; the build remains the API arbiter.
- The held-await lifecycle test relies on the hold's bounded NATURAL timeout (1s) to complete the in-flight await during release — bounded, deterministic, and never deadlock-prone (the cancel simply waits for the call's own bounded completion — its callback; no absolute driver deadline is assumed).
- Authoring was static-only (per grant); the promoted versions are verified by the ONE guarded full-server build of integration m2-C-watch-integrate-1713 (results recorded separately in INTEGRATION-RECORD.txt).

## Slot C m2-C-livewindow-1835 — opt-in live-window lane factory (server integration)

### Hypothesis (NO performance claim)
PREVIOUS BASELINE (before this change): every authorized live window read (`windowWithCoverage`) opened a FRESH repeatable-read connection (`inRepeatableRead` -> `DriverManager.getConnection`) and tore it down after the read. The server now OPTS IN to dedicated, reused, read-only lanes (below) that amortize that per-read connection setup in the already-authorized hot read path — WITHOUT changing read SEMANTICS (still a fresh same-snapshot per read, no cache). No measured savings are claimed by this change.

### A's opt-in factory API
`PgStore.createForServer(url: String, user: String, password: String, liveWindowLanes: Int): PgStore`:
- migrates EXACTLY as the existing `create` (idempotent `ensureSchema`);
- validates `liveWindowLanes` in `1..16`;
- dedicated, NON-WAITING, fixed per-store READ-ONLY lanes used EXCLUSIVELY by the existing `windowWithCoverage` calls — fresh same-snapshot per read, NO held tx, NO result cache, NO general JDBC pool, NO waiter;
- ONE connection per USED lane;
- lane admission is non-waiting: a read that cannot get a lane FAILS VISIBLY with an explicit `SQLException` (no retry);
- NO new default behavior; NO effects on commands, watcher, baselines, probes, grants.

### Server integration
- `PgIntegration.bootstrap` constructs the store via `createForServer(config.pgUrl, config.pgUser, config.pgPassword, config.dbConcurrency)` — the EXACT `config.dbConcurrency` as `liveWindowLanes`. `ServerConfig` validates `dbConcurrency` in `1..16` (default 4), matching the factory's lane bound. Startup/lifecycle PRESERVED: `IO.blocking` factory, seed-ONLY-when-empty (`forestEmpty` -> `Seed.seed`), same console messages; `forestEmpty`/`sessionStore` unchanged.
- LEAK GUARD: the seed step runs under `guaranteeCase` — on a NON-SUCCESS outcome (error or cancellation) the store is closed before the outcome propagates, so a failed/canceled bootstrap releases the store rather than stranding it. On success the store is returned. (We make NO absolute claim about arbitrary IO-cancellation timing here.)
- `Main.allResources` acquires the store with `Resource.make(PgIntegration.bootstrap(pool, config))(s => IO.blocking(s.close()))`. Binding the release to the acquisition itself means the finalizer is registered the moment bootstrap succeeds — there is NO window (as a separate `Resource.eval` + later `Resource.make` would leave) in which a cancelled fiber could strand an acquired store. The close DRAINS in-flight lane reads (blocking), so it runs via `IO.blocking` (never the compute pool). Registered right after bootstrap => in reverse acquisition order it is released AFTER `ServerApp.start` (sockets + watcher stop first) and BEFORE the `JdbcPool` closes — `store.close` is NOT the last release overall (the pool closes after the store).

### Resource / lifecycle review (the four requested points)
1. ALL `windowWithCoverage` calls under `dbPermits`: the SOLE production call site is `M2Session.scala:992`, reached only via `readWindowThrottled` -> `withReads`, which acquires `deps.dbPermits.permit.use` (`M2Session.scala:965`) BEFORE the read, then `readPermits.permit.use`, then runs via `runtime.blocking.run`. `dbPermits = Semaphore(dbConcurrency)` (`Main.scala:38`). Concurrent window reads are therefore BOUNDED by `dbConcurrency` (= lane count) under that path. (The M2Runtime watcher uses `routingUpdate`/`awaitJournalChange`, NOT `windowWithCoverage` — the watcher consumes NO lane.)
2. Cancel / release wrt the submitted call: `M2BlockingPool.run` submits via `IO.async` with registration `None` — the submitted blocking call is NOT interruptible and has NO cancellation hook. On fiber cancellation the abandoned lane task is NOT interrupted; the lane is released when the blocking call RETURNS SYNCHRONOUSLY (the store's own `finally`), so release timing is bounded by the call's own completion, NOT by fiber cancellation. We make NO absolute claim about arbitrary IO-cancellation timing, JDBC deadlines, or deadlock-freedom; the bounded behavior above is what the code guarantees.
3. Aperture / saturation: lane admission is NON-WAITING — a window read that cannot get a lane FAILS VISIBLY with an explicit `SQLException` (no retry, no waiter) rather than queueing or hanging. Under the `dbPermits`-gated single call site, concurrent window reads are bounded by `dbConcurrency` (= lanes), so saturation is not expected via that path; we do NOT claim lanes can "never" saturate — a hypothetical `dbPermits`-bypassing caller that over-submits gets the visible `SQLException` (fail-closed, never a hang).
4. Shutdown ordering (reverse acquisition in `Main.allResources`): the `store.close` finalizer runs AFTER `ServerApp.start`'s resource — which itself releases in reverse: Ember server stops (sockets drained/closed) -> `hub.shutdownAll` -> `m2Resource` releases (`M2Runtime`: watcher fibers canceled + bounded blocking pool released) — and BEFORE the `JdbcPool` closes. So `store.close` is NOT the last release overall: sockets + workers are already down when the store drains, and the `JdbcPool` closes after the store. When `store.close` runs the watcher is canceled and Ember has stopped; any in-flight lane read at close time is a straggler that `close` DRAINS on the blocking dispatcher. NO duplicate close on the success path (the `guaranteeCase` finalizer only fires on failure, and a failed bootstrap never reaches finalizer registration).

### Test isolation (PgLiveWindowIntegrationSpec)
The default PG is shared by the aggregate suites over the `public` schema and is NOT a guaranteed baseline. THIS spec alone gets a FRESH run-owned isolated schema PER TEST: each test generates its OWN safe lower-case unique schema through an actual `PgTestEnv` connection (`CREATE SCHEMA`, NO `IF NOT EXISTS` so a collision fails loudly), scoped via `?currentSchema=...` (handling an existing query delimiter) on BOTH the `JdbcPool` and the `ServerConfig`, and the private schema is asserted ACTIVE via `SELECT current_schema()` BEFORE bootstrap — so tests are ORDER-INDEPENDENT. NO `DROP`/reset (the disposable container reclaims it); no pre-existing data is touched and there are NO production schema/migration changes; the URL/secrets are never printed. The store is acquired with the SAME `Resource.make(...)(IO.blocking(close))` pattern as Main.

### Tests (5, real `PgTestEnv`, never silently skips; no sleep-as-proof; deterministic)
- READ-INTERFACE PARITY + SAME-SNAPSHOT coverage: `windowWithCoverage(...).copy(coverageProof = None)` EQUALS `window(...)`; coverage present, echoes forest + afterHead, `throughHead == the page's OWN head`; equal case `covered`.
- REV CHANGE (claim): FULL parity BEFORE and AFTER against a plain `window`; positive baseline (Unowned @ rev 7); `Claim(7L)` -> `Claimed(8)`; ACTUAL owner `Owned(ana)` + rev 8; NON-replayed; stable exact FORWARD coverage `(beforeHead, beforeHead+1]` that is `covered`; stamp delta (`claimWrites` +1).
- VISIBILITY SWITCH (ONE lane, `dbConcurrency = 1`): an authorized actor (oak worker) sees a POSITIVE window with fresh normal parity; an actor with NO access sees an EMPTY window (grant-filtered eligibility) on the SAME active store.
- WATCHER: the ACTUAL `store.openRoutingWatch(forest)` handle used as a `Resource`; its `routingUpdate` + `awaitJournalChange` (NOT just standalone methods); a no-change `await(false)` precedes an actual mutation (claim of `conv-oak-target`, rev 7 -> 8, `Claimed(8)`) which produces an ACTUAL detected advance (`await` true + EXACT head + 1) with the EXACT returned advancing proof row; post-watch lane parity covers from the BEFORE head. FUNCTIONAL evidence only — NO independent-connection-count claim from PG equality alone.
- TERMINAL CLOSE: a lane is explicitly populated via `windowWithCoverage` BEFORE close; `close` called twice (idempotence proven); a `windowWithCoverage` lane read AFTER close FAILS CLOSED with an actual `SQLException`/shutdown (NOT merely any error) — no silent reopen.

### Risks / limitations
- The lane/close semantics are A's factory contract; the spec PINS the server-visible behavior (the build is the arbiter if the implementation diverges).
- The claim test assumes the fresh isolated-schema baseline (`conv-oak-target` Unowned @ rev 7); the isolated schema is seeded by the real bootstrap seed-if-empty path, never over pre-existing data.
- PgStore claim eligibility is core `Decision` over the same `SyntheticSeed` baseline as the compiled M2InvalidationSpec precedent.
- Parity assertions rely on a QUIESCENT isolated fixture (no concurrent writers).
- The cancel/release and saturation behavior is described as bounded/visible-failure ONLY (point 2/3) — no absolute deadlock-freedom, JDBC-deadline, or "never saturate" claim is made.
