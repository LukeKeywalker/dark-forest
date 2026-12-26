# e2e/m4-legacy.md — M4 `legacy` parity e2e case (M4-L1 worker, Pi-Base-Local Qwen4)

> **Status: PROMOTED (M4-U3 build/test slot). The U1/U2 revisions were
> authored STATIC-ONLY in the isolated draft `target/verification/m4-U-draft/`
> and promoted to `e2e/harness/legacy.mjs` here; this revision's first real
> optimized E2E runs execute via `bash tools/engine/m4-gate.sh U3-rN e2e
> --case legacy --seed 21627` (bounded runs ≤7, unique slugs, every failure
> preserved, no bypass). The first live run of the ORIGINAL L1 revision
> (e2e-20261224T030846Z-seed21627-legacy) passed 18/24; the six genuine
> failures were fixed by the M4-U1/M4-U2 harness/fixture corrections below
> (no evidence id or assertion strength was weakened at any point). The M4-U3
> gate runs (U3-r1..U3-r5, every failure preserved) converged on **U3-r5:
> rc=0, junit 24/24, 0 failures** — the residual issues were all HARNESS
> timing/sequencing (stale app roving-focus seeding; the badge ladder's
> missing `setSearch`; the post-purge DOM re-probe aimed at a strip the product
> hides post-purge) plus ONE transient foldability (the projection must
> materialize the root's parent link before ArrowRight — a bounded
> wait-for-foldable precondition now gates the press). NO browser control or
> CSS change was needed; no product defect was found in the owned-path scope.
>
> **M4-U4 (authored STATIC-ONLY in `target/verification/m4-U4-draft/`,
> PROMOTED to live in the M4-U5 build/test slot): the coordinator review
> found the PRODUCTION tree keys INVERTED
> relative to the ARIA treeview convention (and the code's own comment) —
> `ForestApp.scala` Right FOLDED an expanded branch, Left UNFOLDED a collapsed
> one. The authorized draft `browser/.../ForestApp.scala` copy fixes them to
> ARIA: Right OPENS a collapsed branch / descends to the FIRST child on an
> open branch; Left COLLAPSES an expanded branch / returns to the PARENT on a
> child; leaves and parentless roots no longer move unexpectedly (traversal
> stays on Up/Down/Page/Home/End). The draft `e2e/harness/legacy.mjs` mirrors
> the new sequence on the ACTUAL mount (Left-collapse → Right-reopen →
> Right-descend → Left-return, all gated; the U3-r5 wait-for-foldable gain is
> PRESERVED). No other changes; the gate runs execute in THIS slot via
> `bash tools/engine/m4-gate.sh U5-rN e2e --case legacy --seed 21627` (≤4
> runs, unique slugs, every failure preserved, no bypass).**
> Owned paths: `e2e/harness/legacy.mjs`, this file, and — for M4 legacy
> control fixes only if the slot's runs expose product gaps —
> `browser/src/main/scala/darkforest/browser/` + `browser/web/style.css`.
> No shared file, registration, inventory entry or other worker's tree was
> touched.
> Behavior sources (source-only reading, synthetic only):
> `docs/dark-forest-{rewrite,e2e}.md` (the `legacy` row), `browser/m4-controls.md`
> (B4/B2 selectors + contracts), `browser/m4-jobs.md` (K1 seams),
> `server/m4-reads.md` (J1 gate/filters/rich history/frozen clock),
> `wire/m4-contract.md` (§8 view/info/rich shapes, §1 capabilities),
> `server/m4-contract.md` + `server/contract.md` (env/switches),
> `e2e/contract.md` + `e2e/m3-ingest.md` (harness conventions),
> `darkforest/web/{snapshot,ingestion}.py`, `darkforest/events/*.py`,
> `tests/ui/test_selection.cjs` / `test_canvas_time.cjs` (original semantics),
> `characterization/README.md`, live browser/server/wire sources for the actual
> selectors (`ForestApp`, `M4Controls`, `M4Selection`, `M4Palette`,
> `ProgressiveScene.__dfHits`, `style.css` theme tokens + 640px breakpoint).
> **No real data, state, logs, env files, keys or credentials were used or are
> reachable. No delegating. No build/sbt/test/check script, service or
> container was run in this slot.**

---

## 1. What this case proves

A REAL Playwright functional case against the OPTIMIZED app bundle served by
the real Scala server, with **BOTH M4 synthetic switches enabled**
(`DF_M4_MANAGE=synthetic`, `DF_M4_EXPLAIN=synthetic` — dispatcher/server.mjs
relay, §3). Server, SQL pg and browser machinery are exactly the
`e2e/harness/ingest.mjs` conventions (isolated contexts, synthetic
test-session cookies, SwiftShader software WebGL2, bounded observable waits).
All fixture rows enter ONLY through the real producer path —
`postIngest` on the **mounted** `/dark-forest/ingest` endpoint (imported from
`ingest.mjs`; 204-truly-empty enforced). PgHarness is READ-ONLY except ONE
scoped synthetic grant-revocation `DELETE` in the final phase (disposable
fixture, synthetic actors only).

The case is COMPLEMENTARY to the frozen inventories: replay/duplicate/conflict/
cycle mechanics stay with `ingest` (this case adds late-out-of-order clock
preservation on its own fixture); guarded archive/delete/MyClaims/release,
explanation-on-demand and the ACL revocation matrix belong to the M4-K1/ACL
worker (this case proves only the NO-AUTOMATIC-EXPLANATION invariant, the
view-private purge semantics of `browser/m4-controls.md` §8 and accessible
focus); `ingest` already covers cyclic/duplicates/conflicts.

24 evidence ids (`M4_LEGACY_EVIDENCE_IDS`, execution order; every id recorded
by a LITERAL `Recorder.record` call — the `e2e/run` attestation convention).

## 2. Fixed synthetic fixture (deterministic; canonical lowercase UUIDs)

Forest `main`; T0 = `1700000000` (integer-valued stable clocks); the timer
fixtures use seconds RELATIVE to the fresh system clock captured at case start
(the main run carries NO `DF_M4_NOW_SECONDS`; the frozen phase restarts with
an isolated config, §4). Event ids carry the `leg-` prefix and must NEVER
appear in any wire frame, DOM text or history data (raw-producer-id
non-disclosure). Leak markers `SYNTHETIC-LEGACY-TRANSCRIPT-{INPUT-4e7f,
OUTPUT-9c1d}` must never reach wire/DOM/history data.

| Node | Workspace / state | Role |
|---|---|---|
| `canvas:9f2c6d8a-…` ROOT_A (T0+1000) | oak, free rev 0 | parents the search/diag children; fold + anchor + pin target |
| `session:synthetic-legacy-offwin` | child of ROOT_A (T0+1010) | assignment carries `SYNTHETIC-OFFWIN-TOKEN-7d3a` — the off-window search hit |
| `session:synthetic-legacy-run` | child of ROOT_A (T0+1200) | running/tool + usage split across TWO events (M4-U1): `{used:12.5, capacity:100}` @T0+1202 and `{input:3, output:7.5}` @T0+1203 — the ingest layer skips `used` on any event carrying `input` (RunIngest.clockEntries) and RunInfo rule 3 drops it on identical clocks, so ONE combined event makes `used` unrepresentable — RunInfo context/tokens |
| `session:synthetic-legacy-wait` | child of ROOT_A | waiting + `wait timing` (call/related 64-hex, start true, timeout_ms 5000) |
| `session:synthetic-legacy-ok` | child of ROOT_A | outcome finished — outcome-filter target |
| ROOT_FAIL (T0+1300) + `session:synthetic-legacy-fail` | oak | failed outcome — failed-only target |
| `session:synthetic-legacy-diag` | child of ROOT_FAIL | rich history: step (+source_ref), tool error (+transcript with leak markers), wait timing, failed outcome, `diagnostic` failure_code `context_limit` |
| ROOT_OLD (T0+10) | oak, oldest birth | off-window control |
| ROOT_ARCHIVE (T0+1400) + `session:synthetic-legacy-hidden` | oak, metadata `archived:true` | hidden subtree — search non-leak (`SYNTHETIC-HIDDEN-TOKEN-2b8c`) |
| ROOT_MAPLE (T0+900) + `session:synthetic-legacy-maple` | **maple — unauthorized for ana** | workspace non-leak (`SYNTHETIC-MAPLE-TOKEN-5f6e`) |
| ROOT_ROLL (now-580) + child | oak | frozen-set member (born in the future of the frozen clock) |
| ROOT_STALE (now-100) + `…-stale` | oak | running/tool, contact now-45 (case-start ladder; stale by badge phase) |
| ROOT_HUNG (now-100) + `…-hung` | oak | running/writing, contact now-10, progress now-280 (case-start ladder) |
| ROOT_STALE2 / ROOT_HUNG2 + children | oak, born at BADGE-PHASE start (post-99, the batch second — keeps both subtrees inside the ~5-row mounted top slice) | **live** ladder fixtures posted inside the phase (M4-U2 STAGGERED thresholds): stale2 running/tool contact post-51 (→ stale at post+9s), hung2 running/writing contact post-10 + progress post-281 (→ possibly hung at post+19s; the hung row's stale-wins takeover only at post+50s). Each row is MOUNTED via its matching server search needle, clicked ONCE, gated on a MANDATORY resolved-pane baseline Badge=`none`, then the LIVE change is polled (never re-clicked); after the observation the search is cleared and the SAME positive selection identity is waited for |
| 50× `canvas:f00d0000-…` filler roots (T0+1001..T0+1050) | oak, authorized | **beyond-all-bands filler batch** (M4-U2, posted inside the search phase): pushes the ROOT_A subtree ~50 rows down the DFS order so `…-offwin` sits strictly outside the tiny 2/2 window's ENTIRE bounded snapshot (geometry AND overscan); all 50 must ride the default window (fixture-side non-vacuity) |
| ROOT_ROLL2 + child | oak, born at EXPIRY-PHASE start-580 | **dedicated** rolling-expiry fixture posted inside the phase (expires ~20s later, no further ingest) |
| ROOT_FROZEN (T_FROZEN-300) + `…-frozen` | oak | frozen-clock set member; child running/tool contact T_FROZEN-30 (FRESH at the frozen clock, pinned) |

Seeded baseline anchors reused: `conv-oak-target` (free rev 7 — claimed by ben
at rev 7→8 via the REAL M1 claim path inside the case, as unclaimed-only
fixture), ana/ben/rae oak grants, no maple membership.

The two in-phase fixtures (stale2/hung2, roll2) exist because the phases'
runtime is NOT bounded relative to case start: a case-start-relative ladder
clock would already have crossed its threshold (or expired) before the phase
runs. Each phase captures its own head baseline AFTER posting its fixture —
the same-head constraint covers everything AFTER the post.

## 3. Integration surface (for the main-dispatch/coverage integrator — NOT
this worker's files)

1. **Dispatcher env (server.mjs relay — REQUIRED):** add to
   `EXTRA_ENV_ALLOWLIST` in `e2e/harness/server.mjs`:
   - `DF_M4_MANAGE` — must equal `"synthetic"` (fail-closed otherwise);
   - `DF_M4_EXPLAIN` — must equal `"synthetic"`;
   - `DF_M4_NOW_SECONDS` — strict decimal per `server/m4-reads.md` §4
     (only the frozen phase sets it, via the method below);
   and in `main.mjs`: `needsToken` gains `"legacy"`; set
   `extraEnv.DF_INGEST_TOKEN = producerToken`,
   `extraEnv.DF_M4_MANAGE = "synthetic"`,
   `extraEnv.DF_M4_EXPLAIN = "synthetic"` (in memory only — never argv/file/
   recorded). The main run must NOT set `DF_M4_NOW_SECONDS`.
2. **Frozen-clock relay (REQUIRED for id 23):** add
   `ServerProcess.restartWithExtraEnv(overlayOrNull)` — merge the overlay into
   the spawn env (`{...baseEnv, DF_PORT, ...overlay}`), restart on the SAME
   classes/port/DB; `null` restores the base overlay. The current `server.mjs`
   freezes `#extraEnv` at construction, so a frozen-clock restart is impossible
   without it; `legacy.mjs` FAILS CLOSED (records the id FAILED with the exact
   gap, then throws) when the method is absent.
3. **Dispatch:** add `"legacy"` to `CASES` in `main.mjs` and call
   `runLegacyCase({ server, pg, browser, contexts, recorder, repoRoot,
   producerToken })` (import from `./legacy.mjs`). Signature parity with
   `runIngestCase`; `repoRoot` is accepted but unused (no child process).
4. **Coverage:** add `"legacy": [...]` to `e2e/coverage.json` with EXACTLY the
   24 ids of `M4_LEGACY_EVIDENCE_IDS` (exported, execution order). Add
   `"legacy": "e2e/harness/legacy.mjs"` to the `e2e/run` attestation's
   `CASE_MODULE` map and `"legacy"` to `CASES_ALL` (canonical name; the
   runbook's case name is `legacy`).
5. **Timeout:** the case is designed for the default 300 s, but the timer
   phases add bounded waits up to 15 s + 15 s (M4-U2 ladder transitions,
   poll every 250 ms) + 40 s (rolling expiry, poll every 500 ms; typical
   convergence 20–25 s) plus two server restarts (~10–20 s each). Recommend
   `--case-timeout 420` for `legacy` runs, or keep 300 s and accept the
   bounded worst case (~250 s observed-bound sum).

## 4. Frozen-clock exact projection check (id 23, isolated config + restart)

`T_FROZEN = T0 + 4000 = 1700004000`. Sequence:
1. Fresh-clock CONTRAST: a raw view read shows `…-frozen` (running/tool,
   contact T_FROZEN-30 — years in the past of the fresh clock) badge `stale`.
2. `restartWithExtraEnv({DF_M4_NOW_SECONDS: "1700004000"})`; the page's socket
   reconnects to the same origin (claim-lifetime pattern).
3. Raw M4 view read (`time last 600`) at the frozen clock: EXACT membership —
   **{ROOT_FROZEN, SESSION_FROZEN} = 2 rows** (M4-U1: `ViewFilter.matchesTime`
   pins BOTH bounds of `TimeRange.Last` INCLUSIVELY — `birth >= now - d &&
   birth <= now`; the now-era RELATIVE fixtures ROLL/ROLL2/STALE/HUNG/STALE2/
   HUNG2 (+ children) were born in the FUTURE of the frozen clock and are
   EXCLUDED BY DESIGN — documented production semantics, not a gap; the T0-era
   roots (A/OLD/FAIL), the beyond-all-bands fillers (T0+1001..1050), the
   hidden/archived and unauthorized maple roots and seed-era births all fall
   below T_FROZEN-600). The exclusions are asserted EXPLICITLY (bounded probe
   list: the 12 relative-fixture ids + ROOT_A/…-run/ROOT_FAIL/…-diag/ROOT_OLD/
   n-oak-a) so a future semantic drift fails closed. A bounded second read
   (poll 2.5 s) must return the IDENTICAL set (the frozen clock does not
   advance — no rolling-expiry drift).
4. Badge pinning: `…-frozen` badge stays empty (contact T_FROZEN-30 is fresh
   at the frozen now: 30 < 60) — the fresh-clock contrast proves the pin is
   real, not vacuous.
5. Head unchanged across the frozen reads; `restartWithExtraEnv(null)`
   restores the fresh clock on the same classes/port/DB.

## 5. Evidence matrix (24 ids; EXACTLY `M4_LEGACY_EVIDENCE_IDS`)

| # | id | arrange/act | required observation |
|---|---|---|---|
| 1 | `legacy-fixture-posted` | 3 batches via `/dark-forest/ingest` | all 204; ROOT_A projected (oak, free rev 0), child visible, archived root hidden, maple present-but-unauthorized; head baseline |
| 2 | `legacy-gl-dom-tree-parity` | mounted page | real WebGL2 + nonblank composited pixels; every `window.__dfHits` GL id present in the DOM band list; `role=tree` with `treeitem` count == DOM rows, `aria-level`/`data-m2-id`/`data-selected` on every row |
| 3 | `legacy-replay-late-outoforder-preserving` | late t=T0+1190 then out-of-order t=T0+1200 vs winner T0+1201 | 204/204; born=min=1190; activity clock `leg-run-act`/`tool` never displaced |
| 4 | `legacy-search-offwindow-ancestors` | beyond-all-bands filler batch (50 oak roots) posted FIRST; tiny unfiltered window (budget 2/2, anchored ROOT_ROLL) excludes the hit; type `synthetic-legacy-offwin` | hit is STRICTLY OUTSIDE the geometry AND overscan bands (beyond the entire bounded snapshot; hit-band diagnostic); all 50 fillers ride the default window; raw filtered read returns hit + context ancestor ROOT_A as REAL rows; mounted DOM shows both; debounced fresh generation |
| 5 | `legacy-search-hidden-nonleak` | search hidden + maple tokens | raw rows = 0 for both (hidden BEFORE counting; unauthorized never rides); DOM excludes both subtrees |
| 6 | `legacy-workspace-filter` | chips; toggle oak | chips list authorized workspaces only (maple absent); DOM + raw `excludedWorkspaces:["oak"]` drop the oak fixture; clear-filters restores |
| 7 | `legacy-time-rolling` | preset 600 + raw read | now-era STALE/HUNG roots kept; T0-era + frozen-era dropped (DOM + raw) |
| 8 | `legacy-time-custom` | custom now-700..now-5 + invalid start>end | exact raw membership; DOM fields `#time-custom-from/to` + apply; invalid → `[data-indicator="time-error"]` role=alert, filter UNTOUCHED |
| 9 | `legacy-failed-unclaimed` | ben claims TARGET 7→8 (real M1 path); failed-only; unclaimed-only raw | aria-pressed; DOM keeps failed subtree/drops finished; raw unclaimed window excludes the owned TARGET, keeps unclaimed rows |
| 10 | `legacy-outcome-activity-filters` | toggle checked=shown checkboxes; baseline + deltas synchronize on an independent raw full-window read (M4-U1: the prior phase's clear-filters re-watch transient is never a valid baseline) | summary reaches the SETTLED full-window count (exact raw membership) before any exclusion; excluding finished removes EXACTLY the finished rows (exact delta); excluding tool removes EXACTLY the tool rows too; conjunctive failedOnly+excluded-failed empties the result |
| 11 | `legacy-filter-summary-reset` | search + clear | `#filter-summary` shows "N of M runs · Search: …"; clear-filters empties search + summary |
| 12 | `legacy-keyboard-traversal-zoom` | arrows/Home/End/tree keys; +−0 (M4-U1/U2: content-exact settle via an independent raw read; every keydown guarded to originate inside the band list; M4-U3: **Home FIRST seeds the APP roving focus deterministically** — page.focus moves only DOM focus, the app Var can hold a stale reseed: U3-r1 proved base=8 at traversal start, breaking ArrowUp AND the fold check; M4-U4: **tree keys follow the ARIA treeview convention** — production was INVERTED (Right folded / Left unfolded; the draft ForestApp fix swaps them): Right OPENS a collapsed branch and descends to the FIRST child on an open branch; Left COLLAPSES an expanded branch and returns to the PARENT on a child; leaves/parentless roots never move unexpectedly) | focus moves with "Row i of N focused" announcement; Home seed announced (Row 1 of N); REAL traversal beyond the mounted slice — bounded ArrowDown loop past the initial slice, focused row EXACTLY the raw window row at that index AND mounted; End/Home announcements carry the EXACT raw window count and the focused row is EXACTLY the raw window's last/first row; **M4-U3: a bounded WAIT-FOR-FOLDABLE precondition (`aria-expanded=true`) gates the tree-key press (PRESERVED in M4-U4)** — U3-r4 proved foldability is TRANSIENT (the projection must materialize the root's parent link; pressing early degrades the tree key to a traversal move), U3-r5 confirmed the wait materializes it; **M4-U4 ARIA sequence on the ACTUAL mount, all gated: LEFT-collapse (`aria-expanded=false` + fold control VISIBLE + child ABSENT + `data-folds` INCREASED) → RIGHT-reopen (`aria-expanded=true` + child BACK + `data-folds` RESTORED) → RIGHT-descend-to-first-child (focus on the mounted first child) → LEFT-return-to-parent (focus back on the root)**; keyboard zoom: `-` below the PRIOR `+` scale, `0` resets to baseline; `data-motion=reduced` |
| 13 | `legacy-anchor-selection-pins` | click, ctrl-click, Space, collapse; live upsert | anchor set; pins 2→3→1 with primary promotion; anchor + selection survive a live patch at the same generation |
| 14 | `legacy-marquee-mouse` | marquee mode + drag over `__dfHits` rects | live `[data-marquee]` rectangle during the gesture; selected == exactly the intersecting drawn selectable roots (≤32) |
| 15 | `legacy-folds-view-private` | fold ROOT_A; ben's separate context; live patch | children hidden + aria-expanded=false + data-folds≥1; ben's view unaffected; fold survives a same-generation patch |
| 16 | `legacy-mobile-touch-indented` | 390px context, hasTouch; multi-select mode; taps | child margin-left > parent (indented mode, 640px breakpoint); plain taps toggle membership |
| 17 | `legacy-themes-pixels` | cycle six `[data-palette]` | `data-theme` + original `darkforest.theme` localStorage + aria-pressed all match; six distinct `--forest-bg` tokens; distinct real screenshot pixel signatures (≥2 colors each) |
| 18 | `legacy-run-info-context-tokens` | select `…-run` (pane read waits until POPULATED — `model.selection` lands on the resolve round trip, M4-U1); raw enriched read | inspector rows Workspace/State/Activity/Context (12.5/100)/Direct (3/7.5); wire `info` exact ten-field summary (used=12.5 capacity=100 input=3 output=7.5 — the two-event usage split); no transcripts/raw ids representable |
| 19 | `legacy-rich-history-diagnostics` | select `…-diag`; raw rich read | pane ≥5 rows with step/tool error/wait/outcome/diagnostic kinds; explain seam (decimal `eventSeq` + canonical conversation) on APPROVED rows only; raw rich relay: eventSeq on tool error only, no `leg-*` raw ids, no transcript markers, DOM clean |
| 20 | `legacy-no-auto-explanation` | after history load, bounded capture | ZERO sent `m4.*` frame type tags (capture records types only, never bodies); explain section hidden without an explicit request |
| 21 | `legacy-badge-ladder-same-head` | in-phase live ladder fixture (M4-U2 STAGGERED: stale2 contact post-51 → stale at post+9s; hung2 progress post-281 → possibly hung at post+19s, stale-wins takeover post+50s); M4-U3: search needle set FIRST with a fail-closed generation check (U3-r1 forgot it and crashed the case on a hidden clear button); each row clicked ONCE under its needle, MANDATORY resolved-pane baseline Badge=`none`, then ONLY the Badge row polled; search cleared + SAME positive selection identity after each observation | head unchanged across the ladder; LIVE stale transition and LIVE possibly-hung transition via server timer patches at an unchanged head (baseline→changed per fixture — never a final-state sample); raw `info.badge` cross-check diagnostic (not a gate) |
| 22 | `legacy-rolling-expiry-same-head` | in-phase roll2 fixture (born post-580); filter 600 | visible before expiry; EXPIRES via an ordinary Remove patch; head unchanged; no new ingest, no reset |
| 23 | `legacy-frozen-clock-projection` | §4 (isolated config + restart) | EXACT {ROOT_FROZEN, SESSION_FROZEN} membership + explicit exclusion probes (upper bound birth <= frozenNow excludes the future-born relative fixtures BY DESIGN); identical second read (no drift); frozen badge pin = ACTUAL `""` with fresh-clock `stale` contrast (the wire always carries the badge key); head unchanged; relay gap fails closed |
| 24 | `legacy-revoke-purge-focus` | search + focus a row; scoped `DELETE` of ana's grants; best-effort wake-up fill (short 4s timeout — the purge may land first and hide the strip, in which case the wake-up is moot); **M4-U3: the post-purge broader-search proof moves to the RAW protocol client** — the product HIDES the whole M4 strip once the purge lands (`onM2Purged` → `progressive=false` → `m4Strip` hidden: no rendered window, nothing to filter), so the DOM search input is NOT actionable post-purge (U3-r2 proved it: the M4-U2 DOM re-probe fill timed out on the hidden input and crashed the case) | FULL scope purges (rows empty, selection/pins cleared); FILTER SET survives view-private; a FRESH raw broader-probe read post-revocation returns EMPTY (server-side enforcement — non-vacuous: the probe would match many fixture rows if ana were still authorized); accessible focus never a detached row; post-purge leak scan BROADENED: ANY `canvas:` id (incl. the fillers), session ids, transcript receipt markers, RunInfo label payload keys (`"workspace":`/`"badge":`) — all absent |

## 6. Safety envelope (enforced in code)

- Origin validated to EXACTLY the run-owned `http://127.0.0.1:<ephemeral>`
  (port 1024..65535, cross-checked against `server.port`); endpoints built
  ONLY from it; no env endpoint is ever read.
- `postIngest` (imported, never reimplemented): `redirect:"manual"` (3xx
  throws), 204-truly-empty enforced on every 204, 15 s per-request bound; the
  token flows ONLY as an `Authorization` header — never argv/file/recorded.
- PgHarness: READ-ONLY verification via safe predicates (counts/booleans over
  canonical JSON — never raw JSON in evidence) plus the ONE scoped
  `DELETE FROM membership_grants … actor_id='ana'` (disposable fixture,
  synthetic actors; the case's final phase).
- Page capture init script: bounded (800 received frame texts / 200 sent
  m4.* TYPE TAGS ONLY — bodies never recorded); no cookies/headers/secrets.
- Every wait is deadline-bounded over OBSERVABLE state (SQL, DOM attributes,
  GL hit metadata, statuses); no sleeps, no time-only positives; a non-
  converging condition records FAILED (fail-closed; every id always executed).
- No raw frame/trace/log capture beyond the bounded synthetic-traffic wire
  buffer; recorded details carry bounded ids/counts/statuses only.
- The frozen phase's second-read bound is poll-based; the assertion is the
  SECOND read's exact content, never elapsed time.

## 7. Known risks / unrun (honest accounting — static-only slot)

1. **Execution status**: the ORIGINAL L1 revision ran once (18/24 — six
   genuine failures, all fixed by the U1/U2 harness/fixture corrections);
   the U1/U2 revisions were STATIC-ONLY. The M4-U3 slot ran the promoted
   revision via the gate wrapper (U3-r1..U3-r5, bounded, unique slugs, every
   failure preserved): **U3-r5 PASSED — rc=0, junit 24/24, 0 failures,
   evidence `target/verification/m4-gate-U3-r5` / run
   `e2e-20261224T034718Z-seed21627-legacy`.** r1..r4 failures (keyboard
   stale-focus + fold, badge-ladder hidden-clear crash, post-purge DOM
   re-probe crash) were all fixed in-harness; no product defect was found in
   the owned-path scope. Any further fix must preserve every assertion.
2. **Bridge projection assumptions** (fail loudly, never silently): ingested
   `outcome` state / `activity` / `usage` fields project onto `RunInfo`
   (`info.state/activity/badge/used/capacity/input/output`); the archived root
   hides via `conversations.hidden` OR `node_flat.chain_hidden`; the TIME
   predicate resolves through the owning root birth; rich-history `eventSeq`
   relay rides approved kinds only (server/m4-reads.md §3).
3. **Badge thresholds** are the frozen core constants (`RunInfo.StaleSeconds`
   60 / STALL 300). The M4-U2 STAGGERED ladder windows (post+9s stale, post+19s
   possibly-hung, stale-wins takeover post+50s) have ~6-8 s headroom inside
   15 s bounded waits; the mandatory per-fixture baseline Badge=`none` is
   sampled once (a late baseline fails closed with its diagnostic, never
   silently passes).
4. **Frozen-clock relay** (§3.2): `ServerProcess.restartWithExtraEnv` EXISTS
   in `server.mjs` (landed after the L1 slot; the first live run reached the
   membership assertions, not the relay gap). The fail-closed gap record
   remains as a guard.
5. **Revocation propagation** (§5 id 24): a pure grant DELETE may not wake the
   head-based poller; the phase types the broader probe as a BEST-EFFORT wake-up
   (short 4s timeout — the purge may land first and hide the strip, making the
   wake-up moot; the `rows → 0` purge wait is the real gate). The NON-VACUOUS
   post-purge proof is SERVER-SIDE (M4-U3): a fresh raw broader-probe read must
   return EMPTY (the product hides the M4 strip post-purge — `onM2Purged` →
   `progressive=false` — so the DOM search is not actionable post-purge; U3-r2
   proved the old DOM re-probe crashed on the hidden input). U3-r5 confirmed
   `fresh broader read rows=0`.
6. **Off-window search** is proven at the protocol level with a tiny row
   budget (2/2) plus the mounted DOM — and (M4-U2) the hit must sit strictly
   OUTSIDE the tiny window's ENTIRE bounded snapshot (geometry AND overscan;
   the 50-root filler batch guarantees the distance), so the control proves
   forest search reaches beyond ALL retained bands, not merely beyond the
   budget. Seed-era rows are never asserted.
7. **Marquee** expects the first two drawn root cards; the expected set is
   computed from the live `__dfHits` rects (never hardcoded).
8. **Mobile tap** requires `hasTouch` (set in the phase's own context); the
   multi-select MODE toggle is the touch-membership path per m4-controls §3.
9. **Determinism**: all stable clocks/ids are fixed constants; the only
   run-varying values are the relative timer clocks (bounded-threshold based)
   and the ephemeral `producerToken` (never recorded). Seed jitter is unused.
10. **`aria-expanded` on leaf rows** is always "false" (Laminar 17 limitation,
    m4-controls §6.6) — the fold assertions only read it on the foldable root.

## 8. Ownership / touched paths

- NEW (M4-L1 worker): `e2e/harness/legacy.mjs`, `e2e/m4-legacy.md`.
- M4-U3 slot: promoted the U2 draft to `e2e/harness/legacy.mjs`; owned for
  M4 legacy control fixes only if the slot's runs expose product gaps:
  `browser/src/main/scala/darkforest/browser/` + `browser/web/style.css`.
- READ-ONLY imports (no modification): `e2e/harness/{browser,m2,pg,report,
  server,wsclient,png,ingest}.mjs` conventions and exports.
- NOT touched: `e2e/coverage.json`, `e2e/harness/main.mjs`, `e2e/harness/
  server.mjs`, `e2e/run`, any case/fixture/inventory, the Python dashboard,
  Canvas services, shared infrastructure, `build.sbt`, git state. No
  staging/commits/push/cleanup. No delegating.