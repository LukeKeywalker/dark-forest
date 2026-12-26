# e2e/m2-contract.md — M2 progressive-forest e2e dependencies (executor D)

Authored by executor D (e2e/** owner) for the M2 Progressive-forest milestone.
This file records every DOM, schema, protocol and fixture dependency the M2 e2e
cases rely on, so a future change to `browser/`, `server/` or `wire/` knows
exactly which e2e assertions it would break. Synthetic data only; the
disposable fixture is owned by this suite.

**Canonical `--case` names** (registered identically in `e2e/run` `CASES_ALL`,
`e2e/harness/main.mjs` `CASES` and `e2e/coverage.json`):
`claim-race`, `claim-lifetime`, `stale-owner`, `access`, `m2-window`,
`m2-zoom`, `m2-stream-recovery`. Optional aliases `window` / `zoom` /
`stream-recovery` resolve onto the canonical M2 names in both `e2e/run` and
`main.mjs`. `e2e/run` runs a fail-closed attestation BEFORE any launch: the
three case-name sources must agree exactly and every coverage id must exist as
a `Recorder.record` call in `main.mjs`; any divergence aborts the run.

## 1. DOM / selector dependencies (source: browser/src/main/scala/darkforest/browser/ForestApp.scala)

Stable selectors the M2 cases read (all produced by the real production app):

| Selector / attribute | Meaning | Used by |
|---|---|---|
| `[data-m2="active"]` | progressive mode activated by `m2.supported` | all M2 cases (openM2App gate) |
| `[data-region="progressive"]` | the progressive surface container | all M2 cases |
| `data-phase` on the region | `idle`/`snapshot`/`live`/`resyncing` (lowercased Phase) | readiness + recovery waits |
| `data-stage` | settled `ZoomStage` wire key (`full`/`compact`/`aggregate`) | zoom stage transitions |
| `data-generation` | current window generation (decimal string) | generation-advance assertions |
| `data-world-top`, `data-camera-scale/x/y` | camera probes (`-offsetY`, scale, offsets) | traversal, anchoring, drift |
| `data-anchor` | anchor of the latest refetch ("" at top) | anchor-lost subtest |
| `data-motion` | `reduced` / `normal` (prefers-reduced-motion) | zoom-reduced-motion |
| `data-folds` | fold count (decimal string) | fold/unfold |
| `[data-m2-id]` | stable node id on every row | row identity everywhere |
| `[data-node]` | conversation id when present else node id (roots carry the conversation) | M1 badge reuse on M2 surface |
| `[data-selected="true"]` | selected row | selection assertions |
| `[data-indicator="new-root"]` | new-root count button (text "N new conversation(s) above — jump to top"); rendered ONLY while count > 0 | newroot subtests |
| `[data-indicator="scrolled"][data-value]` | "true"/"false" while `-offsetY > 1.0` | traversal |
| `[data-action="fold"]` | per-row fold toggle (hidden when the row has no children / aggregate) | fold/unfold |
| `[data-action="zoom-in|zoom-out|zoom-reset|history-more|history-newer|claim|refresh-selection|release"]` | controls (M1 inspector reuse) | zoom + claim flows |
| `[data-claim-rev]` / `[data-claim-owner]` | M2 row claim badge (attribute = revision; owner sibling); AGGREGATE rows carry NO badge and NO label | badge assertions |
| `.m2-notice` + `data-notice` | M2 notice area; attribute = kind (`resnapshot`, `anchor-lost`, `resolve`, `revoked`) | recovery + anchor-lost |
| `[data-history-row]` | inspector history rows (`data-history-row` = event kind) | history subtest |
| `.summary` | inspector summary text (`Selected <id> (conversation <c>) at observed revision <rev>.` or `No conversation selected.`) | resolve pin |
| `canvas.progressive-canvas` | the WebGL2 canvas (aria-hidden; band list is the representation) | GL hit/pixel evidence |
| `window.__dfHits` | hit rects `{id,x,y,w,h}` (canvas-local CSS px) published as a **JSON STRING** (`js.JSON.stringify`) — readers MUST `JSON.parse`; republished per drawn frame | GL hit selection + drift |
| `window.__dfGlM2` / `__dfGlM2Counters` | GL resource counters in their OWN namespace (M1 `__dfGl` stays exact) | context loss/restore |

Notice text formats relied on (read from the CURRENT browser sources; a wording
change fails loudly, not silently):
- anchor-lost: `Anchor <id> is no longer retained. Nearest visible: <id|none>.`
- resnapshot: `View gap or stale base detected; resubscribed to the current window.`

Geometry note: `drawProgressive` sizes the drawing buffer against the ACTUAL
canvas rect (`canvas.getBoundingClientRect()`), so hit rects stay aligned with
the drawn surface. The accessible band list, however, is laid out against the
full container height — the DOM row list is therefore a SUPERSET of the rows
painted on the GL canvas. Assertions that need a painted row use `window.__dfHits`
(canvas-visible rows); DOM-slice assertions use `[data-m2-id]`.

## 2. Schema dependencies (disposable fixture; migrations V1–V4)

- `nodes` (V2): `kind IN ('Root','Run')`, `conversation_id NOT NULL`,
  `birth`, `severity`, `hidden`, `workspace_id`. **Growth fixture**: 500 roots
  `n-win-g000..g499`, EACH mapped to its OWN real conversation
  `conv-win-g000..g499` (runs share the root's conversation, like the seed);
  workspace `oak`; births `49 - index` (STRICTLY below every seed root birth
  50–300, so roots order `birth DESC` == newest-first with no id tie-break);
  several LONG subtrees crossing window boundaries (`n-win-g000` 130 children,
  `n-win-g001` 70, `n-win-g002` 50, others 2) — 1751 visible rows total,
  HUNDREDS more than the maximum actual watch (`MaxWindowRows` 499).
- `node_flat` (V3): the DFS projection (`root_sort_key = -root birth`,
  `sibling_rank`, zero-padded 9-digit `path`, `path_ids`, `hidden`/
  `chain_hidden`, `vdc`, `latest_activity`). Hidden resolution is ALL-KINDS
  (mirrors `ProjectionOps.resolvedHidden`): a node is hidden by its own flag OR
  by ANY conversation it belongs to (for a Run, its OWN conversation_id) — not
  Roots only; the fixture's recursive walk applies the conversation check to
  every child, not just Roots. **JVM-internal maintenance**
  (`ProjectionOps.rebuild` at seed; `refreshAfterTopology`/
  `refreshEventActivity` per mutation). Fixture scripts therefore mirror
  `ProjectionOps.rebuild` in SQL (see §5). `win-sql-baseline-flat` compares the
  table against `expectedDfsOrder()` independently, so any fixture/projection
  divergence fails loudly rather than silently.
- `node_events` (V2): per-node history; newest-first keyset paging on
  `(source_time, seq)` DESC (PgStore.readHistory). History fixture batches are
  committed atomically with a journal row.
- `node_graves` (V2 + **V4 grave trust**): positional memory for removed
  anchors — the deterministic nearest fallback depends on them (preceding row
  preferred, then following). **V4 DENY-BY-DEFAULT**: a grave whose scope was
  never recorded (NULL `own_conversation_id` / `root_conversation_id`) is
  REDACTED by the read-side trust filter, so the removed anchor degrades to the
  window-start shape (never "unconstrained"). `removeNodeScript` therefore
  mirrors `PgStore.removeNode` + spec A1.4.3 exactly: it records `hidden`
  (mirroring `nodes.hidden`), `own_conversation_id` (the removed node's
  conversation) and `root_conversation_id` (the TRUE root ancestor's
  conversation) from ACTUAL pre-delete ancestry; retains ONLY structurally-
  trusted graves (`chain_ok`: every hop in the subject forest/workspace,
  unhidden, sound kind/parent shape, parent exists, conversation visible); and
  OMITS hidden-chain rows (a raw script bypassing `removeNode` must be explicit
  — spec A1.4.3 #2: set hidden=TRUE or do not inject; this script omits them).
  It also clears any stale grave for the removed ids before re-inserting
  (remove→add→remove leaves no stale scope). `win-anchor-lost-fallback`
  asserts the grave's V4 scope directly in the DB (independent of the server).
- `journal` (V1+V3): `commit_head` BIGINT (unique per forest) = the commit
  position; coverage = `MAX(commit_head)`; `covers(after, through)` counts rows
  with `commit_head ∈ (after, through]`. Fixture mutations write one journal
  row per commit with `commit_head = new head`, `rev_before == rev_after ==`
  conversation claim_rev (topology never advances the claim revision),
  `owner_after` from the conversation. `journalEvidence` validates the schema,
  cause vocabulary, head uniqueness/monotonicity and owner parity SQL-scoped.
- `forests.head`: advanced under the forests-row lock by `commitTailScript`
  (mirrors `PgStore.updateHead`); `pg_notify('darkforest_journal', forest)` is
  an OPTIONAL wake hint (`notify: false` exercises the server's bounded polling
  path — `sr-absent-notify-patch`).
- `conversations`: claim authority (owner/claim_rev); each growth root carries
  its OWN conversation; `conv-oak-target` stays free at rev 7 until a case
  claims it.
- Read gating: `readGrantExists` = `membership_grants` on
  (forest_id, actor_id, workspace_id, permission='Read'); hidden/foreign
  conversations yield EMPTY history pages (no revision leak) and `Unavailable`
  resolve results (no owner/revision/conversation) — asserted by the denial
  subtests (the denial echoes ONLY the requested id).

## 3. Protocol dependencies (wire/src/main/scala/darkforest/wire/{M2Protocol,M2Codec}.scala)

- Capability: M1 `hello` with clientId prefix `m2:` → server sends `welcome`
  then `m2.supported`. One real M2 stream per tab; the harness raw sessions use
  `m2:harness-...` clientIds.
- TWO independent subscription slots: the WINDOW slot (one `subId` per session,
  generations advance per watch) and the HISTORY slot (separate `subId` AND
  generation; re-watched on reconnect/gap; pages ACK `through="0"`).
- Snapshot segmentation (CURRENT server behavior): ONE bounded read segmented
  into bands — geometry first, labels overlaying the SAME slots, then overscan
  around the FIRST or anchor row using ACTUAL absolute slots. Parts carry
  `seq`/`total`/`stage`/`band`/`watermark`; nodes carry ABSOLUTE `slot`; the
  client places by slot (no global re-sort). `collectWindowParts` dedupes by id
  (labels overlay geometry) and orders by slot.
- **Extended read parity** (server `M2SessionState.extendedParams`): the ONE
  bounded read is made with an EXTENDED budget — each side grows by
  `extra = max(0, min(MaxOverscanRows 32, (MaxWindowReadRows 500 -
  (before+after+1))/2))`. So an app `before/after = 80/80` watch actually reads
  `112/112` → a page of up to `112+1+112 = 225` rows (NOT 161). Anchor-null
  reads use `startWindow` parity: the FIRST `after+1` rows from the top (the
  `before` budget is unused above the top) → `113` rows for 80/80. The
  independent SQL read (`sqlWindowPage`) MIRRORS this exact extended budget and
  the server's page assembly (pre keyset `take(before).reverse()` to DFS order,
  anchor row, post keyset `take(after)`), so `proto.rows == sql.rows` holds for
  the same request. Bounded-read assertions cap at the engine read cap (500),
  never the core budget (161), and always `< expected.length` (no whole-forest
  download).
- Frame types: client `m2.watch|unwatch|history|resolve|applied`; server
  `m2.supported|opened|chunk|ready|patch|historyPage|resolve(result)|anchorLost|reset`.
  Every frame carries `"v": 1`. `m2.resolve` is both request and result
  (matched by `commandId`).
- Exactly one `m2.opened` per generation with `seq` 0,1,2,…; `m2.ready` only
  when all parts arrived (an incomplete snapshot forces
  `resnapshotNeeded = incompleteSnapshot` — relied on by
  `sr-omit-chunk-resnapshot`, which drops the final chunk at release). Baseline
  projection counter is ZERO after ready; a patch `base` must equal the
  projection (`sr-bad-base-resnapshot` corrupts it to base+1), `next > base`,
  `through` nondecreasing; stale generations are discarded (relied on by
  `zoom-held-obsolete-chunk`: a held chunk is delivered AFTER the app advanced
  to a newer generation, and the generation guard drops it).
- Stage changes REPLACE the window at an advanced generation (no
  same-generation stage frame) — relied on by every zoom subtest.
- Input model (CURRENT browser): plain wheel = PAN (content follows the scroll,
  `Camera.panBy`, CLAMPED to content bounds `[0, contentHeight]`); ctrl-wheel
  (and trackpad pinch) = pointer-anchored ZOOM, factor `exp(-deltaY * 0.01)`;
  drag = grab-pan (clamped); keyboard `+`/`-`/`0`/arrows/PageUp/PageDown drive
  the same camera. Pan is content-CLAMPED: `worldTop` stays inside
  `[0, contentHeight(count)]` (traversal asserts worldTop == 0 past the top).
- Hysteresis (core `ZoomStage`): full→compact < 0.55, compact→full > 0.65,
  compact→aggregate < 0.22, aggregate→compact > 0.28; only SETTLED changes
  notify (relied on by `zoom-rapid-reversals`). Keyboard step 1.25; camera zoom
  is pointer/centre anchored exactly (`Camera.zoomAt`, ≤ 2 CSS px budget).
- Credit ledger: STRICT per-entry FIFO — one `m2.applied` per consumed
  opened/chunk/patch with the frame's ACTUAL UTF-8 byte count, matched by bytes
  + through + subId + generation; non-matching ACKs are ignored and counted
  (never an error). Raw harness sessions ACK exactly (`ackFrame`); superseded
  slots release their queued credit.
- Journal gap: coverage regression (prune to empty), head regression, `covers`
  failure or empty coverage reset BOTH slots (`sr-journal-gap-exhausted`,
  `sr-fault-slots-active-reset`). `pruneJournalScript` deliberately adds NO
  commit row (coverage must regress).
- Limits relied on: `MaxWindowRows` 499, app window budget 80/80 (page ≤ 161
  rows; `WindowDepth` 32), `MaxHistoryLimit` 200, history page limit 50
  (browser `HistoryPageSize`), `MaxSlot` 499. Bounded-read assertions
  (`win/zoom-bounded-window-reads`, `sr-bounded-window-no-forest-download`)
  never download the whole forest.
- M1 interop: `command`/`lookupReceipt` still work on progressive sockets;
  `result`/`receipt` frames drive the M1 notice path (`sr-cmd-ack-lost-offscreen`
  loses the `result` and recovers via `lookupReceipt` after a real HMR remount;
  the actual receipt send is compared against the command count via the SQL
  receipts table).

## 4. Fault-injection boundary (e2e/harness/m2.mjs `m2FaultInitScript`)

A page-level WebSocket interceptor installed via `addInitScript` BEFORE first
navigation wraps EVERY WebSocket the app creates (current + every remount
reconnect) at the `onmessage` boundary. TWO hold slots — `window` (all window
slot frames: opened/chunk/ready/patch/anchorLost/reset) and `history`
(historyPage). Config: `holdWindow {generation?, only?: parts|patch|all,
dropSeq?, dropLast?, corruptBase?}`, `holdHistory {only?: pages}`. Release-time
fault injection (deterministic, at the delivery boundary):
- `dropLast`/`dropSeq`: that part is DROPPED on release (never delivered;
  counted `discardedStale`) — `dropLast` omits the final chunk so the app sees
  `incompleteSnapshot`;
- `corruptBase`: `m2.patch` frames get `base+1` on release (a genuinely bad
  base; the app must request a resnapshot).
Runtime controls: `window.__dfFaultArm/Disarm(slot, filter)` (arm AFTER load),
`__dfFaultRelease(slot)` (delivers held frames; replayed to the real app
handler), `__dfFaultReset(slot)` (discards held frames, `resetCount++`).
Evidence (`window.__dfFault`): per slot `{armed, held, delivered, resetCount,
discardedStale, latestGen}`. Tests assert the slot is actually ACTIVE
(`held > 0`) BEFORE the downstream effect and RESET after a gap
(`resetCount > 0`) — a fault that silently fails to intercept cannot pass a
subtest. The M1 ack-loss path (`holdResultInitScript`) is unchanged.

## 5. Fixture maintenance (e2e/harness/m2.mjs)

`PgStore` topology hooks (`rebuildProjection`, `updateHead`, `notifyJournal`,
`LISTEN darkforest_journal`) are JVM-internal, so fixture scripts replicate
them in SQL, atomically per mutation (each script controls its OWN transaction,
fed through one `pg.sqlScript` stdin call):

- `growFixtureScript` — 500 roots (own conversations) + children (long
  subtrees) + `REBUILD_SQL` + head/journal/notify (one commit).
- `severityScript(nodeId, severity, {notify, convId})` — mirrors
  `PgStore.updateSeverity` (Run-only; sibling re-rank via rebuild); `notify:
  false` omits the wake hint (the server's bounded polling must still deliver —
  `sr-absent-notify-patch`).
- `removeNodeScript(nodeId, convId)` — mirrors `PgStore.removeNode` + V4 grave
  trust (subtree recursive CTE; events deleted; ONLY structurally-trusted
  graves retained WITH `hidden` + own/root-conversation scope recorded from
  ACTUAL pre-delete ancestry; hidden-chain rows omitted; stale graves for the
  removed ids cleared before re-insert; nodes deleted; rebuild) — all in one
  atomic transaction. See §2 (`node_graves`).
- `insertRootScript(nodeId, birth, {convId})` — mirrors `PgStore.addNode`
  (conversation created if absent + workspace match; root has no parent).
- `historyEventsScript`, `pruneJournalScript` (NO commit row — coverage must
  regress), `hideConversationScript`.

`REBUILD_SQL` is a faithful SQL mirror of `ProjectionOps.rebuild`/`computeAll`:
a `WITH RECURSIVE ranked, walk` CTE where the walk carries `parent_id`, ranks
come from `ROW_NUMBER() OVER (PARTITION BY parent_id ORDER BY severity DESC,
birth ASC, node_id ASC)`, paths are zero-padded 9-digit ranks (root path ''),
`hidden`/`chain_hidden` resolved in the walk (node OR conversation hidden —
ALL-KINDS, mirroring `ProjectionOps.resolvedHidden`: a Run checks its OWN
conversation_id, not Roots only), and `vdc`/`latest_activity` are recomputed
in two set-based phases
after insert (path_ids prefix join; exact for the fixture hidden surface — the
only hidden node is childless `n-oak-secret`). chain_hidden rows are EXCLUDED
at read time (server parity: PgStore eligibility uses `NOT chain_hidden`),
never walked into. `win-sql-baseline-flat` independently verifies the result
against `expectedDfsOrder()` (1751 rows).

## 6. M1-surface adaptations (assertion-preserving; e2e/harness/browser.mjs)

The M2 app is the default surface for every `m2:`-prefixed client, so the M1
cases now run on the progressive surface. Three additive adaptations keep the
M1 assertions exactly intact (no M1 id, assertion or threshold changed):

1. `noticeText` scopes `.notice:not(.m2-notice)` — the M2 notice area also
   carries class `notice`; M1 assertions read the M1 notice (model.notice)
   only. (M2 notice assertions use `m2NoticeOf` in m2.mjs.)
2. `webglCardCheck` targets `canvas.progressive-canvas` on the progressive
   surface (`canvas.forest-canvas` is `[hidden]` there — a screenshot of it
   would fail); the assertion (real WebGL2 context + resized drawing buffer +
   ≥2 distinct colors in composited pixels) is unchanged.
3. `clickAction` waits (bounded, 10 s default) for a disabled action button to
   enable before throwing — on the M2 surface claim/release stay disabled
   until the selection resolve round-trip lands (browser/m2-contract §9.3). A
   genuinely disabled button still throws after the grace.

Also additive: `makeContext(..., {reducedMotion})` (default `reduce` — M1
behavior), and `launchBrowser(extraArgs)` (default unchanged; the non-WebGL
fallback subtest passes `--disable-webgl --disable-webgl2`). All M1 client
adaptations and masks are preserved; B's wire contract is stable and the
helper fields match it.

## 7. Known risks / unverified at authoring time (NO build slot this phase)

Everything above is syntax-checked only (pinned Node v24.22.3 `--check`,
`bash -n`). The first live run is the coordinator's build slot. Specific
unverified risks, in rough priority order:

1. **Retained-row merge semantics (browser `M2Projection`)**: a refetch
   replaces window rows by slot placement; rows that dropped out of the new
   page are retained at the list tail. With the CURRENT slot placement +
   camera rebase (`rebaseCameraToAnchor`), folded/dropped rows land BELOW the
   rebased viewport, so `win-fold-unfold` asserts real UI disappearance at the
   top and after unfold — but if B changes placement or rebase, a dropped row
   could re-enter the visible slice. These tests are the reproduction steps.
2. **Generation advance while a snapshot is pending** (`zoom-held-obsolete-chunk`):
   the test arms a gen-N hold, triggers a stage change (gen-N parts held), then
   pans across a band boundary expecting a gen-(N+1) watch while gen-N is
   still pending. `maybeRefetchWindow` is coalesced per (stage, band region) and
   fires regardless of pending state in the current source; if the app refuses
   to advance while a snapshot is pending, the test fails loudly at
   `waitForGenerationAtLeast`.
3. **Notice text formats** (§1) and the summary format (§1) are read from the
   current browser sources; a wording change breaks `win-anchor-lost-fallback`
   / `win-resolve-canonical-pin` / recovery assertions (loudly, not silently).
4. **`--disable-webgl2` effectiveness** in the locked Chromium: if the flag is
   ignored, `zoom-fallback-non-webgl` fails loudly (context PRESENT) rather
   than passing vacuously.
5. **SwiftShader context loss**: `WEBGL_lose_context` is expected to be
   available under SwiftShader; if not, `zoom-gl-context-loss-restore` fails
   with the error from `loseWebglContext`.
   **CONFIRMED LIVE (07:08:41 run)**: both real context events fire
   (lost + restored), but the scene never redraws (`nonBg` stayed 0 through
   the 10 s poll). The harness is now instrumented with bounded numeric
   counters + canvas geometry + baseline pixels before/after the loss, which
   localizes the failure to B's renderer rebuild/redraw path (the events and
   the screenshot target are proven correct). Blocker: B.
6. **Timing bounds**: all waits are bounded (jittered); the sweep-only patch
   delivery (`sr-absent-notify-patch`) allows 20 s for the 250 ms poll cycle
   plus commit/decode latency.
7. **Canvas buffer vs CSS box**: the CURRENT `drawProgressive` sizes the buffer
   against the actual canvas rect, so hit rects stay aligned with the drawn
   surface (the older container-sized mismatch is fixed in source). The band
   list is still laid out against the full container height, so DOM rows are a
   SUPERSET of canvas-painted rows; `clippedEdgeEvidence` still measures the
   per-axis display scales at runtime and never assumes 1:1 (defensive).
8. **Pan clamping + traversal window-origin dynamics**: pan is content-CLAMPED
   to `[0, contentHeight]` in the current source; traversal asserts
   `worldTop == 0` past the top and `panToExactWorldTop` targets must lie inside
   the clamped range (the g000 subtree target 8600 is well inside 1751 rows ×
   80 px). `win-traverse-bidirectional` tracks SEVEN `worldTops` (one per
   gesture: down-100, down-100, keyboard-down, wheel-pan, up-200, keyboard-up,
   past-top drag) — the keyboard-up is an INDEPENDENT sample captured BEFORE the
   past-top drag, and the non-saturation guards (`worldTops[4] > 400`,
   `worldTops[5] > 0`) plus the `worldTop == 0` clamp assertion depend on the
   window-origin rebase (`ForestApp.rebaseOrigin`): the up-200 must refetch the
   TOP window (`windowOriginY = 0`, slot 0 = forest row 0) during its settle so
   the keyboard-up pans into real content (not clamping at the current window's
   `windowOriginY`) and the past-top drag clamps against `minY = 0`. The pan
   clamp keeps `worldTop >= windowOriginY` per current window, so if B changes
   the origin rebase / refetch coalescing such that up-200 leaves the viewport
   above a non-top window, these guards fail loudly rather than passing on a
   saturated sample. The up-direction anchor advance is attributed against a
   pre-up baseline captured after the wheel pan (clean directionality).
   **CONFIRMED LIVE (07:08:41 run)**: the m2-window case crashed at the §12
   indicator wait (`waitUntil timed out: new-root indicator while scrolled`,
   main.mjs:1461-1464) — the insert raced the window replacement (no
   committed/live + scrolled wait before the insert). §12 now waits the actual
   committed generation/live + scrolled state BEFORE the insert; the deep
   fully-off-window `NewRoots` path is exercised separately (§13b, new
   observation `win-newroot-deep-offwindow-counts`). The pan-clamp/re-watch
   saturation itself (new-root indicator never seen while scrolled) remains a
   B-side blocker until the committed-watch fix lands.
9. **Aggregate measured counts** (`zoom-aggregate-measured-count`): relies on
   `aggregateRuns` (= server-measured `descendantCount`/`vdc`) being present on
   aggregate window rows; if the server stops populating it, the assertion
   fails loudly against the SQL `vdc` values.
10. **V4 grave trust (deny-by-default)**: `removeNodeScript` records the grave
    scope (`hidden`, `own_conversation_id`, `root_conversation_id`) from ACTUAL
    pre-delete ancestry and omits hidden-chain rows, so the removed anchor's
    grave is trusted and the deterministic nearest neighbor is served.
    `win-anchor-lost-fallback` verifies this at TWO independent levels (a
    direct DB grave-scope check + the SQL-computed `expectedNeighbor` vs. the
    browser notice), but NEITHER has executed (no build slot). If the scope is
    recorded incorrectly (or `chain_ok` misjudges the seed ancestry), the
    read-side trust filter REDACTS the grave (deny-by-default), the neighbor is
    not served, and the check fails loudly. The all-kinds hidden resolution in
    `REBUILD_SQL` is likewise fixture-faithful; its parity with
    `win-sql-baseline-flat` (1751 rows) needs the live run to confirm.

## 8. Ownership

This file and everything under `e2e/**` are owned by executor D. `browser/`,
`server/`, `wire/` and `docs/milestones/m2.md` are owned by other executors;
this contract records their interfaces as consumed by the e2e suite, and any
interface change should update this file in the same milestone.

## 9. 07:08:41 UTC live-run diagnosis + parallel scratch fixes (D, scratch-only)

The single permitted unfiltered `./verify e2e` (run
`e2e-20261223T070841Z-seed21627-…`, rc=1) produced 72 tests / 5 failures /
0 skips. M1 (39/39) stayed green. Five failures, their diagnoses, and the
scratch corrections (all in
`target/verification/m2-D-parallel-070841/e2e/`, mirrored from the originals;
originals byte-identical — sha256 recorded in the release report):

### 9.1 `sr-fault-slots-active-reset` (m2-stream-recovery)

**Evidence**: `winHeld=4; histHeld=1; winFrames={resets:0,opened:0,patches:0,frames:0,maxGen:0}; histFrames={…all zero…}; manualReset(win=1,hist=1)`.
**Root cause (harness, fixed in scratch)**: TWO defects.
(a) `m2PassiveFrameCounter`'s `CounterWS` chained its observation through the
`onmessage` property / `addEventListener` that the fault injector LATER
redefines (`Object.defineProperty(ws, "onmessage", …)` in `m2FaultInitScript`)
— the redefinition REPLACED the counter's chained setter, so the counter
saw zero frames. Fix: install a real passive NATIVE `message` listener ONCE
directly inside the `CounterWS` constructor (captured `realAdd` before any
patching; native listeners stack, so no wrapper can clobber them); the
counter never wraps or replaces a handler.
(b) `slotOf` classified `m2.historyPage` via the `hist` prefix but routed
EVERYTHING else — including `m2.reset` — through the `win` prefix only, so
history resets were discarded. Fix: classify by subId PREFIX FIRST for EVERY
`m2.*` frame type (both `win`/`hist` prefixes, resets included).
Acceptance now (ORDERED dual-reset proof, NOT cumulative): disarm the history
slot + `resetFault` to discard stale held gen-1 frames BEFORE the journal gap
(the armed no-filter slot would otherwise hold the gap's history reset and
every gen-2 resubscribe frame). The passive counter records, PER SLOT, the
FIRST ACTUAL reset (`firstResetSeen`/`firstResetGen` — the reset frame carries
the slot's held generation, M2Session `journalGapReset` emits `slot.generation`)
and THEN the first NON-reset data frame at a STRICTLY HIGHER generation
arriving AFTER that reset (`freshAfterReset`/`freshGenAfterReset` — the
resubscribe). Acceptance requires BOTH slots to satisfy
`firstResetSeen && freshAfterReset` AND the app to be healthy/`live` at
acceptance (`liveAtAcceptance`). A DUPLICATE reset can NEVER count (only the
first is recorded; `freshAfterReset` requires non-reset data), and PRIOR /
pre-reset gen data can NEVER count (fresh data must arrive AFTER the reset at
a strictly higher generation) — so neither duplicate resets nor prior gen-2
frames are accepted as recovery. Targeted catches: a timeout is recorded
honestly with the full ordered counter evidence, never swallowed. Manual
`resetFault` counters are diagnostics ONLY, never proof. The current baseline
(generation/phase) is captured at acceptance time.
**App-side residual risk (C/B)**: whether the server's journal-gap reset and
the app's gen-2 resubscribe frames actually reach the socket is C/B behavior —
if they do not, the observation fails loudly with the counter evidence.

### 9.2 `sr-cmd-ack-lost-offscreen` (m2-stream-recovery)

**Evidence**: `page.click: Timeout 30000ms exceeded … waiting for locator('[data-m2-id=\'n-oak-a\']')` at main.mjs:2379 (`clickRowById`) AFTER `dragPanRows(20)`.
**Root cause (harness, fixed in scratch)**: the DOM band list is VISIBLE-ONLY
— an off-window row has no clickable element, so the old resolve-AFTER-scroll
could never succeed. TWO latent defects compounded it: (a) `__dfHoldResults`
was never armed in the M2 section (the hold could never engage — the old code
relied on the M1 case's arming at main.mjs:652, a different page); (b) the
badge read used `badgeOf()` — the M1 `[data-node]` card, which does not exist
on the M2 surface (null → the wait could never pass).
Fix (order enforced): (1) resolve/select the target WHILE VISIBLE (initial
viewport); (2) scroll TRULY offscreen retaining inspector+pin (the app
restores camera/pin across the HMR boundary — ForestApp.scala:861-914 —
asserted, never assumed); (3) arm the hold, then SUBMIT while the target row
is ABSENT (claim acts on the resolved node, not the DOM row); (4) keep it
absent through settlement AND through the remount; (5) prove the REAL recovery
— a DB receipt row ALONE does NOT prove recovery (it already existed before
the disconnect), so a PASSIVE metadata-only receipt+lookup observer
(`m2ReceiptObserver`: a native stacked `message` listener installed FIRST,
never rewrapping a handler; captures ONLY `{commandId, outcome, owner,
claimRev}` — never bodies/payloads/credentials) must capture the
`lookupReceipt` answer for the EXACT held command (`outcome === "claimed"`,
`owner === "ana"`, `claimRev === expectedRev`). OWNER IS VERIFIED ON THE WIRE
FRAME AND THE BADGE, NOT THE DB ROW: `ReplyKind.observedOwner` persists an
owner only for refusal outcomes, so a `Claimed` DB receipt stores
`observed_owner = NULL`; `WsSession.receiptFrame` derives the wire
`observed.owner` from the lookup actor (the issuer), which is ana here.
EXACTLY ONE SQL receipt (diffed by `command_id` — `receiptRows` has no ORDER
BY), `outcome_kind === "claimed"`, `observed_rev === expectedRev` (the
post-claim conversation rev; `observed_owner` is NOT checked — NULL for
Claimed), exactly one audit row + one claim-rev advance; AND the actual UI
settled WHILE the node is still absent (M1 stale-owner style: receipt consumed
+ `live` + node absent + pin retained in the inspector). (6) DISARM the hold,
return visible, and read the M2-row claim badge ONLY AFTER the proof — EXACT
owner (`data-claim-owner === "ana"`, never `.includes`) and EXACT rev
(`data-claim-rev === expectedRev`). `waitSql` returns the FOUND receipt row
(truthy) or THROWS on timeout (the caught error is recorded, never swallowed).
The whole section is crash-resistant (targeted catch → honest recorded failure
with evidence, never a case crash that starves the sections below). **Proactive sweep**: every other `clickRowById` call site was
checked for visibility (1402 pan-160, 1614/1684 pan-0, 1631 follows 1614 with
no pan, 1839 passed live, 2267 DOM-derived, 2357/2763 fresh pages, 2593/2663
this section) — all reachable.

### 9.3 `win-newroot-scrolled-indicator` + case-execution (m2-window)

**Evidence**: `waitUntil timed out: new-root indicator while scrolled` at
main.mjs:1461-1464 — the case crashed here, so §14-§19 never ran.
**Root cause**: the insert raced the window replacement — no committed/live +
scrolled wait before the insert. An unanchored/top wake silently ABSORBS the
newest birth as `anchorNow` (M2Session.offscreenNewRoots) and no hint ever
ships; the insert must be attributed to a COMMITTED anchored watch.
Fix: §12 keeps the Ben 8000/501 check and now waits the actual committed
generation/live (`settledLiveSample`) + scrolled state BEFORE the insert.
At row 100 with the 80+32 margin a brand-new root sorting at the top may sit
ABOVE the viewport — retention there is B's concern; the observation asserts
the INDICATOR, never row visibility. §13 (`win-anchor-drift-2px`) now waits
the patch ACTUALLY APPLIED (indicator count advancing proves the NewRoots
patch landed — never merely committed) before measuring drift (<= 2 px
retained), and the SQL position must move BEFORE -> AFTER by EXACTLY +1 (was
`driftPos > 0`). NEW §13b (`win-newroot-deep-offwindow-counts`): genuinely
scroll to row 200 (worldTop 16000 — reachable in ~27 gestures from 8000, well
inside `panToExactWorldTop`'s 40) so consecutive inserts (births 1701-1703,
strictly above every seed/earlier birth — `root_sort_key = -birth`, so they
land at rows 0-2, fully off-window above the anchor±80+32 subscription) exercise
the server's bounded high-water `NewRoots` path (per-patch count 1; the client
accumulates `onM2NewRoots` until a jump-to-top clears it) and verify the EXACT
cumulative indicator count after EACH consecutive insert. MANDATORY
OBSERVATION + two added proofs: (a) TRULY OFF-PAGE — after each insert the
root must be rendered NOWHERE in the DOM (card rows OR the accessible band
list; `domRowIds` absence), i.e. announced only via the bounded count, never
added to the window; (b) NON-DISTURBANCE — ben's rendered window set AND the
EXISTING SQL flat order (deep rows filtered out) must be IDENTICAL to the
pre-insert baseline, proving the deep inserts reordered nothing and left the
window subscription untouched (later sections §14-§19 recompute ranks/ids
fresh and `assertFinalEquivalence` is self-consistent, so they are unaffected).
**INTEGRATION NOTE (UPDATED)**: a scratch `e2e/coverage.json` has been
authored with EXACTLY ONE addition — `win-newroot-deep-offwindow-counts` in
the m2-window list (in execution order) — making **88 required ids** total
while preserving the initial 87 case-scoped ids verbatim. The frozen original
(`e2e/coverage.json`, sha256
`b187ced7469ee344affe24587de5769b871318cf81ce70d6ad92028a353bbe95`) is
unchanged; the integration grant should adopt the scratch inventory (the
original hash is recorded in the scratch note field). `checkCoverage` requires
every listed id to run AND pass, so the new id is now MANDATORY.

### 9.4 `zoom-active-picking` (m2-zoom)

**Evidence**: `hit n-win-g000-c007 y=12.99 drifts 521.9px from predicted 534.9 (idx=15, worldTop=872.04, scale=1.630969)`.
**Diagnosis**: 521.9 px = EXACTLY 4 slots × 80 px × 1.630969 — a world-space
ORIGIN offset, not a per-row geometry error. The camera `worldTop` is never
shifted by window replacements, but the app's render origin moves with the
anchor's actual stable-ID slot delta (ForestApp `rebaseOrigin` —
app-continuous rebase; anchor None => origin 0), likely an aggregate->full
continuation rebase. The old prediction `rowScreenY(idx, cam)` assumed
origin 0.
Fix (SUPERSEDES the earlier reference-median / fallback-mutual design, which
is REJECTED: any origin inferred or FITTED from GL hit coordinates cannot
catch a COMMON bad offset): the render origin is READ from B's bounded
picking diagnostics (contract §10) — `data-window-origin-y` and
`data-visible-slots='<from>-<until>|pitch=<p>|origin=<o>'` — and asserted
VALID against independent oracles, NEVER fit to GL coordinates:
1. internal consistency: `data-window-origin-y` === the `origin=` field of
   `data-visible-slots` (the two renderings of the app state must agree);
2. trusted layout pitch: `pitch=` === 80 (ForestLayout RowHeight 72 + RowGap 8);
3. TOP HISTORY: `data-anchor === ""` (top) => origin === 0 (the hard rebase
   invariant: jump-to-top / anchor-None puts slot 0 at app world Y 0);
4. STABLE-ID/PROJECTION: the anchor's TRUSTED DFS slot lies within the drawn
   slot range `[visFrom-32, visUntil+32]` (ForestLayout OverscanRows 32; the
   watch anchor is drawn), and the range is valid (`visUntil >= visFrom`).
The expected screen top of a trusted row is then
`(origin + idx*pitch - worldTop) * scale` (idx = trusted DFS index; worldTop/
scale = the ACTUAL camera), gated at <= 4 CSS px per selected hit. An SQL
cross-check requires the sampled ids' relative order to match the trusted DFS
order. PRE- and POST-selection `data-anchor`/`data-stage`/origin are captured;
any rebase during the three selections invalidates the single-origin
prediction and is recorded in the detail. All three DISTINCT selections are
retained; unknown hit ids are still explicitly rejected; the <= 4 px gate is
unchanged. If the diagnostics are absent/malformed the check fails loudly
(B's §10 diagnostics are a hard dependency). RESIDUAL LIMITATION (stated,
not hypothesized away): at non-top positions the origin is the app's own
bookkeeping; a self-consistent origin that violates NONE of the four oracles
cannot be refuted without an independent origin oracle — the top invariant
covers the top case, and the window case's traverse/rebase tests cover
continuation rebases. The alternative (deliberate jump-to-true-top before the
zoom path, rebase to origin 0) would give a fully independent oracle but
changes the picked rows to the oak subtree and does not exercise the
continuation rebase; the diagnostics route was chosen instead.

### 9.5 `zoom-gl-context-loss-restore` (m2-zoom)

**Evidence**: `waitUntil timed out: scene redrawn after restore` at
main.mjs:1980 (`timeoutMs: jitter(10000), pollMs: 250`) — the real lost +
restored events fired, but `nonBg` stayed 0.
Fix (harness instrumentation + STRENGTHENED acceptance; real-event, > 500 real
pixel, and selection-retained gates UNCHANGED): bounded numeric GL counters +
canvas geometry (CSS box AND drawing buffer — proving the screenshot target
is the RIGHT canvas, buffer > 0) + baseline pixel region BEFORE the loss, all
captured again AFTER; the failure detail carries the full before/after pair.
B's numeric window-scoped diagnostics (browser contract §10) now CORROBORATE
the proof and are required when present: `window.__dfGlM2Redraws` (frames that
rendered geometry) must ADVANCE across the restore (a frame actually drew —
the redraw wait requires pixels > 500 AND, when the counter is available, its
advance), and `window.__dfGlM2ContextLosses` / `__dfGlM2ContextRestores`
(event counts) must be > 0. SELECTED-CARD EVIDENCE (not just counters): if the
selected card was drawn before the loss (its `__dfHits` rect present), it must
be RE-RENDERED after restore (its hit rect present again) in addition to the
DOM selection being retained (`data-selected` id unchanged). The acceptance
is therefore: real DOM events + B event counters > 0 + redraw counter advance
(when available) + > 500 real pixels + selection retained + selected-card
re-rendered. **Blocker: B's renderer** (the events and the harness are proven
correct; the 07:08:41 redraw never happened — the dirty-scene signature must
include `worldX`/`worldY` so a rebase re-pushes hit-rects, per B §5).

### 9.6 Residual app-side blockers (unchanged, with new evidence)

1. **Pan-clamp/re-watch saturation** — m2-window §12 indicator never seen
   while scrolled (fixed harness-side by the committed-watch wait; the
   underlying app behavior is B's).
2. **GL hit geometry vs camera model at scale** — 521.9 px drift at 1.630969
   (harness now origin-aware; if the app's rebase is correct, the gate passes;
   a real per-row defect still fails it).
3. **GL context-loss REDRAW** — `nonBg=0` after restore (B owns the renderer).
4. **Fold-control reactive visibility** (ForestApp.scala:509) — `page.click`
   on `[data-m2-id=n-oak-a]` timed out 30 s in the 07:08:41 run (sr-command;
   the harness reorder above removes the impossible click, but if the fold
   control itself is unresponsive that is a separate B defect).
5. **Post-fault-release frame delivery** — zero frames on both slots while
   `winHeld=4; histHeld=1` (C/B: whether the server's gap reset + the app's
   gen-2 resubscribe frames reach the socket).

## 10. Static-only verification (this correction round; NO build/test/syntax execution)

Per grant: reading, file ops, checksums and scratch diff ONLY — no build,
no tests, no `node --check`/`bash -n`, no boot, no Docker/lifecycle, no
in-place edits to the main tree. The scratch code has NEVER been executed or
syntax-checked; everything below is static text analysis.

### 10.1 Static checks performed
- `main.mjs` brace/paren/bracket balance: net **0 / 0 / 0**; backtick parity
  **even (394)**.
- **Template-literal integrity audit**: every `//` comment containing a
  backtick was located. Exactly ONE was inside a template literal
  (`m2PassiveFrameCounter`, the `onmessage` emphasis) — a RAW backtick inside
  a template literal terminates it early (comments are NOT parsed inside
  template strings), so this was a latent **syntax error** introduced by the
  earlier scratch counter rewrite. Fixed to single quotes. The ORIGINAL
  `main.mjs` does NOT contain this construct. The other backtick comments
  (`receipt`, `samples`, `origin + slot*pitch`) are plain comments in regular
  JS code — harmless.
- **Scope / duplicate-declaration audit** of every edited region
  (`caseM2Window` §13b; `caseM2Zoom` §7 picking + §8 GL;
  `caseM2StreamRecovery` §8 + dual-reset): no duplicate `const`/`let` in any
  scope. `const cam` (picking, inside the section `try` block) legally
  SHADOWS the function-level `let cam`; the two `diag` bindings live in
  distinct scopes (picking block vs the `waitUntil` callback).
- **Removed-variable sweep**: no code references remain to the rejected
  `originMed`/`originMode`/`referenceHits`/`sampleIds`/`originOf` (only
  explanatory comments mention the rejected approach).
- `coverage.json`: **88** id entries (15+6+7+11+20+13+16); brace/bracket
  balance 2/2, 7/7; the initial 87 preserved verbatim.

### 10.2 Hashes (originals verified byte-identical)
| file | sha256 | lines |
|---|---|---|
| scratch `e2e/harness/main.mjs` | `4033aadfd138455944901687afa9b1c98eec1a5f20347f7129fe0e269d5f1ec8` | 3022 |
| scratch `e2e/harness/m2.mjs` | `cb437b1534c6d38b0facd226c0b467725e2e40c065a4705b5f9a98920f79b6eb` (IDENTICAL to original) | 1713 |
| scratch `e2e/coverage.json` | `afe2e088258bb91f84f1ace34a0246fe345a11c5f32496986f8b2202509255bf` | 107 |
| ORIGINAL `e2e/harness/main.mjs` | `958c931daf71b34e663d5e8902b7f59176a98d121229f0c53f3ceca501eabde9` (unchanged) | — |
| ORIGINAL `e2e/harness/m2.mjs` | `cb437b1534c6d38b0facd226c0b467725e2e40c065a4705b5f9a98920f79b6eb` (unchanged) | — |
| ORIGINAL `e2e/m2-contract.md` | `32a8b3598a23d9aadc5dd73944fde54af11da2ac4b35eb8aed3343d6c4df4aef` (unchanged) | — |
| ORIGINAL `e2e/coverage.json` | `b187ced7469ee344affe24587de5769b871318cf81ce70d6ad92028a353bbe95` (unchanged; frozen 87-id inventory) | — |

The scratch `m2-contract.md` hash is self-referential (it changes with each
edit) and is therefore reported in the release message, not recorded here.

## 11. Realistic limitations vs hypotheses (honest accounting)

Separates what the scratch corrections PROVE BY CONSTRUCTION (static) from
what remains a LIMITATION or a HYPOTHESIS. Nothing here is a measured result
(no build/test slot this phase).

### 11.1 Proven by construction (static, NOT measured)
- Picking no longer FITS the origin to GL hits; it READS B's diagnostics and
  asserts them against four independent oracles (internal consistency,
  trusted pitch 80, top-history `origin===0`, anchor-slot-within-drawn-range).
  A per-row geometry error, wrong pitch, non-zero top origin, or anchor
  outside the drawn range fails the gates deterministically. The anchor-slot
  oracle is SKIPPED at the top (`data-anchor === ""`, where the top invariant
  is the oracle), so a top-position picking can never false-fail on a missing
  anchor.
- GL acceptance requires real pixels AND selected-card re-render AND (when
  present) B's redraw-counter advance — counters alone can never pass it.
- Dual-reset acceptance is ORDERED (first actual reset → fresh strictly-higher
  -gen data → live) — duplicate resets and pre-reset gen data can never
  satisfy it.
- Receipt recovery requires the client to ACTUALLY RECEIVE the lookupReceipt
  (passive observer), with owner/rev verified on the WIRE frame and badge
  (exact, never substring) plus DB receipt/audit/rev deltas — a pre-existing
  DB row alone can never pass it.
- The deep off-window case proves off-page rendering (DOM absence) and
  non-disturbance (window set + existing SQL order unchanged).

### 11.2 Residual LIMITATIONS (stated, not hypothesized away)
1. **Picking origin at non-top positions**: the origin is the app's own
   bookkeeping. A self-consistent origin that violates NONE of the four
   oracles cannot be refuted without an independent origin oracle. The top
   invariant covers the top; continuation rebases are covered by the window
   case's traverse/rebase tests. The deliberate jump-to-true-top alternative
   would give a fully independent oracle but changes the picked rows to the
   oak subtree and does not exercise the continuation rebase.
2. **`data-visible-slots` format assumption**: the regex assumes the
   coordinator-specified `'<from>-<until>|pitch=<p>|origin=<origin>'`. If
   B's shipped format differs (delimiters, sign placement, scientific
   notation for a fractional origin), the check fails loudly on the malformed
   string — it never silently passes.
3. **Anchor-drawn assumption**: the anchor-slot-within-range check assumes
   the watch anchor is drawn at the settled view (±32 overscan). If the
   anchor can legitimately sit outside the drawn range at a settled view,
   this is a false-failure risk; it would surface as a clear error at
   integration.
4. **Scratch code never executed**: every correction is static. The 07:08:41
   failures are diagnosed from sanitized evidence, but the fixes are unproven
   until a targeted run (`--case m2-zoom`, `--case m2-stream-recovery`,
   `--case m2-window`) under a future grant — including a `node --check`
   (pinned Node v24.22.3) that has NEVER been run on the scratch `main.mjs`.
5. **The `onmessage` template-literal bug (§10.1)** was latent in the earlier
   scratch counter rewrite and is now fixed — but its presence proves the
   balance-only checks CANNOT catch template-literal termination errors. A
   future round with a `node --check` grant should re-validate ALL scratch
   files before any run.

### 11.3 HYPOTHESES requiring app-side confirmation (B/C/E) — NOT harness-fixable
1. **GL context-loss REDRAW** (`nonBg=0` at 07:08:41): events fire and the
   harness screenshot target is proven correct; whether B's renderer actually
   redraws after restore (and whether the dirty-scene signature includes
   `worldX`/`worldY` so a rebase re-pushes hit-rects, B §5) is B's. The
   strengthened acceptance fails loudly with the counter pair if the redraw
   never happens.
2. **GL hit geometry at scale** (521.9 px = 4 slots × 80 × 1.630969): if
   B's `rebaseOrigin` is correct the origin-aware gate passes; a genuine
   per-row defect still fails the ≤ 4 px gate. Needs a measured run to
   distinguish.
3. **Pan-clamp/re-watch saturation** (§12 indicator never seen while
   scrolled): the harness now waits the committed anchored watch; the
   underlying behavior is B's.
4. **Fold-control reactive visibility** (ForestApp.scala:509): the §8 reorder
   removes the impossible off-window click, but an unresponsive fold control
   is a separate B defect.
5. **Post-fault-release frame delivery**: whether the server's gap reset +
   the app's gen-2 resubscribe frames reach the socket is C/B. The ordered
   dual-reset proof fails loudly with counter evidence if they do not.
6. **Fault-injector delivery semantics** (E's `m2FaultInitScript` / C-B): the
   harness counter is immune to the injector's routing (subId PREFIX-FIRST
   classification), but it observes frames ARRIVING at the socket; the
   held-frame PRECONDITIONS (`winHeld`/`histHeld > 0`) depend on the
   injector's delivery behavior and fail loudly if frames are not held as
   expected. If the injector's `slotFor` type-gating delivers history frames
   instead of holding them, `histHeld` would be 0 and the observation fails
   with that evidence — it never passes silently.

## 12. Post-F integration review corrections (this round; static-only, unexecuted)

Coordinator review (after F; B released, C static-only) required four
strengthening areas BEFORE any live run. All code edits are in scratch
`e2e/harness/main.mjs` (plus this contract); the originals were re-checked by
hash and backed up under `target/verification` before integration. NOTHING was
built/run this round (no verify/build/Docker/fixture); `node --check` (pinned
Node v24.22.3), `bash -n e2e/run`, and the pure coverage-JSON cross-check are
the only permitted offline checks. §11 still separates proven-by-construction
from limitations/hypotheses; §12 below EXTENDS §11.1 with this round's proofs
and adds the new residual risks. All 88 mandatory coverage observations are
preserved.

### 12.1 `sr-cmd-ack-lost-offscreen` — receipt CONSUMPTION + full SQL attribution
- **Finding (fixed):** passive receipt arrival + a retained pin did NOT prove
  the UI CONSUMED the receipt. Now a MOUNTED outcome notice is required: the
  selector `.notice:not(.m2-notice)` (ForestApp `noticeArea`, cls `"notice"`,
  role `"status"` — DISTINCT from the `m2-notice` announcement area, which is
  `.notice.m2-notice`) must read the EXACT Claimed semantic from
  `Model.outcomeNotice` (`Outcome.wireKey(Claimed)="claimed"` falls to
  `case other => s"Claim action: $other."` => `"Claim action: claimed."`),
  WHILE the target node is still absent. `Model.settle` sets the notice
  UNCONDITIONALLY (only the badge update is skipped for an absent target), so
  the mounted notice during absence is the consumption proof.
- **SQL fully attributed (finding fixed):** ONE new receipt — command_id ===
  the held command, outcome `claimed`, observed_rev === the conversation rev,
  and observed_owner COALESCED EMPTY (`ReplyKind.observedOwner` stores owners
  only for refusal outcomes; a Claimed receipt is NULL, never `'ana'`). ONE
  audit row attributed to actor `ana` for the EXACT command with the EXACT rev
  pair (before -> after). ONE journal owner/rev transition (op `"claim"`,
  owner_after `ana`, same rev pair). receiptRows has no ORDER BY (diffed by
  command_id); audit/journal are ORDER BY seq (appended tail).
- **Reachability (finding fixed):** the final exact-badge click is guarded —
  the target row must be ACTUALLY rendered by the trusted camera (back at the
  top) before clicking; an absent row is NEVER selected. sr-cmd navigates by
  ABSOLUTE pan-to-worldTop-0 (n-oak-a renders there at baseline), so it is not
  exposed to the rank/origin hazard of §12.5.

### 12.2 `sr-fault-slots-active-reset` — dual-reset reason + fresh-slot-kind
- **Finding (fixed):** acceptance now requires BOTH resets to carry wire
  reason `"journalGap"` + the slot's exact FINITE held generation + the slot's
  subId (prefix-classified), and THEN fresh NON-reset data of the slot's
  EXPECTED kind at a STRICTLY higher generation: WINDOW slot => window data
  (`m2.opened`/`chunk`/`ready`/`patch`); HISTORY slot => `m2.historyPage`.
  The passive counter now records `firstResetReason`/`firstResetSubId` +
  `freshFrameType`. Duplicate resets, malformed (non-finite) generations, and
  pre-reset/unrelated-slot data can NEVER satisfy acceptance. **Hypothesis**
  (B/C): the history slot only re-delivers `m2.historyPage` if the app
  re-requests history after the resubscribe; if it does not, the observation
  fails loudly with the counter evidence (never a silent pass).

### 12.3 `win-newroot-deep-offwindow-counts` — actual off-window proof
- **Finding (fixed):** DOM absence alone is NOT off-page proof (a render bug
  could hide an in-window row). Added ALONGSIDE the existing indicator/DOM/
  window checks: (a) the COMMITTED SUBSCRIPTION ANCHOR (`data-anchor`) must
  exist; (b) each deep root's SQL flat index must sit > 112 rows from the
  anchor (80 anchor margin + 32 overscan = the subscription window boundary);
  (c) WIRE evidence via a passive patch-op logger (`m2PatchOpLogger`, Proxy
  native listener on benPage) — cumulative window-slot `NewRoots` count >= i
  per insert AND NO in-window `Upsert` ever carries an `n-deep-*` root. Off-
  window roots ride the bounded high-water COUNT path (M2Session
  `offscreenNewRoots` emits `M2PatchOp.NewRoots(count)`, wire `newRoots`),
  never a window Upsert (at-top windows use in-page upserts — not this case,
  ben is anchored at row 200). **Residual risk:** the logger is installed on
  the SHARED benPage (passive; the app's frames are untouched), so it is
  present for every window case — bounded (300 entries) and metadata-only.

### 12.4 `zoom-active-picking` — fail-closed diagnostics + reject rebase
- **Finding (fixed):** `readPickDiag` now queries the element that ACTUALLY
  CARRIES `[data-window-origin-y]` (the progressive region binds
  `data-window-origin-y`/`data-visible-slots`/`data-anchor`/`data-stage`
  together), never a guessed container, and reports `found`.
- **Fail-closed finite validation:** pitch / visible range / origin /
  camera worldTop+scale must ALL be `Number.isFinite` — a NaN/Infinity would
  silently PASS the <=4px gate (`Math.abs(NaN) > 4` is false), so any
  non-finite input now FAILS the observation.
- **Reject pre/post geometry change:** an anchor/stage/origin change between
  the pre- and post-selection reads (or the diagnostics going
  missing/non-finite) INVALIDATES the single-origin prediction and is REJECTED
  (fails the observation) — never merely logged.
- **Preserved:** 3 distinct picks, the <=4px gate, unknown-hit rejection, the
  trusted-DFS-order cross-check, and the GL real-pixels>500 + counters gates.

### 12.5 NEW residual risk — SQL-rank navigation vs a non-zero origin
`panToShowOakSubtree` and window case 14 navigate by SQL rank x 80
(`panToExactWorldTop(rank*80)`), which assumes a ZERO world origin. After root
insertions/removals rebase the window the origin may be non-zero (the review's
"window case 14" concern). BOTH are self-verifying — case 14 waits
`cam.anchor === "n-oak-a-2"` after the pan, and the helper's callers assert the
oak rows render — so a wrong pan FAILS LOUDLY and can never pass falsely.
Whether the pan is off by the origin depends on B's coordinate model (absolute
world layout vs origin-relative rendering); the review's suggested remedy is an
explicit jump-top/rebase before rank navigation or trusted frame translation
(read `data-window-origin-y`). NOT changed this round — too risky unexecuted;
it needs a measured run to confirm the model. sr-cmd itself uses absolute pan
and is unaffected.

## 13. Post-08:11:15 live-run corrections (this round; offline-only, D-owned)
The 08:11:15 unfiltered run (seed 21627) recorded 74 of the 88 mandatory ids
(72 pass + 2 fail) with THREE case-execution sentinels and 14 unreached ids.
This round fixes the harness defects behind the sentinels and strengthens the
GL/zoom assertions per the review grant. NO coverage-id changes (all 88
preserved); NO assertion weakened; offline-only verification (`node --check`
on the pinned Node v24.22.3, `bash -n e2e/run`, pure coverage-JSON
cross-check) — no build, no live run, no fixture/runtime access.

### 13.1 Synchronous raw close (m2-stream-recovery case-execution sentinel)
E's `RawWsClient.close()` is SYNCHRONOUS (returns undefined; documented at
m2.mjs:626-629 / 662-663). `await client.close().catch(() => {})` in the
denials + resolve-child finally blocks threw "Cannot read properties of
undefined (reading 'catch')" — the sentinel that crashed the case before its
last sections. Both now use `try { client.close(); } catch {}`. Every OTHER
`client.close()` in main.mjs/m2.mjs was already bare (correct); the Playwright
`ctx`/`browser` `.close()` calls return Promises, so their `.catch` is valid
and was left unchanged.

### 13.2 Window case 14 pan budget (m2-window case-execution sentinel)
The deep case (§13b) leaves benPage at worldTop 16000; case 14's single pan
back to `a2Rank*80` (~720) spans ~15280 world units — beyond
`panToExactWorldTop`'s 40-gesture budget (40 x 300 = 12000) — so it stalled
at 4000 and threw. Fixed by splitting the return navigation at the PRIOR
worldTop (8000, where case 12 parked benPage) into two real, exact,
content-clamped legs (16000->8000, then 8000->720), each within budget. The
target stays the TRUE SQL rank (`a2Rank*80`, computed from the LIVE flat order
so the 3 deep roots are accounted for); `waitUntil(cam.anchor ===
"n-oak-a-2")` still fails loudly on any miss — no false success.

### 13.3 zoom-pointer-anchoring — BOTH axes + finite + non-vacuous
The drift gate now checks `anchorDrift <= 2` AND `anchorDriftX <= 2` (BOTH
X,Y — the X drift was previously computed but unused), requires all four world
coordinates `Number.isFinite` (a NaN drift would silently pass `<= 2`), and
requires the ctrl-wheel to have actually changed the camera scale
(`zoomApplied`) so the measurement is non-vacuous.

### 13.4 sr-cmd bounded absent-vs-notice diagnostics
On the mounted-outcome-notice wait timing out, a bounded metadata-only
diagnostic (`noticeDiag`) is captured: every `.notice` element's class +
truncated text, whether `n-oak-a` is mounted, and the row count. This
discriminates "node genuinely absent but the notice never mounted (or mounted
in the m2-notice area)" from "node not actually absent" WITHOUT weakening the
assertion (the notice-while-absent requirement + exact rev/owner attribution
are unchanged). The premise (receipt consumed -> notice mounts) was falsified
live; the diagnostics localise it for the next run rather than relaxing it.

### 13.5 zoom-gl-context-loss-restore — strengthened (no escapes)
- GUARANTEES a stable selected real card at the actual zoom/camera (falls back
  to clicking a visible hit if picking left none selected); fails closed if
  none can be established — the `selectedBefore === null || ...` escape is
  REMOVED.
- Requires >500 real non-background pixels BEFORE and AFTER the loss.
- Requires the selected card's GL hit rect present and WITHIN the canvas
  viewport, and REAL pixels inside its bounds, BOTH before and after.
- Requires positive numeric deltas (redraws, draw attempts, program builds,
  context losses/restores, allocated counters) and ZERO new program failures
  (B's `__dfGlM2DrawAttempts` / `__dfGlM2ProgramBuilds` /
  `__dfGlM2ProgramFailures` diagnostics). A reset/fallback that zeroes the
  counters yields a non-positive delta and is caught — it can never masquerade
  as recovery.
- No missing-counter escape: every required diagnostic field must be finite.
- Measures the AFTER state + failure telemetry (camera worldTop/scale/stage/
  generation + visible-hit/row counts only — synthetic ids, never payloads)
  even on failure. Independent visual checks + clip active picks remain.

### 13.6 zoom-held-obsolete-chunk — crash-resistant + precondition-verified
The 08:11 sentinel ("gen-2 window parts held" timeout) crashed the case before
the 3 downstream zoom observations (pointer-anchoring, fallback, bounded).
Root-cause hypotheses addressed offline:
(a) `data-generation` defaults to "" (ForestApp.scala:392), so a ""/NaN
    generation would arm a filter that can never match (held stays 0) — the
    section now WAITS for a valid LIVE finite generation after zoom-reset
    before arming;
(b) the WORKING `zoom-real-wheel-stage` observation settles the camera after
    each wheel so the settled stage transition + replacement watch fire, while
    this section waited for `held` WITHOUT settling — a `settleCamera` now
    follows the wheel (hysteresis full->compact: scale 1 -> ~0.368 < 0.55);
(c) preconditions are MEASURED (identity scale ~1, settled Full stage, real
    canvas safely in the viewport) and fail with scoped diagnostics.
The whole block is crash-resistant (honest failure + fault-slot/stage/
generation metadata, never a case crash). The higher generation is awaited
LIVE before the stale held parts are replayed (prove the release, not rely on
the delta alone). Whether the hold genuinely engages is app-side (C/B) and
needs the next measured run to confirm — this round makes it fail LOUDLY with
evidence instead of crashing, and verifies every input the grant listed.

## 14. Pre-live static review corrections (this round; STRICT static, D-owned)
The pre-live static review flagged four unresolved blockers in
`zoom-held-obsolete-chunk` / `zoom-pointer-anchoring`. All fixes are in
`e2e/harness/main.mjs` ONLY (+ this contract). **ZERO execution** of any kind
this round — no `node --check`, no `bash -n`, no build/test/fixture/tracking/
runtime (C is preparing a build separately). DEVIATION NOTE (prior round):
the Phase-18 syntax grant was for **changed files only**, yet I ran
`node --check` on all ten harness files (disclosed at the time); this round
honors strict static ownership — no syntax checks at all.

**PHASE-20 EXTENSION (updated in place — no new appendix):** a follow-up static
review found the Phase-19 code/report OVERSTATED four points and left the window
§14–17 navigation unsound. Corrected here — **(B)** `zoom-held-obsolete-chunk`
now uses a STRICT decimal generation parse, enforces `genFinal ===
genBeforeRelease`, `released === heldCount` + a `delivered` delta, EXACTLY ONE
held subId, both stages Full, and rejects a non-finite scale; a bounded passive
OUTGOING-watch observer replaces the DOM `data-generation` assumption (§14.1).
**(A)** window case 14 re-routes via the REAL jump-to-top control + a MEASURED
origin translation + a deterministic `toggleFold` force; cases 15/16/17 verify a
row is rendered before clicking + return in BOUNDED measured legs; case 17
measures the real `node_events` base instead of assuming a seeded count (§14.4).

### 14.1 `zoom-held-obsolete-chunk` — genuine chunk hold + wheel-driven gen advance
- **`only:"parts"`, not `only:"all"`:** a PATCH, a Reset or a lone Opened is NOT
  evidence a CHUNK was held. The hold now filters to `m2.opened`/`m2.chunk`/
  `m2.ready` only.
- **Held CONTENT proof:** a bounded `readHeldMeta()` reads
  `window.__dfFault.slots.window.held[n].ev.data` (type/subId/generation/seq
  ONLY — never payloads, capped at 12) and the wait requires ACTUAL
  `m2.chunk` AND `m2.ready` on EXACTLY ONE `win*` subId AT the intended
  generation (base+1) — a held count alone, a chunk/ready pair riding DIFFERENT
  subIds, or a stray second generation never satisfies it. (`buildParts` emits
  the index-0 `Opened` + index>=1 `Chunk`s — every geometry chunk yields a
  Geometry band AND a Labels band — plus `Ready`, so a non-empty window always
  supplies a chunk.)
- **Generation advance is now a REAL ctrl-wheel Compact->Full transition** — NOT
  `dragPanRows(60)`: 60 rows at compact scale ~0.368 is 4800/0.368 ~= 13048 world
  units, beyond the 12000 pan budget (blank viewport + refetch race). The settled
  stage change forces a DISTINCT advanced-generation watch (the watch key carries
  the stage, so Compact->Full is never coalesced with the prior Compact watch).
  Generations advance per `watchWindow` (M2Stream.scala:56), so the wheel-out
  watch = base+1 (held) and the wheel-in watch = base+2 (live).
- **Release proven (STRENGTHENED — Phase-20):** the higher generation must be
  LIVE WITH VALID DATA (rows >0) BEFORE the stale release. After replay:
  `released === heldCount` (EVERY held frame replayed) AND the slot's `delivered`
  delta `=== released` (delivered only increments in the release path) AND
  `genFinal === genBeforeRelease` (replaying stale must NOT advance the
  generation — the app discards them) with `genBeforeRelease >= base+2` (a real
  positive frozen-generation exercise, never a zero-advance vacuity) AND the
  stage Full BEFORE release AND Full after AND `sameRows`/`phase=live`. A manual
  reset is NEVER a pass.
- **Strict generation parse (CORRECTED — Phase-20):** the prior round claimed
  `Number.isFinite`-validation, but `parseInt("2junk", 10) === 2` and
  `Number.isFinite(2)` is TRUE — a junk generation would slip through. Every
  generation (`genBase`, `genAfterWheel`, `genBeforeRelease`, `genFinal`) now goes
  through `parseGenStrict` (a PURE `/^\d+$/` decimal that is a safe non-negative
  integer; anything else is NaN → fail closed). The identity-scale precondition
  now also REJECTS a non-finite scale explicitly (`!Number.isFinite(cameraScale)`
  throws), which the prior `Math.abs(scale ?? NaN - 1) >= 0.01` did NOT catch
  (NaN >= 0.01 is false).
- **Genuine OUTGOING-watch evidence (Phase-20):** `data-generation` is the last
  PUBLISHED generation (DOM) — it does NOT advance while the base+1 frames are
  held before publish, so it is NOT the outgoing watch. A bounded, passive
  context-level observer (`OUT_WATCH_OBSERVER`, wrapping `WebSocket.prototype.send`
  — order-independent because the fault injector sets
  `WrappedWS.prototype = OrigWS.prototype`) records outgoing `m2.*` frames'
  type/subId/generation/stage ONLY (never payloads). The base+1 outgoing watch is
  recorded as corroborating evidence; the on-wire guard (incoming interception)
  is PRESERVED untouched.
- **Canvas viewport:** `scrollIntoViewIfNeeded()` on the canvas BEFORE the
  zoom-reset click + wheel (not "fail if offscreen after the button click").
- **Crash-resistant cleanup:** on failure the block captures scoped diagnostics
  (heldMeta + telemetry) then SAFELY discards ONLY the test-owned held stale
  frames (`resetFault`) and DISARMS (`disarmFault`) so
  `zoom-pointer-anchoring`/`-fallback`/`-bounded` still run.

### 14.2 `zoom-pointer-anchoring` — interior position + CSS-drift gates
- **NEVER at the TOP boundary:** `worldTop <= 1.0` is the app's "at top" special
  case (`rebaseOrigin` `atTop`, the `nearTop` refetch gate, `scrolled=false`),
  and a ~exp(-1) zoom-out anchored at the canvas centre pulls the visible world
  top UP by ~centreY*(1/scaleNew - 1/scaleOld) ~= 275 world units — from
  `worldTop=0` that requests a NEGATIVE worldTop (boundary/clamp), invalidating
  (or falsely satisfying) the anchor measurement. `panToExactWorldTop(0)` ALSO
  stalls when `windowOriginY > 0` (pan is content-clamped). The test now pans
  DOWN a real, bounded grab-pan (~640 world px ~= 8 rows, well under the
  BandRows=40 gate) to a genuine INTERIOR position and VERIFIES worldTop genuinely
  advanced (a blocked pan is an honest failure, not a boundary falsification).
- **Camera/ForestCameraInput clamp review:** `Camera.zoomAt` clamps ONLY the
  SCALE (never the offsets); `panBy`/`clampToContent` clamps the anchor to
  `[0, CardWidth] x [windowOriginY, …]`. So X needs NO pan (zoom never clamps
  offsets); only the Y top boundary is at risk.
- **CSS-drift gates:** actual screen-space drift = world drift x the NEW scale on
  BOTH axes. The gates require <= 2 CSS px AND PRESERVE the existing <= 2
  world-unit drift on both axes, all finite (`scaleFinite`, `driftsFinite`), with
  a non-vacuous `zoomApplied`.

### 14.3 Blocker-4 static verification (GL section + fallback) — verified, NO change
- **`[data-…]` ids** match ForestApp: `data-m2-id`, `data-selected`,
  `data-region='progressive'`, `data-world-top`, `data-camera-scale`, `data-stage`,
  `data-generation`, `canvas.progressive-canvas`.
- **Selection** is fail-closed: a stable selected real card is guaranteed (with a
  visible-hit fallback click); `selectedBefore === null` throws; no
  `selectedBefore===null || …` escape; `selectedAfter === selectedBefore` required.
- **Before/after counters** are fail-closed: `__dfGlM2Counters` + `readGlDiag`
  (redraws/losses/restores/draws/programBuilds/programFailures) must all be
  finite; `numDelta` rejects null; a reset that zeroes counters yields a
  non-positive delta (caught, not recovery).
- **Calling APIs** all exist: `loseWebglContext`/`restoreWebglContext`
  (browser.mjs), `sampleRegion`/`decodePng` (png.mjs), `visibleHitCenter(s)`,
  `glCounters`, `hitRects`, `hitRectFor`, `canvasShot`, `domRows`, `domRowIds`.
- **No-GL selection assumption** is sound: the accessible band list is DOM-based
  (independent of GL); `zoom-fallback-non-webgl` requires `!webgl2`,
  `__dfGlM2 === "undefined"`, rows >= 4, and a genuine `data-selected` after
  `clickRowById`. (Unreached live — confirm on the next run.)
- All **88 coverage ids** and previous strength are PRESERVED (no id changes, no
  weakened assertions).

### 14.4 Window §14–17 navigation rework (Phase-20; TOP visible != subscription anchor)
- **Root cause:** `ForestApp.maybeRefetchWindow` re-anchors only after
  `>= BandRows(40)` rows moved, a `hasMore` EDGE, or an explicit `force`. The
  §12/§13 inserts happened while ben was SCROLLED, so `rebaseOrigin` left the slot
  origin (`data-window-origin-y`) NON-ZERO — `rank*80` alone is NOT the app-world
  target, and a ~9-row pan back is below the 40-row gate (brittle).
- **Case 14 (`win-anchor-lost-fallback`):** (a) click the REAL new-root
  jump-to-top control (`[data-indicator='new-root']` → `scrollToTop()` sets
  `anchor=None` + `topPending`, re-watches the top; `rebaseOrigin` puts origin at
  0 on arrival); require `anchor=None` / advanced generation / live / real rows.
  (b) pan to `a2Rank*80 + originMeasured` (MEASURED trusted translation read from
  `data-window-origin-y`, never assumed 0). (c) force the watch deterministically
  by folding a DIFFERENT visible safe branch below n-oak-a-2 (`n-oak-a-1`):
  `toggleFold` → `maybeRefetchWindow(force=true)` anchors at `topId` (the
  top-visible row; verified ForestApp.scala:1035/1056). Gate on live generation +
  restored order. The preceding neighbour (n-oak-a) + SQL order are unaffected by
  the fold; `assertFinalEquivalence` is a DOM-subset-of-protocol check, so a fold
  (row absent from DOM) cannot break it.
- **Cases 15/16 (`win-resolve-canonical-pin`, `win-selection-eviction-survival`):**
  verify n-oak-a is genuinely RENDERED (`ensureRowRendered`) BEFORE each of the
  two clicks — never click an absent row; if absent, pan to its measured app
  position in bounded legs.
- **Case 17 (`win-history-multipage-live`):** the §16 eviction drags leave ben far
  below the top; a bare `panToExactWorldTop(0)` exceeds the 40×300=12000 budget.
  Return with `panWorldTopBounded` (bounded measured legs) + verify rendered.
  The `node_events` base is MEASURED from real SQL (`histBase`), then the +60
  append must be EXACT (`=== histBase + 60`) — `growFixtureScript` seeds
  conversations/nodes/node_flat but NOT `node_events`; the in-memory
  `SyntheticForest.nodeEvents` (3 for n-oak-a) is the M1 model and never reaches
  the M2 SQL fixture, so the prior hardcoded `n >= 63` was already unsound.
- **Helpers added (module scope):** `parseGenStrict`, `readOriginY`,
  `panWorldTopBounded`, `ensureRowRendered`, `OUT_WATCH_OBSERVER`. The deep (§13b)
  and earlier proofs are UNTOUCHED. All 88 ids preserved.

### 14.5 Phase-20 residual (needs the next LIVE grant)
- The gen-2 strengthenings (`released === heldCount`, `delivered` delta,
  `genFinal === genBeforeRelease`, both stages Full, one held subId) and the
  outgoing observer are statically reasoned, UNEXECUTED. Whether the hold
  genuinely engages app-side (C/B: `slotFor` history type-gating, post-release
  frame delivery) remains open.
- The window §14–17 rework (jump-to-top, measured-origin pan, `toggleFold` force,
  bounded returns, measured `node_events`) is statically reasoned, UNEXECUTED;
  origin stability during a long bounded pan is assumed (§15–17 perform no node
  insertions/removals, so flat ranks — and thus the origin — are stable).