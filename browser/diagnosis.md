# browser/diagnosis.md — disabled `[data-action="refresh-selection"]` in D's claim-lifetime (B, read-only investigation)

Scope: browser-side only. No sbt/PG/verify/dev/reload/tests/wrappers/lock-probes run.
Static trace of `browser/src/main/scala/darkforest/browser/{ForestApp,Model,Main,UiState}.scala`,
`core/src/main/scala/screen/{Screen,Claims}.scala`, cross-checked against D's
`e2e/harness/{main,browser}.mjs` (read-only) and the server generation/receipt semantics.

## 1. Bottom line

**No client bug was found that disables `refresh-selection` while a selection exists.**
The enablement, restore, reconnect and receipt-settle logic is correct as written.
A disabled `refresh-selection` is *only* ever `selection.isEmpty == true`, and selection
is **never cleared** by patches, reconnects, or `sendWatch`. The realistic causes of the
observed disable are (in order of likelihood):

1. **A freshly opened page clicked before `selectNode`** — a new tab has no selection by
   design (sessionStorage is per-tab; a *closed* tab never ran the HMR dispose-save, so
   nothing is persisted for a replacement tab). D's comment at `main.mjs:430-432` states
   exactly this, and D's harness does `selectNode` on every fresh page — so this is a
   harness-ordering risk, not a client bug.
2. **A remount whose dispose-save was lost** — `UiState.save` swallows every write
   failure (`catch case _: Throwable => ()`). If the sessionStorage write fails, the
   remounted tab silently restores no selection. (Latent; low risk in headless Chromium.)
3. **Harness timing** — a refresh click racing a remount/reconnect window.

## 2. Enablement contract (exact, from ForestApp.scala)

- `refresh-selection`: `disabled <-- model.signal.map(_.selection.isEmpty)` → enabled
  **iff `selection` is non-empty**. Nothing else (no node-existence, no rev) gates it.
- `claim` / `release`: additionally require `selection.flatMap(_.conversationId).nonEmpty`
  **and** `canClaim` (grants contain `"Claim"` from Welcome).
- The button is rendered by the `Claim` inspector pane; `workspace-v1` declares
  `Summary/History/Claim/Release` (`core/.../Claims.scala:32-36`), so it exists once
  Welcome sets `layoutVersion`. It is built via `cachedControl` (stable element) and the
  binding is reactive — caching does not freeze it.

## 3. Selection lifecycle (traced)

- **Set by** exactly two paths:
  - explicit row click → `Model.select` → pins the row's current claim revision;
  - HMR remount restore → `Main.mount` reads `UiState` → `ForestApp.setSavedSelection` →
    `restoreOnce` → `Model.restoreSelection` applies the **saved pin exactly**
    (`savedRev.orElse(current)`; the fallback fires only when no pin was saved, which
    cannot happen for an authorized row — every authorized row carries a claim badge,
    `ForestReads.scala:132`). **No silent revision recapture.**
- **Never cleared by** any frame (Welcome/Refuse/Opened/Chunk/Ready/Patch/Result/Receipt/
  ReceiptMissing/History/Reset), by `sendWatch`/`Model.requestSubscription` (it clears
  `nodes`/`queuedPatches`/`notice` but **not** `selection`), by reconnect, or by patches.
- Therefore: once a tab has a selection, the button stays enabled for that tab's lifetime
  (until a remount). `restoreOnce` retries on every frame until the saved node is present,
  then fires exactly once (`restored` flag).

## 4. New Ana page vs existing tab (root-cause analysis)

- Selection is **not shared across tabs**. `UiState` uses **sessionStorage** (per-tab).
  A fresh `context.newPage()` starts empty → `selection.isEmpty` → refresh disabled until
  an explicit `selectNode`. This is correct per-tab isolation, **not** a bug.
- A **closed** tab does not run the HMR `dispose` save (page teardown ≠ module dispose),
  so a replacement tab cannot inherit its selection — again by design.
- An **existing** tab keeps its selection in memory across `server.restart()` + reconnect:
  reconnect → `sendWatch` clears `nodes` (baseline rebuilds from the fresh snapshot) but
  `selection` survives → button stays enabled. No re-select is needed after a restart.
- D's harness already `selectNode`s every fresh page before clicking (main.mjs lines
  246, 255, 411, 432, 443, 492, 498, 565). Every refresh click I inspected is preceded
  by a `selectNode` on that same page.

## 5. Reconnect / remount correctness (verified)

- **Reconnect (same mount):** selection persists in memory; `sendWatch` rebuilds the
  baseline; `restoreOnce` is a no-op (`restored` already true). Button stays enabled.
