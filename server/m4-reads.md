# DarkForest M4-J1 — server read-path integration notes (view filters, run info, rich history)

**Status: M4-J1 STATIC ONLY. No build, sbt, test, check script, service or container was
run in this slot; every claim below is source-level against the dirty baseline `dbba7ea`.
Synthetic-only: no real data, credentials, services, deployments or external actions.**

Scope owned: `server/src/main/scala/darkforest/server/{M2Session,M2SessionState,M2Diff,
M2Invalidation,M2Runtime,M2Metrics,WsSession,ServerConfig}.scala` (as needed) + NEW tests
`server/src/test/scala/darkforest/server/{M4ReadsConfigSpec,M4ReadsSpec,
M4ReadsSessionSpec}.scala` + this file. The H3 server work (M4 session/worker/router,
`PgIntegration` M4 config relay) is FROZEN and untouched; see §6 for the compatibility
check that was performed.

---

## 1. Negotiation gate (the ONLY enable path)

The additive read extensions — `m2.watch.view`, `m2.history.rich`, the `M2NodeRecord.info`
field, and the injected sweep clock — are honored EXACTLY for a connection whose hello
negotiated the `m2:m3:m4:` clientId prefix (wire/m4-contract.md §8.3). `WsSession.sendHello`
passes `m4ReadsEnabled = m4Requested` into `M2Session.create` (trailing default `false`, so
every existing construction site keeps the frozen behavior). For raw `m2:` / `m2:m3:` / M1
clients the optional frame keys are treated as ABSENT regardless of what the client sent —
the frozen M1–M3 frame shapes, lifecycle, credit/backpressure and resets are byte-identical
on those connections.

The gate is the hello prefix itself: it is INDEPENDENT of the manage/explain algebras (a
`m2:m3:m4:` client on a stack without both M4 algebras still gets the read extensions but
never any `m4.*` frame — those remain protocol violations), and it is NEVER a grant source.
The wire feature use is gated at the server: the codec already transports the additive keys
(M4-F2), and the server decides whether they mean anything.

## 2. View filters over the real progressive session

- `M2WindowParams` gained trailing `view: Option[M4Filters.State]` and
  `nowSeconds: Option[Double]` (defaults `None`). `onWatch` fills them ONLY under the gate.
- `M2Records.toWindowRequest` routes them verbatim onto `WindowRequest.view` /
  `WindowRequest.nowSeconds`. The session NEVER re-implements filter predicates: the STORE
  (MemoryStore/WindowEngine + PgStore, M4-I1/M4-G2, frozen) applies the server-wide
  authorized filter membership — context ancestors ride as REAL rows of the filtered
  window — and fills each page row's trailing `info` in the SAME snapshot (presence of a
  view + non-Aggregate detail is the enrichment trigger; a default `State` still triggers
  enrichment because presence is the trigger).
