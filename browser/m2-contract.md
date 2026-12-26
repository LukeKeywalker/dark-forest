# DarkForest M2 contract — progressive forest (wire, API, DOM) — AMENDED

**Owner: executor B (Canvas `fae32937-ea08-5449-b795-d0b8ffceb4d7`).
Status: PUBLISHED — integration-corrections round. Server (C) and e2e (D, when
spawned) build against this document.** This revision supersedes the initial
M2 contract draft; every coordinator integration decision is incorporated.
`browser/contract.md` (M1, frozen) still governs all M1 frames, selectors and
semantics; M2 remains strictly additive to the M1 wire family.

Read A's published read algebra first: `tools/engine/m2-reads.md`
(`WindowRequest/WindowPage/WindowNode`, `resolve`, paged `readHistory`,
journal coverage vs `head`, topology hooks, keyed `Projection`). The M2 wire
DTOs below are the browser/server mapping of that API; A's module has no wire
dependency.

---

## 1. Transport, capability and the ONE progressive view

- One WebSocket per tab: `wss://<origin>/dark-forest/stream` (same as M1).
  `ProtocolClient` stays the single socket owner; **one stream per tab** is a
  hard rule.
- **Capability identification (mandatory):** the DarkForest browser client
  identifies itself in the M1 `hello` frame with clientId prefix **`m2:`**
  (e.g. `m2:client-<uuid>`). The server sends the normal M1 `welcome` and then
  **`m2.supported` ONLY for this prefix**. A client without the prefix never
  receives `m2.supported` and stays on the pure M1 flow. Raw M1 clients
  (harnesses, tests) are unaffected.
- **One primary progressive view and subscription.** On the M2 path the client
  does NOT also subscribe or render a separate M1 demo view: no M1 `watch` is
  sent once progressive mode activates, and the M1 canvas/list demo surface is
  torn down. All M1 *behaviours* are preserved on the progressive surface:
  live claim/release, explicit refresh, pending-receipt handling (lookup on
  reconnect, never replay), HMR state (versioned UI state incl. camera), and
  the M1 selector conventions (§9).
- **Bounded M1 fallback:** a client that sends the `m2:` hello but never
  receives `m2.supported` (an M1 server) falls back to the exact M1 flow after
  a bounded wait (one `watch` at M1, M1 rendering) — it never waits forever.
- Frame routing is by the top-level `type` string **before** M1 validation:
  `type` values starting with `m2.` are decoded by `darkforest.wire.M2Codec`
  (`M2Codec.routesToM2` minimal top-level scan). The M1 codec rejects unknown
  types by design; route by prefix, never by trial decode.
- All M2 frames carry `v` (= `Protocol.Version` = **1**) and the `m2.`-prefixed
  `type`. All counters are canonical decimal strings (`Counter`). Identifiers
  use the M1 §2a vocabulary. Node ids follow A's seed (`n-oak-a`,
  `n-oak-a-1`, …); roots map 1:1 to conversations (`n-oak-a` ↔
  `conv-oak-target`); **C sends the canonical conversation for roots**.

## 2. Subscriptions: ONE window + ONE independent history

Two subscription slots per tab, each with its own `subId` and `generation`:

| slot | purpose | frames |
|---|---|---|
| **window** | the one active progressive window | `m2.watch` / `m2.opened` / `m2.chunk` / `m2.ready` / `m2.patch` / `m2.anchorLost` / `m2.reset` |
| **history** | independent selected-node history paging (separate subId AND generation) | `m2.history` / `m2.historyPage` / `m2.reset` |

- The history subscription is re-watched (fresh generation) on reconnect or on
  history-side reset, as needed; it never shares counters with the window.
- **Generations are per-tab monotonic, persisted across HMR remounts**
  (versioned UI state): a fresh mount's FIRST window watch is a NEW
  generation (continued, never reused), so the `data-generation` probe never
  regresses for the whole tab and a stale frame from a previous mount can
  never be confused with a current one. The subId, by contrast, is per stream
  session (a remount opens fresh `win-<uuid>`/`hist-<uuid>` ids).
- **Stage changes replace the window via an advanced-generation `m2.watch`** —
  there is no same-generation stage frame. A settled stage transition (or a
  band-boundary crossing) sends `m2.watch` with `generation + 1`; the newer
  generation cancels superseded work.
- **Exact generation match:** the client discards any window/history frame
  whose `generation` is not EXACTLY the recorded current one for that slot
  (older, newer and foreign-subId frames are all discarded before touching
  state — including `m2.reset` frames for stale generations).
- `m2.unwatch` ends one slot explicitly (teardown / mode switch).

## 3. Client → server frames (M2 family)

All frames: `{"v":1,"type":"m2.<name>", ...}`.

