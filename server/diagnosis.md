# `server/diagnosis.md` — stale-owner receipt convergence (server-side trace)

**Run:** `target/verification/e2e-20261223T000428Z-seed21627-stale-owner` (started 01:04:28 CET;
`case-execution` timeout ≈ 01:05 CET — the fresh diagnostic the coordinator referenced).
**Author:** executor C (server owner). **Scope:** server-side only; sanitized synthetic
observations only (no logs / headers / env / keys). **Constraint honored:** no sbt, DB/PG, tests,
scripts, lock probes, or input edits while D runs. **No server code was changed.**

## Verdict

The server is **correct on every traced axis**: historical-receipt storage/replay, auth across
remount, live ownership (Ben rev 12), snapshot, `lookupReceipt`, and `Ready`. The stale-owner case
failed **only** its consumption-proof assertion (`notice ~/released/i`). The **badge/owner
invariant holds** — the badge converged to `12/ben` and never regressed to the historical `free/11`.

The failure is **client/harness timing**: the delayed release's queued **result frame** settled
(and cleared) the pending command *before* the HMR remount's `dispose` persisted UiState. The
post-remount client therefore had **no outstanding command**, issued **no `lookupReceipt`**, and the
server was never asked to replay the `released rev 11` receipt — so `settle` never ran on the live
state and the notice stayed empty.

## Evidence (sanitized)

From `cases/stale-owner/observations.json` + `junit.xml`:

| observation | status | key detail |
|---|---|---|
| `stale-pinned-revision` | PASS | tab1 pinned rev 8 (Ana owns); badge at 10 |
| `stale-release-rejected` | PASS | stale release at pinned 8 → conflict; row stays `["ana","10"]` |
| `stale-historical-receipt-faithful` | PASS | rev-8 **Claimed** receipt replayed with `owner:"ana"` — **executor C receipt fix validated** (historical rev 8 < live 10) |
| `stale-delayed-receipt-setup` | PASS | tab1 release held in the test-only trigger |
| `case-execution` | **FAIL** | `waitUntil timed out` |

Timeout diagnostics (sanitized): `badge={rev:"12",owner:"ben"}`, `notice:""`,
`connection:"connected"`, `mountCount:2`,
`uiState={version:2, selection:{nodeId:conv-oak-target, observedRev:"10"}, pending:[]}`.

The three required observations (`stale-owner-receipt-consumed-by-ui`, `stale-badge-no-regression`,
`stale-unrelated-telemetry-inert`) were never recorded — the case aborted at the `waitUntil`.

## Server-side trace — all correct

1. **Historical-receipt storage.** `WsSession.submitCommand` → `deps.store.submit` records the
   receipt in the same single transaction as the ownership change. The delayed release committed
   (Ben could only reclaim `11→12` after it freed the conversation at rev 11), so the
   `released rev 11` receipt is durably stored.
2. **`lookupReceipt` replay.** `WsSession.handleReceiptLookup` → `store.receipt(actor, commandId)`
   (actor-scoped) → `receiptFrame` / `ReceiptMissing`. **Proven working** by the rev-8 Claimed
   replay (`owner:"ana"`).
3. **Receipt owner derivation.** `WsSession.receiptFrame`: `Claimed`/`Unchanged` ⇒ issuing actor;
   `Released` ⇒ `null` (correct — a release removes the owner).
4. **Auth across remount.** The remounted session authenticated via the surviving cookie
   (`connection:"connected"`).
5. **Live ownership + snapshot.** `WsSession.startSnapshot` → `Opened/Chunk/Ready` reflects the
   live row (Ben, rev 12); the badge converged to `12/ben`.
6. **`Ready`.** Emitted as the final snapshot part; the browser `Ready` handler does not clear the
   notice.

## Root cause (client/harness timing — not server)

`UiState.save` is called from **exactly one** site (`ForestApp.dispose`; verified). The diagnostics
read `sessionStorage` at timeout, so `uiState.pending:[]` is the state **at dispose**. Two
orderings, only one matches:

* **Remount-first** (`dispose` before the result frame): pending would still hold the release `C`,
  so `dispose` would save `pending:[C]`. **Contradicts** the observed `pending:[]`.
* **Result-frame-first** (queued result frame processed before `dispose`): its `settle` clears `C`
  (and sets a notice on the *pre-remount* state), so `dispose` saves `pending:[]`. **Matches.**

⇒ The queued result frame was processed **before** `dispose`. Consequences:

* `dispose` persisted an empty pending; `mount` restored none; `ProtocolClient.onOpen` sent `hello`
  but **no `lookupReceipt`** (no outstanding ids).
* The fresh connection still sent `watch`, so the server delivered welcome + snapshot → badge
  `12/ben` (invariant holds).
* With no `lookupReceipt`, the `released rev 11` receipt was never replayed; `settle` never ran on
  the live state; `notice` stayed `""`. The notice is also **not** `"…was not recorded…"`, which
  rules out `ReceiptMissing`.
* `waitUntil` required `notice ~/released/i` → never satisfied → timeout.

This is exactly the ordering D's §5 "honest limit" documents: *"a pending command can only be
settled by its result before any reconnect lookup can fire."* The run confirms it — the result path
consumed the release, leaving the reconnect-lookup path (§5a's target) nothing to settle.

## Why this is not a server defect

The server delivered the result on the original connection, stored the receipt, authenticated the
remount, and served the correct snapshot. The reconnect `lookupReceipt` was **never requested**
because the client had no outstanding command at open. No server change can cause a `lookupReceipt`
the client never sends.

## Requests (for relay to B / D)

**D (harness — `e2e/`):**
1. The remount-vs-result-frame ordering is not deterministic; this run shows the result frame
   cleared the pending before `dispose`. To actually exercise the §5(a) reconnect-lookup consumption
   path, ensure `dispose` captures the pending **before** the result frame is processed — e.g. keep
   the renderer blocked until the remount task has run, or hold/defer the result frame until after
   remount — or assert consumption via a signal that survives remount.
2. The badge/owner invariant (`12/ben`, no regression to `free/11`) holds regardless;
   `stale-badge-no-regression` and `stale-unrelated-telemetry-inert` can be evaluated independently
   of the consumption notice if the ordering cannot be guaranteed.

**B (browser — `browser/`):**
1. Decide the intended behavior when a result frame consumes a pending command **before** an HMR
   remount: the settlement + notice live on the discarded pre-remount state, and the post-remount
   state (`notice=None`, no pending) will not re-issue `lookupReceipt`. If a consumed command's
   notice should survive remount, `UiState` would need to persist settled outcomes/notices (it
   currently persists only pending ids + selection).
2. No server-side change is required or will help.

## Server status

**No server correction warranted; no server code was modified.** READY-to-edit is **not**
triggered. Standing by: if the coordinator routes a server-side change after B/D review, I'll
prepare the precise diagnosis and edit for authorization between runs.