- The extended overscan request (`extendedParams`) copies the view/clock verbatim: every
  refresh/diff re-reads with the SAME exact request, including resets (a purged slot keeps
  its params; an advanced-generation re-watch installs the new frame's exact view).
- **Singleflight**: `M2Runtime.WindowReadKey` carries the ENTIRE `WindowRequest`, so the
  view state and the sweep clock are part of the coalescing identity — reads with different
  views or clocks are NEVER shared; the exact view is preserved in singleflight.
- **Safe routing (forced)**: `M2Invalidation.canSkip` gained a trailing
  `view: Option[M4Filters.State] = None` parameter; a PRESENT view (even a default State —
  enrichment may change) returns `false` ALWAYS. `routeOrRefresh` passes `slot.params.view`.
  An ABSENT view keeps the frozen routing unchanged (scale/default path untouched).
- **Records**: `M2Records.toRecord` carries `node.info` on non-aggregate rows ONLY; the
  geometry projection (`toGeometryRecord`) strips `info` along with badge/claim/assignment
  (labels overlay the SAME slots; the client places by slot, no duplication). Aggregate
  rows never carry info or labels. `estimateRecordBytes` accounts for the ten bounded info
  fields so the part-chunk bound stays honest for info-bearing records.
- **Diff**: `M2Diff.shapeChanged` now includes `before.info != after.info` — an info-only
  change (stale/hung badge ladder, wait clock, run seconds, rolling-filter membership at an
  UNCHANGED head) ships as an `upsert` on the forced projection tick. No labels/info ever
  enter geometry or aggregate records.
- **Fast path**: an absent (or non-negotiated) view produces the IDENTICAL `WindowRequest`
  as before the change (the trailing fields are `None` defaults), so the store's unfiltered
  fast path and the frozen record shapes are untouched — the legacy/default test-fixture
  scale behavior is unchanged.

## 3. Rich history (`readRichHistory`) + the eventSeq relay

- `M2HistorySlot` gained trailing `rich: Boolean = false`; `onHistory` sets it ONLY under
  the gate (`m4ReadsEnabled && frame.rich`). `readHistoryThrottled` routes a rich slot
  through `ForestReadStore.readRichHistory` (same parameters, cursor discipline and
  authorization; a store without the rich path delegates to the plain page by default).
- **eventSeq relay** (`M2Session.richHistoryData`, pure and unit-tested): on a RICH slot
  only, an APPROVED diagnostic row — wire kind `"tool error"`, or kind `"outcome"` whose
  data state is the closed `"failed"` label — gains the opaque bridge `eventSeq` (the
  derived `node_events.seq` — NEVER a raw producer id) as a JSON STRING inside the row's
  bounded public data, ONLY when the data does not already carry one (the store value
  wins) and the seq is positive. Every other row renders unchanged. The PLAIN slot is
  byte-identical: `newestFirstPairs` takes the rich flag and the raw M2 behavior is
  preserved for every non-rich consumer. No private field is representable: the row data
  is already the bounded public projection.
- **Trim/ACK/paging on sparse pages**: the existing emit path already handles the sparse
  cases — a page with NO emitted rows (join-only kinds absorbed by the projection) emits an
  empty-rows `HistoryPage` with the store's `nextCursor` and honest `hasMore`; the cursor
  advances ONLY to a bounded store keyset position (or, when the byte budget truncates, to
  the LAST RETURNED row via `ReadPolicy.historyScope` — never the original page end, never
  an unbounded advance). Credit/ACK discipline is unchanged (history ACKs ride
  `through = "0"`, strict FIFO, exact encoded bytes — the enriched data bytes are reserved
  at emit time like any other frame).
- **Stale hidden/revoked history is never cached**: the fingerprint keys the emitted rows
  (including the relayed eventSeq), so a page that becomes empty/changed after a same-head
  hide is re-emitted, not adopted as "unchanged"; an epoch move forces a re-read; a scope
  revocation purges the slot entirely (no fingerprint survives a revoke).

## 4. Frozen sweep clock (`DF_M4_NOW_SECONDS`)

- `ServerConfig` gained `m4NowSeconds: Option[Double]` parsed from `DF_M4_NOW_SECONDS`:
  ABSENT/blank = the fresh system reading (frozen default); a present value must be a STRICT
  decimal, finite, non-negative Double within the 2^53 exact bound (the wire M4ViewCodec
  discipline); malformed grammars are refused by shape BEFORE conversion; the raw value is
  never echoed. Fail-fast like every other config input.
- The clock rides `WindowRequest.nowSeconds` on M4-GATED sessions ONLY when configured, so
  one sweep's view-filter time predicate and run-info enrichment share ONE clock
  (WindowEngine/PgStore resolve the injected clock once per sweep). It is NEVER
  client-supplied (no wire frame field maps onto it), NEVER an auth/logout/expiry input,
  and a non-negotiated client never sees it.
- The existing server clock ticks (the server-wide projection tick) re-read + diff on
  EVERY tick for live baselines (the forced path is never skip-routed) — with the info diff
  and the server-side rolling filter, stale badges, waits, run time and rolling-filter
  expiry all PATCH at an unchanged head (integration-tested in `M4ReadsSessionSpec`).

## 5. Metrics

`M2Metrics` gained two server-internal counters (`m4ViewWindowReads`, `m4RichHistoryPages`)
with `private[server]` test accessors, deliberately NOT part of the fixed 24-key
`snapshotJson` (its key set is pinned byte-identically by `M2ProtocolSpec`, outside this
grant). The `/dark-forest/m2-metrics` endpoint surface is unchanged.

## 6. H3 frozen-work compatibility check (performed, no changes)

- `PgIntegration.bootstrap` relays the REAL M4 config by name through
  `PgStore.createForServer(..., manageConfig, explanationConfig)` — the 6-arg overload
  exists in `postgres/.../PgStore.scala` (M4 factory overload); the switches are the
  explicit `ServerConfig` states (absent = fail-closed `Disabled`), never a grant source.
  `ServerConfig`'s new trailing field does not affect that relay (named-argument
  construction; `fromEnv` is the only production construction site).