- **Remount (HMR / `remountViaShim`):** dispose saves selection+pin+pending ids; mount
  restores pending and arms `savedSelection`; the first frames re-populate `nodes` and
  `restoreOnce` restores the pin exactly. Verified the Welcome-frame ordering is safe:
  `sendWatch` clears `nodes` *before* `restoreOnce`, so restore simply retries until the
  `Opened` snapshot arrives.
- **Generation can't strand a fresh subscription:** the client requests gen `1` (then
  increments); `Model.isCurrent` accepts `serverGen >= requestedGen` with a matching
  subId, so Opened/Chunk/Ready are never rejected for a fresh watch. (A rejected `Ready`
  would have stranded `nodes` — it does not happen.)

## 6. Stale-owner receipt convergence after remount (verified — expected 12/ben)

Path: `remountViaShim` disposes (saves the release command + pin 10), remounts, reconnects,
`onOpen` issues `lookupReceipt` for the outstanding id, the historical receipt
(`released`, rev 11) is consumed by `Model.settle`. The no-regression guard is
`newer = maxClaimRev[conv] > observed.claimRev`. **All orderings converge on 12/ben:**

- Receipt **before** Ben's reclaim patch: `maxClaimRev`=11 → not newer → badge briefly
  shows the faithful `free/11`; Ben's claim patch (11→12) then arrives → **12/ben**.
- Receipt **after** Ben's patch: `maxClaimRev`=12 → newer → **no badge write** → stays
  **12/ben**.
- Receipt **before baseline**: `target=None` → no badge write; the baseline snapshot
  carries server truth → converges via patch.

A historical receipt can never overwrite a newer owner/revision. The `released` outcome
also sets the notice (`/released/i`), which D's `waitUntil` consumes. **Correct.**

## 7. Latent client risks (ranked; none is the current cause)

1. **`UiState.save` swallows failures** (`catch case _: Throwable => ()`). A failed
   sessionStorage write silently loses selection+pending on the next remount → refresh
   disabled and the receipt never looked up. *Suggested:* make the failure observable
   (console warn + a `window.__dfUiStateSaveFailed` flag) instead of silent.
2. **`restoreOnce` gives up when `baselineComplete && saved node absent`.** Latent if the
   saved node ever falls outside the bounded window (`limit=50`). M1 has 3 conversations,
   so it cannot bite today; it becomes real if the window grows. *Suggested:* distinguish
   "node gone" from "not yet in window" before latching `restored=true`.
3. **`refresh-selection` enablement ignores node existence.** A selection restored to a
   since-removed node still enables the button, but `refreshSelection` is then a no-op
   (`state.nodes.get(sel.nodeId)` → None). Minor UX inconsistency; not D's failure.

## 8. Concrete harness requests for D

1. **Before any `refresh`/`release`/`claim` click on a freshly opened page, assert
   `selectNode` completed** (wait for `data-selected="true"`). Do not assume a fresh tab
   inherits selection from a sibling or a closed tab — sessionStorage is per-tab by design.
2. **For "existing tab survives restart":** selection persists across `server.restart()`
   (verified §5) — no re-select needed — but assert enablement explicitly via
   `isActionDisabled` rather than assuming, so a real regression can't hide.
3. **Stale-owner remount case:** the settle is via `lookupReceipt` after reconnect; keep
   the badge→`12/ben` + notice `/released/i` assertion (verified correct across all
   orderings, §6). If it ever regresses, it is a server/receipt issue, not the client
   no-regression guard.
4. **To remove ambiguity for this whole class of issue**, consider asserting the selection
   state directly (see §9) instead of inferring it from button enablement.

## 9. Proposed client hardening (READY for source change — needs authorization between runs)

None is required to explain the current symptom (§1). Offered to make this class of
failure self-diagnosing for D:

- **A. Selection observability:** publish the live selection on the connection element,
  e.g. `data-selection-node` / `data-selection-rev` (additive; D's §7 selectors and
  frozen DOM untouched), so the harness can assert "selection exists with pin N" without
  inferring from the button.
- **B. Observable save failure:** `UiState.save` reports failure (console warn +
  `window.__dfUiStateSaveFailed = true`) instead of silently swallowing it (§7.1).
- **C. Window-aware restore latch:** `restoreOnce` only latches `restored=true` on
  "baseline complete AND node absent" when the node is genuinely outside the window (§7.2).

All three are browser-only (`ForestApp.scala`, `UiState.scala`), additive, and preserve
focus, D's selectors, and the exact-pin semantics. I will not touch Scala/JS during the
active run; on authorization between runs I can prepare any subset immediately.