| type | fields | notes |
|---|---|---|
| `m2.watch` | `subId` (≤64), `generation` (Counter ≥1), `anchor` (node id or `null`), `before` (int ≥0), `after` (int ≥0), `depth` (int ≥1), `layout` (closed name §7), `stage` (`aggregate`\|`compact`\|`full`), `folds` (array of node ids, **default `[]`, ≤64 entries**) | Window request. **`before` + `after` ≤ 499.** `anchor = null` means **top** (server: newest root, deterministic); when the reader has scrolled, the client sends the **shifted anchor `Some(nodeId)`** (the retained top row). `folds` are per-view: a folded node stays visible, its subtree is hidden (A's `WindowRequest.folds`). Fold controls are sent per view — every watch carries the current fold set. A newer `generation` cancels superseded work. |
| `m2.unwatch` | `subId`, `generation` | Ends that subscription slot; no frames may follow for it. |
| `m2.history` | `subId` (history slot), `generation` (history slot), `nodeId`, `cursor` (string ≤**512** or `null`), `limit` (int ≥1, ≤200) | Independent selected-history paging on the history subscription. **EVERY request rides a FRESH advanced generation — same-node page forwards AND new selections alike** (the server replaces its slot for newer-or-equal generations and releases the old credit; a late page from a previous request is discarded by exact-generation match). Cursors are opaque scope-bound values (A: keyset on `(node_id, seq)`, revalidated on use); a stale/cross-scope cursor is a server-side stale-base ⇒ reset. Paging never affects the window. |
| `m2.resolve` | `commandId` (≤128), `nodeId` | Resolve a node (possibly a child run) to its canonical conversation and the **observed claim revision at resolve time** (A: `ResolveResult`), or `unavailable` (never identifies an owner). Correlated by `commandId` independent of camera generation. |
| `m2.applied` | `subId`, `generation`, `through` (Counter), `bytes` (int ≥0) | Backpressure ACK of **actual UTF-8 bytes** — sent **immediately after consuming EACH** credited valid `m2.opened`, `m2.chunk` and `m2.patch` (never batched across frames; NOT after `m2.ready`, which is a control frame). Pre-ready patches buffered by the client credit their consumed bytes **when applied at ready**. History-page ACKs use the **history slot's** subId/generation with **`through = "0"`**. |

**Mutations stay on the M1 family** (`command` / `result` / `receipt` /
`lookupReceipt` / `receiptMissing`): claim/release/receipt semantics are
unchanged M1 semantics, delivered onto the progressive surface. No mutation is
ever blindly retried (reconnect ⇒ `lookupReceipt`).

## 4. Server → client frames (M2 family)

| type | fields | notes |
|---|---|---|
| `m2.supported` | `stages` (array), `maxRows` (int, 1…500), `historyLimit` (int, 1…200), `budgetBytes` (int ≤ 33554432) | Sent ONLY after `welcome`, ONLY for `m2:`-prefix clients. Enables progressive mode. |
| `m2.opened` | `subId`, `generation`, `seq` (int, starts 0), `total` (int ≥1), `stage`, `band` (`geometry`\|`labels`\|`overscan`), `watermark` (Counter), `nodes` (array of `M2NodeRecord`) | First part of a bounded snapshot. **Edges are NOT sent: the client derives edges from parent presence/clipping** (§6). Painting order: `geometry` first (drawn immediately), `labels` overlay **the same slots**, `overscan` adds surrounding slots. |
| `m2.chunk` | same shape as `m2.opened` | Continuation part. `seq` increments by exactly 1; `total` is fixed at open. |
| `m2.ready` | `subId`, `generation`, `stage`, `watermark` (Counter), `anchorHit` (bool), `anchorNeighbor` (node id or `null`), `hasMoreBefore` (bool), `hasMoreAfter` (bool) | Baseline complete. **`stage` and `watermark` MUST equal the snapshot parts'** (the server installs the baseline atomically — ready's watermark is the parts' page head); a mismatch fails closed (resnapshot) and the mismatched values are NEVER adopted. Server computes `anchorHit = page.anchorHit \|\| anchor.isEmpty`. `anchorHit=false` + `anchorNeighbor` = the requested anchor is gone; the client compensates or announces the deterministic nearest fallback (A: preceding row preferred, then following). Never ACKed. |
| `m2.patch` | `subId`, `generation`, `base` (Counter), `next` (Counter), `through` (Counter), `stage`, `operations` (array of `M2PatchOp`) | Ordered delta. **Projection counters: the server uses ZERO (`"0"`) as the baseline counter, independent of the DB `watermark`/`head`.** A patch's `next` is strictly > `base`; `through` is nondecreasing across patches. `base` must equal the client's current projection counter (0 after baseline) or the delta is stale ⇒ resnapshot. **`stage` MUST equal the current stage — a stage change without a new generation fails closed** (stage changes replace the window via an advanced-generation watch). Pre-ready queued patches are validated **per frame at apply time** (base == the RUNNING projection, next > base, through nondecreasing); the first failing link drops the rest of the queue. |
| `m2.historyPage` | `subId` (history slot), `generation` (history slot), `nodeId`, `cursor` (next cursor or `null`), `rows` (array of M1 `HistoryRow` `{t,kind,data}`), `hasMore` (bool) | Answer to `m2.history`. **Rows are newest-first** (source time desc, then id). The client ACKs with `m2.applied` (`through="0"`). |
| `m2.resolve` | `commandId`, `status` (`resolved`\|`unavailable`), `nodeId`, `conversationId` (or `null`), `observed` (`{"owner":actor\|null,"claimRev":"n"}` or `null`) | `resolved` carries the canonical conversation + observed revision at resolve time. The client pins that revision exactly (never silently refreshed; only an explicit refresh recaptures). `unavailable` never carries an owner/revision (decode-enforced). |
| `m2.anchorLost` | `subId`, `generation`, `anchor` (node id), `neighbor` (node id or `null`) | The retained anchor moved or disappeared (patch-time). `neighbor=null` ⇒ the client computes its own nearest visible fallback. The client **re-anchors at the nearest row and sends a recovery watch** (a real recovery, not just an announcement), then announces `Anchor <id> is no longer retained. Nearest visible: <id\|none>.` |
| `m2.reset` | `subId`, `generation`, `reason` (`staleBase`\|`journalGap`\|`accessRevoked`\|`oversize`) | Resnapshot/purge. Only the EXACT current generation of the matching slot is accepted. **`accessRevoked` on ANY current slot (window OR history) purges EVERYTHING** — both slots, all retained rows/pages and the app's model cache — closes the progressive region, reauthorize. A stale/foreign `accessRevoked` is discarded and purges NOTHING. Journal coverage loss (A: journal no longer covers the cursor) ⇒ `journalGap`. |

### Readiness validation (client, mandatory)

A snapshot generation is accepted as complete ONLY when:

1. exactly ONE `m2.opened` per (subId, generation) — a second open is
   unexpected ⇒ discard + resnapshot;
2. `seq` arrives 0,1,2,… with a consistent `total` — a gap, duplicate,
   reorder or **missing final chunk** means never-ready ⇒ resnapshot;
3. `stage` and `watermark` are consistent across all parts of the generation;
4. `m2.ready` is accepted only when all parts (incl. the final chunk) arrived
   AND its `stage`/`watermark` equal the parts' — a mismatch fails closed and
   the mismatched values are never adopted;
5. unexpected (incl. post-ready), stale or newer-generation frames —
   including `m2.reset` — are never accepted and never mutate state or
   trigger a reload;
6. deltas arriving before ready are **buffered with a bound** (≤256 KiB and
   ≤256 ops); exceeding the bound ⇒ resync instead of unbounded growth. At
   ready the buffered chain applies **in sequence with the same per-frame
   validation as live patches** (base == the running projection — not
   zero-relative — next > base, through nondecreasing); the first failing
   link drops the rest of the queue.
7. **Replacement semantics:** the previous scene is retained ONLY until the
   replacement geometry completes; AFTER `m2.ready` the projection holds
   EXACTLY the replacement window's records — previous-generation ids are
   gone even when the new window is smaller — and rows are stable-sorted by
   `slot` (geometry at nonzero slots, labels overlaying the SAME slots, then
   overscan on BOTH edges; geometry and overscan disjoint, DFS order).

### Wire corrections (implemented in `wire/src/main`; verified by pure-logic tests)

The six corrections below were pinned by falsifiers in
`wire/src/test/.../m2/M2ProjectionSpec.scala`, are now IMPLEMENTED in
`wire/src/main`, and are verified by the spec (wireJVM/test and
wireJS/test: 114/114 each). The falsifiers pin the corrected behavior and
PASS; they must NOT be weakened. Runtime (DOM/WebGL) verification still
awaits the e2e / reload-harness runs — nothing here is accepted at runtime.

1. **Replacement rows:** at ready the row set is EXACTLY the replacement
   window's records — previous-generation ids are dropped even when the new
   window is smaller. `place` keeps rows in nondecreasing `slot` order by
   sorted insertion, and ready re-checks the ACTUAL list order (a contiguous
   0..n-1 run), not merely a contiguous multiset.
2. **`reorder` keyed placement:** the reordered row is inserted immediately
   BEFORE the record whose ID equals `before` (keyed by id, never by record
   identity); `before` = None — or an unknown id — appends last.
3. **`m2.ready` stage/watermark:** a mismatch with the parts' snapshot
   stage/watermark fails closed (`inconsistentSnapshot`) and adopts nothing.
4. **Queued pre-ready chains:** replayed ONCE against the RUNNING
   projection with per-link `stageDrift` / `staleBase` / `invalidPatch` /
   `journalGap` validation, stopping at the first failure; each applied
   patch is credited its own exact bytes (per-frame ACK).
5. **`accessRevoked`:** revocation on ANY current slot purges everything
   (window + history); a stale or foreign revocation purges nothing.
6. **Patch stage drift:** a patch carrying a different stage fails closed
   (`stageDrift`) — never a silent stage switch.

Additional hardening (same grant): labels-band records are validated against
the SAME generation's geometry — alien ids, slot drift, and cross-chunk
geometry duplicates are rejected; `beginWindow` drops an incomplete previous
generation's partial rows and prunes `maxClaimRev` to the retained
conversations (bounded across rapid generation switches); an observed claim
badge never regresses.

Server-side shapes verified by read-only inspection (2026-12-23): `Ready`
uses `anchorHit = page.anchorHit || anchor.isEmpty` and is never ACKed;
`M2Session.buildParts` emits geometry (labels stripped) → labels overlay
(same slots) → overscan (both edges), with each row's `slot` being its
window-relative index (a contiguous 0..n-1 run); `M2Diff` emits keyed
upsert/remove/claim/reorder/summary in the new DFS order with `before` =
the FOLLOWING row's id.

### M2NodeRecord

Superset of the M1 node shape plus progressive fields. Unknown keys are
rejected (strict):

```json
{"id":"<identifier>", "born":<number>, "state":"<string ≤32>",
 "parent":"<id>"?, "conversation":"<id>"?, "assignment":"<string ≤500>"?,
 "badge":"<string ≤32>"?, "topLevelCanvas":true?,
 "depth":<int ≥0>, "severity":<int ≥0>, "slot":<int 0…499, default 0>,
 "folded":<bool, default false>,
 "aggregateRuns":<int ≥0>?, "aggregateActivity":<int ≥0>?,
 "claim":{"owner":"<actor>"|null,"claimRev":"<n>"}?}
```

- **`slot` is the row's index in the page (0…499).** The server sends parts in
  DFS order (A's `WindowPage.nodes`); the client **preserves that order by
  slot** for parts and patches — it never re-sorts the page globally. An
  `upsert` whose `slot` changed moves the row.
- Mapping from A's `WindowNode`: `born`←`birth`, `state`←`status`,
  `conversation`←`conversationId`, `aggregateRuns`←`descendantCount`,
  `aggregateActivity`←`latestActivity`. Roots: C sends the canonical
  conversation id.
- Claim observation rule (M1): an authorized conversation row always carries
  `claim`, including when free; hidden rows carry none. **Non-regression
  guard (client):** an `upsert`/`claim` whose `claimRev` is older than the
  newest revision seen for that conversation updates the internal max but
  NEVER writes a stale badge over the current one.
- **Current semantics clarifications (M6 REAL-5, 2026-12-25/26 — recorded by
  worker D from the coordinator record; historical text above preserved):**
  - Wire **`born`** and **`HistoryRow.t`** are **milliseconds**.
  - Enriched non-Aggregate **`state`** is the **exact detailed lower-case
    `RunInfo.state`** (recordless: Failed root → `failed`, Settled →
    `finished`, Growing and missing Run → `unknown`); otherwise the
    **original coarse status**.
  - **Resolved display title** (assignment-authorized): own recorded summary
    → own agent assignment → nearest authorized visible canvas assignment →
    `<name>` fallback.
  - **Normalized wire:** bounded **max 500**, **UTF-16 surrogate-safe**.
  - **Geometry band strips `info`/`claim`/`assignment`.**
  - **Aggregate:** only the **actual cluster count + instruction** from the
    public numeric summary — **NO individual label/badge**.

### M2PatchOp

```json
{"op":"upsert","node":{...M2NodeRecord}}
{"op":"remove","nodeId":"<id>"}
{"op":"claim","nodeId":"<id>","owner":"<actor>"|null,"claimRev":"<n>"}
{"op":"reorder","nodeId":"<id>","parent":"<id>"|null,"before":"<id>"|null,"severity":<int ≥0>}
{"op":"fold","nodeId":"<id>","folded":<bool>}
{"op":"summary","nodeId":"<id>","runs":<int ≥0>,"activity":<int ≥0>}
{"op":"newRoots","count":<int ≥0>}
```

**`reorder.before` is the id of the row FOLLOWING the reordered row in the
NEW DFS order** (`null` = last) — the server's `M2Diff` emits it from the
fresh page (`followingInOrder`), and operations are emitted in the new DFS
order (removals first, then one ordered group per surviving row). The client
places the reordered row **immediately before the record whose ID equals
`before`** — keyed by id, NEVER by record identity — so reversed-sibling
swaps (two `reorder` ops whose `before` ids reference each other's new
positions) reproduce the new order exactly under sequential application. An
unknown `before` id appends last (defensive); a missing `nodeId` is a no-op.

`newRoots` announces offscreen new top-level items (the server's answer to
"A new root appears while the reader is scrolled down"): the new-items
indicator is **count-only** (it shows the server's actual offscreen count,
only when the reader is scrolled) — **the camera is NEVER shifted by the
count** (a deep watch's visible slots do not move on insertion; the origin
rebase below keeps the anchor's screen position regardless). Position
continuity is maintained by the **app-continuous origin rebase** (§6): the
window ORIGIN moves by the anchor's ACTUAL stable-ID slot delta when a
replacement window (or an in-generation `remove`/`reorder` patch) shifts the
anchor's slot — the camera is untouched, so `data-world-top` stays monotonic
across replacements. A `remove` of a retained/selected node does not drop the
selection (evicted cards remain selectable by ID).

**In-window new roots (browser-owned, DISJOINT from `newRoots`).** The
server's `newRoots` probe counts only roots OUTSIDE the extended page
(`newRootIds -- freshWindowIds`). A root that arrives INSIDE the retained
window but ABOVE the visible viewport (the reader scrolled to row 8000 while a
new root lands at row 501, still within the anchor±80 page) is an `Upsert` the
server never counts. The browser therefore derives an **in-window new-root
hint** from the projection: an `Upsert` of a `depth == 0` node NOT previously
retained (`existing.isEmpty`) is a hint (`M2Projection.State.inWindowNewRoots`;
additions-only — a re-Upsert never duplicates, a `Remove` never inflates,
`beginWindow` (and the app-side re-watch) clears it so a fresh generation
never leaks hints, and **displaced PRE-EXISTING roots are never arrivals**:
the server diff re-Upserts surviving rows whose slot/shape changed, but the
projection keys on PRIOR RETENTION (`existing.isEmpty`), never row movement. `M2Stream` passes the hint ids to the app, which counts them into
the SAME indicator ONLY when the root is retained (`slot >= 0`), lies ABOVE the
visible range (`slot < visible.from`) and the reader is **scrolled**
(`-offsetY > 1`) — via the pure `ForestLayout.countNewRootsAboveViewport`. At
the top the count is NEVER taken and the camera is NEVER compensated (the §6
top-insertion exception owns the top). The two sources are disjoint by
construction, so no root is double counted.

## 5. Semantic zoom and rendering detail (client-owned; plan §4.4–4.5)

- Stages: `aggregate` → `compact` → `full`. Hysteresis thresholds (pure logic
  in `darkforest.screen.m2.ZoomStage`, tested both platforms): full→compact
  below 0.55, compact→full above 0.65, compact→aggregate below 0.22,
  aggregate→compact above 0.28; scale clamped [0.05, 8.0]. Only settled
  transitions notify, and each is replaced by an **advanced-generation
  `m2.watch`** (never a same-generation stage change).
- **Aggregate rows are roots only — no claim badge, no label.** Clicking an
  aggregate row MUST zoom to that member cluster via a fresh compact/full
  `m2.watch` anchored at that root — it is NOT a claim action. Only a resolved
  conversation can be claimed.
- **Compact:** individual nodes. **Full:** full cards with labels (glyph
  atlas).
- Stage painting: geometry first, labels overlay the same slots, overscan adds
  surrounding slots (prefetch within one screen, biased toward motion). No
  blank seam between stages: the previous stage's retained geometry keeps
  rendering until the replacement geometry arrives.
- **Dirty-scene signature includes world geometry:** the GL scene is re-pushed
  (`setScene`) only when the signature changes, and it hashes each visible
  card's `id`, **`worldX`/`worldY`**, state/owner/severity/label AND every
  visible edge's world coordinates + clipped flag. A window rebase moves
  `worldY` (origin shift) without changing id/state/label, so WITHOUT the
  coordinates a rebase would wrongly SKIP the re-push and leave hit-rects (and
  rendering) at STALE positions — picking would hit the wrong row. The
  signature stays bounded to the visible window (picking diagnostics:
  `data-window-origin-y` + `data-visible-slots`, §10).
- Camera: wheel pans (bidirectional), drag pans, keyboard pans/zooms
  (`+`/`-`/`0`, arrows, PageUp/Down); **ctrl+wheel (trackpad pinch) and
  two-pointer pinch zoom, pointer-anchored**; reduced motion
  (`prefers-reduced-motion: reduce`) snaps without interpolation. **Every
  gesture coordinate (zoom anchor, pinch midpoint, local point) and every row
  bound / viewport height uses the ACTUAL canvas rect** — never the region box
  or the mount container. **Pointer drag is threshold-based (4 CSS px):**
  below the threshold the gesture is a click — pointer capture is never taken,
  so row/button clicks are never swallowed by the pan layer; capture starts
  only once the drag actually begins. Windows are bidirectional with overlap
  reuse/retention under the bounded cache (`RetainedBands`, 32 MiB); evicted
  cards remain selectable by ID.
- **Window refetch coalescing (client):** a replacement watch is sent when
  (a) an explicit override applies (settled stage change, cluster zoom,
  anchor-loss recovery, fold toggle), (b) the top visible row has moved
  **≥ 40 rows** (band distance) from the last refetch's committed anchor —
  measured from the committed anchor, so panning never re-triggers per row and
  rapid reversals cost nothing, working down AND back up across arbitrarily
  many generations, or (c) the viewport is within **10 rows** of a window edge
  AND the server's `hasMoreBefore`/`hasMoreAfter` says more rows exist there
  (never refetch into a known edge). The coalescing key is
  `(stage, GLOBAL anchor id, fold-set hash)` — never a local region index that
  resets after each replacement. A pending jump-to-top suppresses the
  pan/edge triggers (overrides still pass).
- **Jump to top** (new-root indicator click): snap the camera, clear the
  count, and re-watch `anchor=null` (the ACTUAL latest top — never the local
  first retained row); the replacement window puts slot 0 at app world Y 0
  (the TOP stays at the top — the origin resets to 0, no delta compensation).
  Repeated generation advances work down and back up across arbitrarily many
  pages.

## 6. Edges, anchors, folds (client derivation)

- **Edges are derived by the client** from `parent` presence: a node whose
  parent is outside the current row set renders a **clipped** edge to the
  window boundary (no blank seams). There is no wire `edges` array.
- Anchor handling: client sends `anchor=null` at top, `anchor=Some(topRowId)`
  when scrolled. **App-continuous world coordinates (client):** rows render at
  `windowOriginY + slot·pitch` (an app-continuous world Y), and the camera's
  `data-world-top` (−offsetY) is the reader's scroll position in those
  coordinates. **Origin rebase (client):** on EVERY Live projection update —
  generation replacement, resubscribe after reconnect/gap, AND in-generation
  `remove`/`reorder` patches — the window ORIGIN moves by the anchor's ACTUAL
  stable-ID slot delta (`origin += (oldSlot − newSlot)·pitch`) so the anchor
  keeps its app world position; the CAMERA is NEVER shifted, so
  `data-world-top` stays monotonic across replacements (no snap-back) and
  content stays continuous (no blank seams, no dropped ancestry). The
  INITIAL window places a saved anchor at the restored view position; a
  pending jump-to-top (or `anchor=null`) puts slot 0 at app Y 0 (the TOP stays
  at the top — new roots simply become the top). **Top compensation
  exception:** when the camera is already at the top, the origin delta for an
  insertion ABOVE the anchor (its slot rises because a new root slid in at
  slot 0) is SKIPPED, so that new root becomes the new top instead of being
  pushed above the viewport; stable-anchor compensation still applies at
  scrolled offsets. Because every origin update
  is an integer multiple of the 80 px pitch, the row phase under a snapped
  `data-world-top` is origin-independent. `m2.ready.anchorHit=false` ⇒ use
  `anchorNeighbor` (A's deterministic nearest visible row) or compute the
  nearest visible row, RE-ANCHOR there with a recovery watch, and announce.
  Patch-time `m2.anchorLost` ⇒ the same real nearest fallback.
- **GL geometry conventions (renderer, real pixels):** a card's `worldX/worldY`
  is the card's **TOP-LEFT** corner in the Y-down world — the SAME convention
  as the hit rects (`__dfHits`), the glyph anchors, the DOM band list and the
  edge endpoints; the instanced card quad extends `(corner + 0.5)·size` FROM
  the instance position (never centered on it). Edge instance buffers own
  **6 floats per edge** (2 vertices × `[x, y, clipped]`; stride `j·6` — a
  3-float stride overlaps consecutive edges and connects wrong endpoints).
  Glyph quads sample the atlas with the quad's screen-top at the atlas cell
  TOP (labels never render flipped). The canvas backing store is resized
  **only when its size actually changes** (setting `canvas.width/height`
  resets the drawing buffer — a per-frame reset is forbidden churn). GLSL ES
  numeric literals interpolated into shader sources ALWAYS carry a decimal
  point (`glslFloat`). Program build failures are counted
  (`__dfGlM2ProgramBuilds` / `__dfGlM2ProgramFailures`) and logged loudly;
  a frame never draws through a broken program.
- **Deep-indent cap (client):** world/DOM indent stops growing past depth 12
  (the card width stays on screen however deep the window runs).
- Folds are per-view client state sent with every `m2.watch` (≤64 ids). The
  fold control is per row view: it is shown for any row that can fold OR
  unfold — a row with children in the current projection **or currently
  folded** (a folded node has NO children in the projection by design, so the
  control MUST NOT disappear when folded, or the subtree could never be
  unfolded again). Only aggregate rows and true leaves hide it. A fold toggle
  always forces a fresh advanced-generation watch at the current anchor (the
  fold-set hash rides the coalescing key).

## 7. Closed M2 layout names

`m2.watch.layout` ∈ {`"workspace-v1"`}. Unknown names are a client-side decode
refusal and a server-side `m2.reset`/close. Zoom is a real browser-owned
camera control, not a layout command.

## 8. Bounds and counters (strictly validated on decode, both sides)

| quantity | bound |
|---|---|
| `before` + `after` (window rows) | ≤ **499**, each ≥ 0 |
| `folds` per watch | ≤ **64** ids |
| `depth` | 1 … 64 |
| history `limit` | 1 … 200 (server may cap lower via `m2.supported.historyLimit`; A validates 1…500) |
| history `cursor` | string ≤ **512**, bounded charset |
| `slot` per node | **0 … 499** (default 0) |
| `nodes` per part | ≤ 128 |
| `rows` per `m2.historyPage` | ≤ 200 |
| `operations` per `m2.patch` | ≤ 256 |
| pre-ready buffered deltas | ≤ 256 KiB and ≤ 256 ops, else resync |
| `bytes` in `m2.applied` | ≥ 0 (actual UTF-8 length of the consumed frame) |
| all counters | canonical decimal strings, 0 … 2^63−1 |
| client inbound queue | 1 MiB (M1 cap, unchanged) |

## 9. Recovery, selection and state rules (client)

1. **Gaps / stale base / journal loss** ⇒ resnapshot (re-send `m2.watch` at
   the current generation + 1; history re-watches on its own slot). Never guess.
2. **Generation:** exact match per slot; newer generation cancels superseded
   work; late frames from older generations are discarded before state changes.
3. **Selection / resolve:** selecting a progressive row pins the observed
   revision exactly and sends `m2.resolve`; the **resolved target feeds the
   same inspector, `model.selection` and history rows/commands** as M1 (not a
   no-op selection on a missing M1 id). **The resolved target persists while
   OFFSCREEN:** an evicted (or never-rendered) resolved target still builds
   the inspector row, pin and command target from the resolve outcome alone.
   **A resolve outcome is applied at most once per command** and only while it
   still correlates to the current selection; stale correlations are dropped
   (a stale outcome never overwrites a later selection or badge). **Claim/
   release stay disabled until the selection is resolved** and when the
   resolve is `unavailable` (no phantom selection). **An explicit
   refresh-selection SYNCHRONOUSLY closes the Claim/Release gate** (inspector
   and pinned revision stay intact, but no action runs on the pre-refresh
   pin); it re-opens ONLY when that EXACT command's fresh outcome commits for
   the CURRENT selection — a response superseded by a newer refresh or a
   deliberate re-selection is dropped and never re-opens it (monotonic command
   correlation, incl. same-id re-select). Refresh is explicit only (it
   advances the pin ONLY when strictly newer; an own successful claim/release
   NEVER moves the pin — recapture stays a deliberate refresh or re-selection).
   A **restore** resolve preserves the EXACT saved revision — even when the
   live revision increased.
   Selection survives eviction. Offscreen command results settle (M1 receipt
   rules: historical receipts never regress a badge).
4. **History:** newest-first pages; paging mutates the inspector history;
   reset/reconnect **purges** history pages (bounded map, no unbounded
   accumulation anywhere: history pages ≤ **4 node ids** (oldest evicted
   first) and ≤ **200 rows per node**, resolve outcomes ≤ **64**, pending
   commands ≤ **128**, resolved-target node map ≤ **256**).
5. **HMR:** camera, folds, anchor, selection pins AND the window/history
   generation counters persist in the versioned UI state (**version 5**; old
   shapes are discarded, never merged); listeners are attached once (no
   duplicates) and ALL GL resources are disposed on teardown (context loss
   accounts every destroyed object as freed immediately — the identity
   `allocated − freed == live` stays exact, and a context-restore rebuild
   redraws with correct accounting); the M2 renderer keeps its own
   window-scoped counters (`__dfGlM2`, `__dfGlM2Counters`) and never fakes the
   M1 counters (`__dfGl`). Real **numeric redraw/context diagnostics** (no fake
   signals) let e2e prove a post-restore redraw: `window.__dfGlM2DrawAttempts`
   (frames the draw pass processed), `window.__dfGlM2Redraws` (frames that
   rendered geometry — attempts > 0 with redraws == 0 means an empty/broken
   frame drew, attempts == 0 means no draw at all), `__dfGlM2ContextLosses` /
   `__dfGlM2ContextRestores` (event counts), `__dfGlM2ProgramBuilds` /
   `__dfGlM2ProgramFailures` (program build attempts vs failures — makes
   "built 3, live 2" discriminating; every failure is also logged loudly).
   A restore re-acquires the
   context, rebuilds from retained data (a loud console error fires if the
   rebuild is incomplete), then **repaints the retained scene immediately
   with the last known frame, INDEPENDENT of the app's dirty-signature /
   scheduling path**; the app RAF still re-pushes `setScene` (the retained
   selection is re-applied). No lower bounds, no weakening.
   **The saved selection is NOT a viewport anchor (v5):** the versioned UI
   state persists a bounded **visible view locator** — the top-most visible
   row's stable id, its ACTUAL app-world Y, the camera worldTop and ≤24
   visible stable ids (ids + numbers ONLY; never rows) — SEPARATE from the
   selection pin. A remount restores the **same camera, stage, true anchor
   and offset** from the locator (the first window anchors there and the
   origin rebase places the anchor at its saved app-world Y); an on-screen
   selected card never jumps to worldTop and row presence/absence does not
   flip across the remount, so offscreen command receipts settle with exact
   notice semantics. Legacy/first visit (no locator): fall back to the saved
   selection anchor, then the current selection; the pin is never advanced
   silently.

## 10. DOM selectors (additive; M1 §7 table frozen and unchanged)

Row identity on the progressive surface:

| Selector | Meaning |
|---|---|
| `#forest [data-m2="active"]` | progressive mode is active |
| `[data-region="progressive"]` | the progressive viewport region |
| `[data-m2-id="<nodeId>"]` | **every** progressive row: the actual stable node id (A's `NodeId`) |
| `[data-node="<id>"]` | M1-compatible row key: **roots carry their conversation id** (e.g. `conv-oak-target`); **children carry the actual node id** |
| `[data-selected="true"]` | selected row (M1 convention) |
| `[data-claim-rev]` / `[data-claim-owner]` | M1 badge convention (roots only at aggregate stage: no badge there) |
| `[data-aggregate-runs]` / `[data-aggregate-activity]` | aggregate run count / activity (aggregate stage only; the accessible count/activity of an aggregate row — aggregate rows carry no GL label and no badge) |
| `[data-action="fold"]` | per-view fold control on a row that has children |
| `[data-action="zoom-in"\|"zoom-out"\|"zoom-reset"]` | real camera controls |
| `[data-action="history-more"\|"history-newer"]` | independent history paging |
| `[data-history-row]` | history rows (M1 convention) |
| `[data-indicator="new-root"]` | new-items indicator (present only when count > 0 and not at top); counts the server's offscreen `newRoots` PLUS in-window roots that newly arrived above the visible range while scrolled (§4); click scrolls to top |
| `[data-indicator="scrolled"]` | `"true"`/`"false"`: viewport not at top |
| `[data-notice="anchor-lost"\|"resnapshot"\|"resolve"\|"revoked"]` | announcements (role=status) |

Rendered probes on `[data-region="progressive"]` (live, for e2e `window` /
`zoom` / `stream-recovery`):

| attribute | meaning |
|---|---|
| `data-generation` | current window generation (decimal) |
| `data-phase` | `idle`\|`snapshot`\|`live`\|`resyncing` |
| `data-stage` | current settled stage |
| `data-retained-bytes` | actual retained byte accounting of the band cache |
| `data-world-top` | world Y at the viewport top (camera/anchor state) |
| `data-window-origin-y` | app-continuous window origin Y (rows render at `origin + slot·pitch`); honest, synced with every rebase |
| `data-visible-slots` | bounded picking metadata of the last drawn frame: visible slot range, pitch and window origin |
| `data-camera-scale`, `data-camera-x`, `data-camera-y` | camera transform |
| `data-anchor` | anchor node id or `""` (top) |
| `data-motion` | `reduced`\|`normal` |
| `data-folds` | number of per-view folds |
| `data-band-stage` / `data-band-kind` | rendered band stage/kind |

JS-visible probes: `window.__dfHits` (JSON string of CSS-px card rects
`[{id,x,y,w,h}]`, updated every drawn frame), `window.__dfGlM2` (M2 renderer
resource counters, window-scoped: live per-category counts `buffers`/
`programs`/`textures`/`shaders`, total `allocated` (number) and total
`freed` — a hybrid object exposing per-category counts (`buffer`/`program`/
`texture`/`shader`) AND numeric coercion (`valueOf`) to the total — plus the
per-category `allocations` object; the M1 `__dfGl` counters are never touched
or faked), and `window.__dfGlM2Counters` (the flat internal counter state).
Numeric redraw/context diagnostics (single-number fields, kept OUT of the
`__dfGlM2` identity probe): `window.__dfGlM2DrawAttempts`,
`window.__dfGlM2Redraws`, `window.__dfGlM2ContextLosses`,
`window.__dfGlM2ContextRestores`, `window.__dfGlM2ProgramBuilds`,
`window.__dfGlM2ProgramFailures`.

Accessibility: the progressive region renders a real Laminar list for the same
bounded range (rows focusable, `role="button"`, Enter selects); the canvas is
`aria-hidden` and an enhancement; **canvas picking is wired to selection**
(click → hit-test → select). WebGL2-unavailable fallback: the list alone is
the whole representation.

## 11. Module boundaries (unchanged ownership)

- `wire/src/main/scala/darkforest/wire/`: `M2Protocol.scala` (ADTs incl.
  `folds`, `slot`, `NewRoots`, limits 499/512/64), `M2Codec.scala` (strict
  codec + routing scan), `m2/M2Projection.scala` (pure state machine: exact
  generations, readiness validation, slot order, counter-0 baseline, claim
  non-regression, bounded buffers/maps). M1 `Protocol.scala`/`WireCodec.scala`
  untouched.
- `core/src/main/scala/screen/m2/`: `ZoomStage`+hysteresis, `WindowSpec`,
  `Camera`, `RetainedBands`, `ForestLayout` (pure; **no core edits this round**
  — A builds core concurrently; later explicit slot only).
- `browser/src/main/scala/darkforest/browser/`: `M2Stream` (window+history
  slots), `ForestCameraInput` (wheel pan / ctrl-wheel+pinch anchored zoom /
  drag / keyboard / reduced motion), `ProgressiveScene` (instanced WebGL2),
  additive `ForestApp`/`ProtocolClient`/`UiState`/`Model`/`Main`.
- Server (C): implements §1–§6 against A's read algebra; capability via the
  `m2:` hello prefix; projection counters from ZERO; per-frame ACK semantics.