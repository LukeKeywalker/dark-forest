# DarkForest M4 contract — controls, selection, palettes, accessibility

**Owner: M4 worker. Status (HISTORICAL slot note — M4-B4, preserved as authored):
static-only (no build/sbt/test run this round; every claim was source-level).
B1–B3 baseline (six themes, bounds traversal, tree semantics, 32 pins, filters;
B3 compiled and tested GREEN on coreJVM+coreJS) + B4: SERVER-SIDE full-scope
filters (`view` on every watch, fresh generation + top re-anchor per criteria
change), rich history (`History.rich=true`, server context rows), the real
RunInfo inspector, the explanation seam (LIVE since M4-K1 — see §10), and the
`m2:m3:m4:` transport (M4 routing + capabilities holder). LATER corrections
are folded into this doc and labeled inline (U5 ARIA tree keys, Y2 traversal/
layout/publish split, X1 notice/guard fixes, Z2 summary-pane structure);
verification history lives in `docs/milestones/m4.md` — NO acceptance is
implied by this document.**

Scope owned:

- `browser/src/main/scala/darkforest/browser/{ForestApp,ForestCameraInput,ProgressiveScene,UiState,M4Controls,M4Selection,M4Palette,M2Stream,ProtocolClient,Main}.scala`
- `core/src/main/scala/screen/m4/{M4Palette,M4Filters,M4Selection,M4Screen}.scala`
- `core/src/test/scala/screen/m4/M4ScreenSpec.scala` (pure, both platforms)
- `browser/web/style.css` (B2: six complete themes + M4 styles + responsive)
- this document.

M1 `browser/contract.md` §7 and M2 `browser/m2-contract.md` §10 selectors are
FROZEN and UNTOUCHED; everything here is ADDITIVE. One deliberate deviation
(flagged for e2e): band-list rows are `role="treeitem"` inside a
`role="tree"` list (M4-B2 grant) — M2 §10's `role="button"` row rule is
superseded for the progressive band list; all M2 data selectors
(`[data-m2-id]`, `[data-selected]`, badges, indicators) are unchanged.

---

## 1. Data source (M4-B4: SERVER-SIDE filters + rich history over the M2 streams)

Filters are now SERVER-SIDE and FULL-SCOPE. EVERY window watch carries the
CURRENT `Some(M4Filters.State)` as the optional `view` field of
`M2ClientFrame.Watch` (presence — even a default `State` — is the run-info
enrichment trigger; `wire/m4-contract.md §8`, `server/m4-reads.md §2`). The
server narrows by the criteria AND returns the matching rows WITH their
context ancestors as real rows. Consequences:

- **The client NEVER re-filters.** Both render caches read the SAME
  server-returned window (DFS order, context ancestors included as real rows)
  — but they PUBLISH at different moments (M4-Y2): `renderRowsCache` is the
  GL/layout source and advances with EVERY current-generation snapshot chunk
  (the canvas paints the visible geometry at the FIRST chunk), while
  `orderedRowsCache` — the ACCESSIBLE interactive band list — stays
  **Live-gated** (`initialWindowPending`: rows empty AND phase ≠ Live) and
  publishes ATOMICALLY at Live, never half-applied mid-snapshot; a window
  replacement RETAINS the previous scene in BOTH caches (no blank seam, no
  old/new mixing). The old client-retained filtering (`refreshRenderRows`),
  workspace guessing (`conv-<ws>-…`) and the ≤499-row double-narrowing are
  REMOVED.
- **A criteria change is a NEW generation:** debounced (~280 ms), then a
  fresh `m2.watch` with a new `generation`, RE-ANCHORED AT TOP (`anchor=None`,
  camera scrolled to top, pending anchor cleared). Inspector, selection and
  pins are PRESERVED across the re-watch (no client data is discarded).
- **ALL subsequent watches** — zoom/stage, fold, reset, reconnect,
  pan-extend — also carry the current view at a fresh generation
  (`M2Stream.watchWindow` supplies `viewProvider()` on every send; the stored
  `windowSpec` tracks the criteria so a re-subscribe keeps them).
- **Rolling membership + the wall clock** arrive as ordinary upsert/remove
  patches on the SAME stream (an info-only change is a shape change server
  side, `server/m4-reads.md §2`) — the browser applies them with no re-watch.