- `WsSession`'s M4 session creation, router (`processM4Text`), reserved-tag purge routing
  and the combined scope hook are UNTOUCHED; the J1 change there is the single
  `m4ReadsEnabled = m4Requested` argument on the M2 session construction.
- `M4Session`/`M4Worker`/`M4Codec`/`M4ViewCodec` (F1/F2, frozen) are untouched; the read
  extensions reuse their wire shapes without modification.

## 7. Tests written (STATIC — written, NOT run in this slot)

- `M4ReadsConfigSpec` — `DF_M4_NOW_SECONDS` parsing: absent/blank default, valid decimals,
  zero and the 2^53 bound, trimming, negative/NaN/Infinity/oversize/malformed refusals
  (no raw-value echo), switch independence.
- `M4ReadsSpec` — pure: labels-only info (geometry/aggregate bare), absent fill stays
  absent, estimate honesty, request/extended-request view+clock preservation, info-only
  diffs (upsert, both presence directions, unchanged = silent), the present-view routing
  refusal (default State included; claim/release irrelevance), and the eventSeq relay
  (approved kinds appended as strings, existing value wins, non-positive never relayed).
- `M4ReadsSessionSpec` — real Ember app over the REAL MemoryStore (synthetic M4
  injections): negotiated enrichment (labels enriched / geometry bare), aggregate never
  enriched, non-negotiated gate (frozen shape, no info), server-side search filtering with
  context ancestors, exact view replacement at an advanced generation, byte-accurate ACK
  drain of info-bearing records, rolling-filter expiry Remove patch at an unchanged head
  on a clock tick (no reset), frozen-clock membership pinning, and rich/plain/gated history
  pages. All waits bounded; synthetic fixtures only; no test name uses a gate word.

A granted build slot must still run the server suite (and `wireJVM/test` + `wireJS/test`
for the F1/F2 wire work) unfiltered on JDK 21 / Node v24.22.3 before acceptance.

## 8. Integration points / known limits

- Filter membership, ancestor context and enrichment are STORE responsibilities (M4-I1/
  M4-G2, frozen); the server routes the view verbatim and never re-implements predicates.
- The server-side TIME predicate resolves through the OWNING ROOT birth (millis→seconds,
  `ViewFilter.rootBirthSeconds`); a Run row's own birth is not the filter clock.
- Offscreen new-root high-water probes carry the same view as the slot's read (same exact
  request discipline): with an active view, the anchored key is the newest VIEW-matching
  root — consistent with view-private row selection, documented here deliberately.
- Rich history on a NON-ingest node falls back to the unchanged plain page (store default);
  the eventSeq relay therefore only enriches rows that actually carry the approved kinds.
- `WindowReadKey` coalescing is per (actor, forest, FULL request incl. view/clock, signal
  head, scope, stamp, coverage cursor): two sessions with the same view share reads only
  when EVERY other key dimension matches — the exact view is preserved, never approximated.