- **History is RICH:** `M2ClientFrame.History` is sent with `rich=true`
  (`M2Stream.requestHistory`), so the selected node's tool/step/wait/failure
  diagnostics arrive server-decided and complete (independent selected-node
  request + replacement/paging), never client-guessed.

The pure `M4Filters` predicates remain the REFERENCE semantics and the UiState
serialization boundary; `M4ViewCodec` encodes `State` for the wire and the
server applies the same closed vocabulary. Whole-forest `m2.search` is NOT
required (server-side window filtering covers the authorized scope).

## 2. Filter contract (pure: `darkforest.screen.m4.M4Filters`) — FINAL field set

Original semantics mirrored from `darkforest/web/static/js/filters.js`:

| control | selector | semantics |
|---|---|---|
| search | `#run-search` / `[data-action="clear-search"]` | SERVER-SIDE full-scope substring over the CLOSED PUBLIC haystack (`core.ViewFilter.haystack`, five infix `ILIKE` terms): node id (covers the type prefix), canonical OWNING conversation, registered workspace, type label (`canvas`/`run`), lower-case status label — assignment/summary/transcripts/raw producer ids are UNREPRESENTABLE and can never be searched server-side (no private fields). The pure `M4Filters` reference (browser-local fallback / serialization boundary) keeps the legacy multi-field rule (id/conversation/assignment/state/badge/derived workspace) — REFERENCE-ONLY. `/` focuses; Escape clears; bound 180 chars; NOT persisted |
| workspace | `[data-action="workspace-filter"] [data-workspace="<ws>"]` | toggle per AUTHORIZED workspace (`welcome`, never invented); excluded-set semantics |
| outcome | `[data-action="outcome-filter"] [data-filter="outcome-filter"][data-value="<v>"]` | role=checkbox toggles over the CLOSED lower-case legacy vocabulary `M4Filters.LegacyOutcomes` (failed, waiting, running, finished, paused, idle, unknown); EXCLUSION set: a row is hidden iff `outcomeOf(row)` ∈ set; checked = shown |
| activity | `[data-action="activity-filter"] …[data-value="<v>"]` | mirror over `M4Filters.LegacyActivities` (thinking, tool, writing, reading, web search, waiting, subagent wait, idle). REAL SERVER ACTIVITY: the server derives `RunInfo.activity` from the winning ingest `activity` clock (closed `"unknown"` fallback when the record carries none; the failure-marker rule forces `idle`) and applies `excludedActions` server-side over that derived label; the pure `M4Filters.FilterNode.activity` seam stays the browser-local REFERENCE (its adapter reports `None` ⇒ `"unknown"` for the local fallback only) |
| failed only | `[data-action="failed-only"]` | original rule: `badge == "confirmed error"` ⇒ failed, else row state |
| unclaimed only | `[data-action="unclaimed-only"]` | rows with no claim owner up the parent chain |
| time | `#time-range` | rolling presets 600/3600/86400/604800 s + **custom range** (`custom` option → two `datetime-local` fields `#time-custom-from`/`#time-custom-to` + `[data-action="apply-custom-time"]`); validation = original rule: wall-clock must round-trip through the instant (DST check) and start ≤ end; failures surface as `[data-indicator="time-error"]` (role=alert) and never touch the filter |
| summary + reset | `#filter-summary` / `[data-action="clear-filters"]` | "N of M runs · Search: … · Outcome: … hidden · …"; hidden-clear when default |

**Exact exclusion semantics (final — no further grants):** `State` fields are
`search, excludedWorkspaces, excludedOutcomes, excludedActions, failedOnly,
unclaimedOnly, time`. The three sets are plain `Set[String]` (≤64 bounded,
non-empty entries): a row is hidden iff its value ∈ set; empty set hides
nothing; the control vocabularies are the CLOSED lower-case legacy lists, but
UNKNOWN values are allowed as entries (sets are never validated against the
vocabulary). Predicates compose CONJUNCTIVELY: `failedOnly` + outcome
exclusion interact as documented (excluding "failed" under failedOnly
empties the result; excluding a non-failed outcome removes nothing extra).
Activity filter: `actionOf(row) = row.activity.getOrElse("unknown")`.

- **Context ancestors (M4-I2 mechanism):** the wire record carries NO ancestor ids
  (`M2NodeRecord` never sends them), so the SERVER serves a hit's visible ancestors as
  REAL ROWS of the filtered window: a row iff structurally eligible AND (it matches the
  view OR some node in its subtree matches) — engine `WindowEngine.hasHitDescendant`
  (memoized bottom-up) / PG index-range subtree `EXISTS` (`tools/engine/m4-filters.md`
  §2/§4). Rows so admitted drop out of `ancestorIds`/`edgeClipped` (they ARE rows);
  `renderRowsCache`/`orderedRowsCache` read the server-returned list as-is (no client
  filtering), so resolve/band/restore and the render list agree.
- **Selection-hidden notice:** `[data-notice="selection-hidden"]` (original text).
- **Workspace is SERVER-SUPPLIED** (M4-B4): the server scopes each row by its
  authorized workspace and fills `RunInfo.workspace`; the filter chips list
  the `welcome`-authorized workspaces (`workspacesVar`, never invented) and
  the server applies `excludedWorkspaces` server-side. No client derivation.

## 3. Selection contract (pure: `darkforest.screen.m4.M4Selection`) — PINS

Original semantics from `darkforest/web/static/js/forest.js`:

- **Pin shape (final):** `Pin(nodeId, conversationId: Option[String],
  observedRev: Option[String])` — the CANONICAL conversation id and the
  ACTUAL DISPLAYED claim revision, captured ONCE per id. `State.pins`
  (primary first, then insertion-ordered extras) is the EXACT command input
  for later M4 management commands — one pin per selected row; the machine
  never invents a conversation id or revision.
- **Bound: at most 32 pins** (`MaxPinned = 32`, primary + extras), oldest
  extra evicted first on overflow; `State` construction enforces it.
- **No reinterpretation:** surviving ids KEEP their captured pin through
  membership churn, newer badges, eviction and projection patches — only a
  genuinely new id (or an explicit re-select) captures fresh values.
  `reconcile` runs ONLY for explicit server-side removal (never eviction: an
  evicted card stays selectable by ID with its pin intact).
- **Plain click / Enter:** ONE primary (resolve/pin/history flow unchanged);
  `data-selected="true"` + `aria-selected`/`aria-pressed`.
- **Ctrl/Meta click, Ctrl+Enter, Space, or multi-select MODE**
  (`[data-action="multi-select"]`, aria-pressed — touch/keyboard mode: plain
  taps toggle membership): set toggle with collapse — removing the last id
  clears; collapsing to one promotes it to primary (re-resolve); several ids
  sit pinned with NO primary (claim gate closed, `syncMultiClaimGate`).
- **Marquee:** Shift+drag or `[data-action="marquee"]` mode; mouse only;
  4 px threshold (below = click); pan layer suppressed only for the gesture.
  Picking resolves through the drawn card rects (`hitTestRect`); EACH picked
  **selectable root** (depth-0 row with a canonical conversation; aggregate/
  unresolved rows are NOT selectable roots) contributes its own pin built
  from the record the scene ACTUALLY drew (displayed revision; projection is
  non-regression guarded). Ctrl/meta ADDS, otherwise REPLACES; bounded to 32.
- **Announcements** (role=status, `.m4-notice [data-notice]`): kinds
  `filters`, `selection`, `selection-hidden`, `marquee`, `palette`, `focus`.

## 4. Keyboard / accessibility contract

- Band list: `role="tree"` with aria label; rows are roving `role="treeitem"`
  with LIVE-bound `aria-level` (depth+1), `aria-expanded` (fold state; leaf
  rows report "false" — Laminar 17 cannot drop an attribute reactively,
  simplification flagged for relay), `aria-selected`/`aria-pressed`, live
  `aria-label`. Rows bind LIVE off the projection (data-node, indent,
  heading, level): an upsert patches the element in place — **no stale
  captures, no focus loss on patches**.
- **Roving traversal across bounds (B2 fix; M4-Y2 treeitem-only + preventScroll):**
  ArrowUp/Down, PageUp/Down (10), Home/End move focus across the RETAINED window —
  these keys are owned by traversal ONLY while a `treeitem` is focused
  (`stopPropagation`; the region camera never double-handles them; the zoom keys
  +/-/0 are NOT in the set — the camera keeps owning them wherever focus sits).
  The target row is REVEALED by a scale-preserving CAMERA pan (pointer anchor
  preserved; bounded `panRows`, ≤ `RevealPanMaxRows` per hop) and the row receives
  `focus({preventScroll: true})` — the page NEVER scrolls the row into view (a bare
  `focus()` would displace the canvas out from under pointer/wheel gestures);
  at a window edge with server `hasMore` in that direction the window is EXTENDED by
  a forced refetch anchored at the edge row (the existing slot-delta rebase keeps
  the focused row's app position — offset preserved under patches). With nothing
  more beyond, the edge is announced and focus holds. Pending focus retries across
  RAF/patches until mounted (bounded attempts). Announced ("Row i of N focused.").
- **Tree keys (M4-U4/U5 ARIA treeview convention — the earlier mapping was
  INVERTED relative to ARIA and the code comment; corrected):** ArrowRight
  OPENS a collapsed foldable branch; on an ALREADY-OPEN branch it descends to the
  FIRST child; on a leaf (or an open branch with no retained child) there is NO
  unexpected move. ArrowLeft COLLAPSES an expanded branch; on a child it returns
  to the RETAINED parent; on a root (no retained parent) there is NO unexpected
  move. Row traversal stays on Up/Down/PageUp/PageDown/Home/End.
  Enter/Space activate (Space = toggle membership). `/` focuses search.
- Every control carries an aria label + pressed/checked state; focus-visible
  rings on the theme accent; touch targets ≥44 px (coarse-pointer media).
- **Layout (M4-Y2):** desktop ≥900px is a STICKY two-column workspace
  (`grid-template-columns: minmax(340px, 2fr) minmax(300px, 1fr)`,
  `max-width: 1280px` — an ~820px canvas at a 1280px viewport); narrow screens
  (<900px) keep the single-column flow; <640px keeps the original mobile layout.
- **M4 notice area (M4-X1):** the M4 announcements live in a DEDICATED
  `.m4-notice` role=status area with NO shared `.notice` base — the frozen
  legacy selector `.notice:not(.m2-notice)` resolves to EXACTLY the M1 notice
  area (M1 selector restored), and M4 filter/selection/marquee/palette/focus
  notices never displace the M2 anchor-lost/resnapshot/revoked notices.
  UiState loads defensively against JS `undefined`/`null` shapes (a
  `typeOf`-string check runs BEFORE any `.length`/`.nonEmpty` — an older-
  generation persisted save loads, never crashes the mount; `sessionStorage`
  `getItem` is treated as `String | null`). A bounded INITIAL-MOUNT M1
  fallback timer (1200 ms, cancelled by `m2.supported`, cleared on dispose)
  hands over to the exact M1 flow — it never waits forever.

## 5. Palette contract (six complete CSS themes; pure: `darkforest.screen.m4.Palette`)

Closed enum `Palette`: `forest`, `gruv-light`, `gruv-dark`, `paper`, `ink`,
`crt`.

- **CSS side (B2: IMPLEMENTED in `browser/web/style.css`):** six COMPLETE
  `:root[data-theme=…]` blocks on the `--forest-*` token contract (bg, panel,
  card, card-selected, edge, text, muted, accent, warn) + `color-scheme`;
  forest = the browser app's own tones (GL-consistent); the other five
  reproduce the ORIGINAL dashboard palettes
  (`darkforest/web/static/style.css` lines 23–101) mapped onto the tokens.
  Every component consumes the tokens ONLY. `document.documentElement[data-theme]`
  is set by the app; persistence uses the ORIGINAL `darkforest.theme`
  localStorage key + the UiState mirror.
- **WebGL side:** `ProgressiveScene.setPalette` pushes palettes as UNIFORMS
  (no buffer rebuild, no signature churn); `Palette.Forest` reproduces the
  ORIGINAL shader constants EXACTLY. Scala-retained across context restores.
- Picker: `[data-action="palette"] [data-palette="<key>"]` aria-pressed
  toggles; announcement `[data-notice="palette"]`.

## 6. Relay items (NOT owned this round — coordinator to route)

1. **Workspace (RESOLVED by M4-B4):** the client derivation (`conv-<ws>-…`)
   is REMOVED. The inspector reads the server-supplied `RunInfo.workspace`;
   workspace filtering is applied SERVER-side over the authorized scope and
   the chips list the `welcome`-authorized workspaces. An explicit
   `M2NodeRecord.workspace` field is no longer required for the M4 surface
   (decode stays strict/additive if it ever lands).
2. **Row activity field:** the server supplies `RunInfo.activity` for the
   inspector and applies `excludedActions` server-side;
   `M4Filters.FilterNode.activity` remains the pure-reference seam
   (`ForestApp`'s adapters still report `None` ⇒ "unknown" for the local
   fallback). The closed-vocabulary activity filter works either way.
3. **Whole-forest search (§1 `m2.search` proposal)** — optional future frame.
4. **`browser/.../Main.scala` (not owned):** ForestApp self-restores the M4
   UiState keys in `start()` (idempotent); no Main change is REQUIRED.
5. **`ToolbarControl` enum growth:** the parallel closed
   `M4Screen.M4Control` vocabulary stays; folding into the frozen M1 enum is
   a coordinator decision.
6. **`aria-expanded` on leaf treeitems:** Laminar 17 cannot drop an
   attribute reactively; leaf rows carry `aria-expanded="false"`. A future
   Laminar upgrade (reactive optional attributes) or row-recreation on
   foldability change (rejected: focus loss) would remove it.
7. **E2E (later task):** additive selectors — `#run-search`,
   `#clear-search`, `#time-range`, `#time-custom-from`, `#time-custom-to`,
   `[data-action="apply-custom-time"]`, `[data-indicator="time-error"]`,
   `#filter-summary`, `[data-workspace]`,
   `[data-action="failed-only"|"unclaimed-only"|"marquee"|"multi-select"|"clear-filters"|"workspace-filter"|"outcome-filter"|"activity-filter"|"palette"]`,
   `[data-filter="outcome-filter"|"activity-filter"][data-value]`,
   `[data-palette]`, `[data-marquee]`, `[data-notice]` kinds §3,
   `data-theme` values §5, `[role="tree"]`/`[role="treeitem"]`.
   NOTE: row `role` changed button→treeitem (M2 §10 deviation, §header).

## 7. UiState additive keys (version stays 5; old shapes still load)

`palette: Option[String]`; `filters: Option[SavedFilters]` —
`excludedWorkspaces`, `excludedOutcomes`, `excludedActions` (bounded id
lists; FINAL M4 fields), `failedOnly`, `unclaimedOnly`, `timeMode`
("all" | seconds | "custom"), `timeFrom`/`timeTo` (search text NEVER
persisted); `multi: Option[SavedMulti]` — pins:
`SavedPin(nodeId, conversationId, observedRev)` for the primary + bounded
extras (≤32), exact captured revisions. Legacy B1 multi shapes (bare id
strings) load with conversation/rev `None` (additive within v5). HMR remounts
restore the same camera/anchor/selection (v5 locator, unchanged) plus these.

## 8. Guard / purge on loss (unchanged rules, extended)

- `accessRevoked` (M2 reset) purges: selection pins, multi-selection,
  marquee state, pending focus, multi-select mode, render list, plant flow,
  resolve bookkeeping. The filter SET survives (view-private, no row data).
- Socket loss / refusal: M3 plant session loss unchanged; M4 controls keep
  their view state (no server data). No mutation is ever retried.

## 9. Tests (HISTORICAL — core suite is B3's; GREEN on coreJVM+coreJS at its slot; M4-B4 was browser-only)

`core/src/test/scala/screen/m4/M4ScreenSpec.scala` (munit, coreJVM+coreJS
shared sources): palette wire round-trip + forest shader-constant parity +
color bounds; search/failed/unclaimed/workspace/**outcome**/**activity**/
conjunctive-composition/time/context-ancestor/bounds filter rules (incl.
legacy-vocabulary checks); selection select/toggle/collapse/**pin
capture + no-reinterpretation**/marquee-replace-add/**32-bound**/reconcile/
identity; M4 extension + closed vocabulary + narrow breakpoint +
announcement keys. No test name contains "ignore"/"skip".

**M4-B4 adds NO new pure-core tests** — its changes are browser-side
(transport, server-fed rendering, RunInfo inspector, history seam) plus CSS
and this doc. The B3 suite (27 tests × coreJVM+coreJS, GREEN) remains the
reference; browser behaviour is covered by the e2e task (later).

## 10. M4-B4 — server-side filters, rich history, RunInfo inspector & transport

**Transport (`m2:m3:m4:`, additive).** The browser hello clientId is
`m2:m3:m4:client-…` (`Main.newClientId`): the `m2:` segment still gates
progressive support and the reload harness's `startsWith("m2:")` check, the
`m4:` segment ADDITIONALLY negotiates the M4 family. `ProtocolClient` routes
an inbound frame whose top-level `"type"` starts with `m4.` through
`M4Codec.routesToM4` → `M4Codec.decodeServer` BEFORE the M3/M2 decodes; an
undecodable `m4.*` frame (or one with no handler) is `Refused("badRequest")`,
never data to guess at. The transport exposes ONE `m4FrameHandler` var and
`sendM4(frame)` (the same `canSend` gate + `Protocol.MaxClientMessageBytes`
cap as M2/M3). **Safe receive holder:** `ForestApp` installs an
`m4FrameHandler` that stores `M4ServerFrame.Capabilities` in
`m4CapabilitiesVar` (surfaced as `[data-m4-capabilities]` on the M4 strip)
and safely ignores the remaining family frames — a routed-but-unconsumed
frame is NOT a violation. The M4 jobs UI (K-line, delivered) consumes the algebras and
the explanation callback (§10 explanation seam below).

**Server-side filters.** `M2Stream` is constructed with
`viewProvider = () => Some(m4Filters.now())`, so EVERY `watchWindow` send
carries the current state. `updateFilters` publishes the state, schedules a
debounced `refilterWindow()` (fresh generation, top re-anchor) and announces.
No client re-filtering, workspace guessing or double narrowing remains.

**Rich history + RunInfo inspector.** The Summary pane is restructured
(M4-Z2): an OUTER `.inspector-summary` div hosts the selection line and the M4
run-info block as SIBLINGS; the INNER div keeps BOTH the `.summary` and
`.summary-selection` names so `.summary` textContent carries ONLY the exact
selection sentence ("Selected … at observed revision N." — the reload/e2e
exact-parse contract): run-info text never leaks into it.
`.inspector-summary { font-size: 13px }` preserves the pre-M4 outer cascade.
The run-info block renders `[data-run-info="true"]` — bounded, SAFE rows
(escaped text children only; never raw JSON, never innerHTML) for
Workspace / State / Activity / Badge / Context (used · capacity · remaining) /
Direct (input · output) / Runtime / Wait, read reactively from the selected
row's `RunInfo` (absent for aggregate/unresolved rows — honest "no data",
never a stale guess). History rows keep the `data-history-row` selector +
kind label (M1–M3 fixture labels) and render a bounded scalar data summary
(≤6 pairs, capped lengths, nested values never dumped). A label-only refresh
never takes focus or mutates pins (rows are LIVE-bound; `ensureRowFocus` only
re-seeds a vanished focused id).

**Explanation seam (LIVE since M4-K1 — no longer a reserved seam).** On an
APPROVED diagnostic row — wire kind `tool error`, or `outcome` whose data
`state` is the closed `failed` label — WHEN the row data carries the opaque
STRING `eventSeq` AND the selection resolved to a canonical conversation id
AND `explainEnabled` is announced, the row renders
`button.history-explain[data-action="explain"][data-event-seq][data-conversation-id]`
invoking `onExplain(conversationId, nodeId, eventSeq)` — WIRED to the M4 jobs
driver (`M4Jobs.requestExplain` sends `m4.explain` via `sendM4`). The request
is ALWAYS explicit (one bounded explanation per click) — never an automatic
external call.

**New additive selectors (M4-B4):** `[data-run-info="true"]`,
`.run-info` / `.run-info-row` / `.run-info-label` / `.run-info-value`,
`.history-row-time` / `.history-row-kind` / `.history-row-data`,
`.history-explain[data-action="explain"][data-event-seq][data-conversation-id]`,
`[data-m4-capabilities]`. The `data-history-row` + kind-label fixtures and
every M1–M3 selector are UNCHANGED.

**HMR / dispose.** `dispose` clears the debounced filter re-watch timer; the
M4 transport handler and capabilities holder are per-connection. HMR remounts
restore camera/anchor/selection (v5) + the M4 UiState keys (§7) unchanged.