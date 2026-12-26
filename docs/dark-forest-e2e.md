# DarkForest automated end-to-end test runbook

**Proposed release checks for the [rewrite](dark-forest-rewrite.md).** The commands below specify the test tooling to build in the DarkForest repository. They do not exist yet. Use synthetic data, a disposable PostgreSQL instance and a fake Canvas service. The normal suite must refuse production URLs and credentials. **Evidence limit ([M5-CANVAS-OWNER-20261224-0901], 2026-12-24, targeted edit):** fake Canvas stub evidence covers the Dark Forest side only — it does NOT satisfy the Canvas-side ownership enforcement evidence, which is REQUIRED (CLOSED decision, not waived) but **BLOCKED** pending isolated genuine Agent Canvas source + sanctioned user mapping + cross-product direct-path integration and two-user direct write/view/denial/revocation/session/race/retry evidence (dedicated N workstream; mock tests do not satisfy).

## Entry points

| Proposed command | When to run | Expected output |
|---|---|---|
| `./verify laws` | Every change to core, wire, policies or storage | JVM and JS tests, Stainless report, named Discipline results for both stores, seeds, real lock overlap and negative controls |
| `./verify e2e` | Every pull request | Optimized browser build against the Scala server, all functional cases below, JUnit and Playwright traces on failure |
| `./verify e2e --case claim-race --seed 21627` | Reproduce an individual failure | One isolated run with the recorded fixture and deterministic synchronization points |
| `./verify reload` | Development tooling changes and before release | Browser HMR, JVM HotSwap and automatic restart evidence from a temporary source copy |
| `./verify scale` | Query, protocol or rendering changes and before release | Latency, throughput, queue depth, query plans, memory and browser frame timings |
| `./verify migration` | Before any migration or release | Repeatable import, old/new comparison and recovery rehearsal |
| `./verify release` | Release candidate | All five suites above, a coverage inventory and a single exit status |
| `./verify smoke --target abacus` | Separately authorized deployment only | Read-only checks on the approved private route using a synthetic workspace |

## Harness lifecycle

1. **Prepare.** Pin the JDK, sbt, Node, Chromium, PostgreSQL and verifier versions. Install locked dependencies and the matching Playwright browser. Allocate an isolated Compose project and random loopback ports per run. Fail on missing prerequisites. Record the commit, seed, versions and fixture size.
2. **Boot.** Migrate an empty database. Seed two workers, one read-only teammate and an unrelated workspace. Freeze the application clock for deterministic time boundaries. Start the fake identity provider, Canvas stub and production-shaped app. Wait for readiness, a WebSocket handshake and the first completed window. Use bounded waits for observable events.
3. **Drive.** Use Playwright [isolated browser contexts](https://playwright.dev/docs/browser-contexts) for different people and a second tab for same-owner races. Use the actual mounted page, sockets, worker and ingest endpoint. Feed synthetic observer batches. Keep fault injection in the test harness. A gateway can delay messages, drop acknowledgements and break connections. Synchronize overlapping writes with barriers and database lock evidence.
4. **Observe.** Compare the visible WebGL output and accessible tree with a known fixture, independent SQL reads, recorded fake Canvas calls and protocol metadata. Use fixed viewports, fonts, pixel ratio and motion settings for image comparisons. Verify WebGL2 is active for renderer tests. Run fallback tests separately.
5. **Finish.** Save fresh reports under `target/verification/<run-id>/`. Redact session headers, secrets and event bodies. Retain sanitized traces, screenshot differences and synthetic inputs for failures. Always dispose contexts and stop only the isolated project. Remove only volumes created by this run. Fail on a skipped required case, a missing backend, a timeout or inconsistent evidence. Retries are diagnostic and cannot turn the first failure into a pass.

## Functional cases

| Case | Arrange and act | Required observation |
|---|---|---|
| `claim-race` | Both workers select the same free conversation at revision 7. Hold Ana’s update open. Let Ben submit, verify he is blocked, then commit Ana. Repeat with rollback. | One owner at 8, one acquisition audit and one ownership change. Ben sees a conflict and can still read history. With rollback Ben wins. No unrelated conversation changes. |
| `claim-lifetime` | Close the owner’s tabs, advance time and restart the app. Try a foreign release and a non-owner management action. Reopen, explicitly release, then have the other worker claim. | The original claim persists until release. Both forbidden actions leave the database and Canvas untouched. The new owner appears in both browsers. |
| `stale-owner` | Release and reclaim as Ana while an old tab holds revision 8. Submit the old release. Deliver a delayed receipt and unrelated telemetry. | Stale release fails, latest owner and revision remain intact, and no receipt regresses the badge. |
| `plant` | Two workers plant at once. Repeat one command ID, then reuse it with different input. Simulate observer-first, response-first, timeout and worker crash after remote success. | Two distinct conversations. One UUID per logical creation. Input mismatch rejected. The first visible confirmed creation is exclusively claimed by its original requesting actor at revision 1 (auto-claim; [M5-DEMO-CREATOR-20261224-0859] decision 2, retained by [M5-CANVAS-OWNER-20261224-0901]; targeted edit superseding the earlier unclaimed-creation acceptance). Pending items cannot be claimed. Unknown outcomes reconcile by UUID or remain visibly uncertain. |
| `window` | Scroll down and back up across several windows. Insert a new root, change branch severity, fold a tree and remove an anchor. | Stable IDs, correct order and clipped edges, no duplicates or blank seams. Retained anchor drift ≤2 CSS pixels after settling. Selection and inspector survive eviction. |
| `zoom` | Pinch or wheel through overview, compact and full views, then reverse direction with late responses. Test keyboard zoom, reduced motion and context restoration. | Pointer stays anchored, superseded chunks never replace current data, aggregate bands expand accurately, and hit testing selects the expected ID. |
| `stream-recovery` | Commit between snapshot read and delivery. Delay notification, omit a chunk, inject a bad base, exhaust journal coverage, lose a command acknowledgement and reconnect. | Final view equals a clean authorized read. No full forest download, missing mutation or duplicate effect. A command settles even after its card leaves the view. |
| `access` | Try a foreign origin, spoofed actor, unauthorized workspace/profile, direct history access, observer credentials on the socket and live grant revocation. | No unauthorized effects or leaked labels, counts, edges, receipts or history. Revoked clients lose cached data. Queued work is rechecked. |
| `legacy` | Replay duplicate, late-enriched, conflicting, cyclic and out-of-order input. Test archive/deletion, timers without ingest, tool histories, search, folds, touch, keyboard and themes. | Expected atomic batch failures, preserved clocks, hidden histories stay hidden, and matching frozen-clock projections. No automatic external explanations. |

Use the existing [replay tests](../tests/web/test_replay.py), [selection tests](../tests/ui/test_selection.cjs), [Plant fixtures](../tests/ui/test_plant_tree.cjs) and dCFO scrolling cases (`metazbot/server/src/test/scala/InvoiceScrollSpec.scala`) as behavior references. In the new suite, app, transport and PostgreSQL stay in the loop.

## M6 UI-parity evidence (pre-cutover)

**Historical (r16 synthetic round — superseded by the FINAL VERDICT below).** **[M6-PARITY-20261225]** (2026-12-25, at USER request) added the
pre-cutover UI parity requirement (milestone 6 of the
[rewrite](dark-forest-rewrite.md#6-delivery-order)). At M6 closure
(coordinator decision 2026-12-25 12:30:10 UTC) M6 was **ACCEPTED for the
tested synthetic visual & interaction prerequisite, with recorded
differences and limits**; the connection gate
[M6-CONNECTION-GATE-20261225-1141] is satisfied. **Not** a pixel match,
GPU SLA, live integration or deployment approval — full ledger, evidence
disposition and limits: [milestones/m6.md](milestones/m6.md). The
reference is the original Python dashboard (`darkforest/web/static/`) served
from frozen synthetic fixtures; the candidate is the new stack build. Both
are captured under the matched protocol below. Requirements, the evidence
matrix (full-height branching WebGL, shell/toolbar/filters/Plant/inspector/
history/six themes/mobile/keyboard/touch/selection/zoom, accessibility,
performance, previous regressions, mock demo, creator auto-claim) and owner
paths: [milestones/m6.md](milestones/m6.md).

**Historical — REOPENED — [M6-REOPEN-REAL-20261225] (2026-12-25): M6 was
REOPENED / OPEN as REAL (superseded by the FINAL VERDICT below); the
12:30:10 UTC acceptance stated above was SUPERSEDED — the r16 evidence was
historical synthetic-only, NO acceptance. New explicit USER
directive: the actual isolated r16 Scala preview on synthetic 63-node
ingest + stock demo revealed coarse Not reported/Finished mismatch, UUID
title despite assignment, year 58953, reversed horizontal trackpad,
unwanted level changes. The REAL round requires real run-owned Scala+
PgStore (synthetic real producer + WS; fake external Canvas only),
reference Python, fresh pairs desktop/mobile/selected/history/zoom,
assertions on data/geometry/time/activity/claims/reconnect/negative
gates, and prior regression incl shared tests/laws as applicable;
assignments: [milestones/m6.md](milestones/m6.md) (D REAL-1). The
gate/capture records below are the historical r16 round — preserved, not
current acceptance.**

**FINAL VERDICT ([M6-REAL-FINAL-20261226], coordinator verdict 2026-12-26
03:25:22 UTC):** M6 ACCEPTED for the tested REAL isolated visual &
interaction prerequisite [M6-REOPEN-REAL-20261225], including fail-closed
[M6-CONNECTION-GATE-20261225-1141], with recorded differences and limits.
REAL = original Python reducer/UI vs real Scala server PgStore/WS/browser,
synthetic producer + stock + actual isolated claim; fake external Canvas
only. NOT pixel perfection / GPU or physical Mac hardware certification /
live integration / deployment authority. M5 BLOCKED / NOT ACCEPTED; no
M7/release/cutover. **Current verdict + five REAL issue dispositions +
fresh guarded evidence:** [milestones/m6.md](milestones/m6.md) § REAL FINAL
verdict — guarded invocations `tools/engine/m4-gate.sh` / `m4-slot.sh` (no
manual locks), fresh `target/verification/…-20261226T…` evidence paths
listed there. **Actual runnable command:**
`bash tools/engine/m4-gate.sh NEW-SLUG e2e --case m6-real --seed 21627`
(exclusive foreground, fresh slug, no manual locks or outer timeout,
private checkout TMPDIR, `umask 077`, Node 24.22.3) — current canonical
e2e **v6 231/231 in 13 cases**; harness details:
[../e2e/m6/README.md](../e2e/m6/README.md). **The r16 run list below is
HISTORICAL — NOT current.**

- **Gate runs (as recorded at closure — Node 24.22.3, `NODE_HOME=$HOME/.nvm/versions/node/v24.22.3`;
  exclusive serialized coordinator slot via `tools/engine/m4-slot.sh` /
  `m4-gate.sh`; fresh unique slugs; foreground, one job; M4 gate-helper
  convention: exactly one invocation, no extra args outside the allowed
  gate form, no outer timeout/flock — the helper owns pre/post pin, locks
  and traps):**
  1. `m4-gate-M6-plant-r2` — plant slice **26/26** (`e2e --case plant
     --seed 21627`; 11:29:22–11:31:29 UTC)
  2. `m4-gate-M6-e2e-r2` — full functional suite **221/221 case-scoped**,
     coverage.json v5 ok true no problems (11:31:49–11:43:31)
  3. `m4-gate-M6-reload-r1` — reload c1–10 **10/10** (11:49:46–11:52:51)
  4. `m4-gate-M6-scale-r1` — scale **79/79** acceptance=true (11:53:36–12:17:13)
  5. `bash tools/engine/m4-slot.sh M6-modules-r1 --pg coreJVM/test coreJS/test
     wireJVM/test wireJS/test memory/test postgres/test laws/test
     verification/test server/test` — guarded 9 test-bearing modules,
     **111 reports / 1897 tests** (12:20:07–12:28:10). **Not** a full
     `./verify laws`: Stainless + mutation not rerun/counted; no
     migration/release/smoke authorized.
  Gates 1–4 via `bash tools/engine/m4-gate.sh <FRESH-slug> {e2e|scale|
  reload}` (plant slice: `e2e --case plant --seed 21627`); gate 5 via
  `bash tools/engine/m4-slot.sh <slug> --pg …`. **No manual locks** — the
  helpers own pre/post pin, locks and traps. **There is no dedicated
  parity verb — do not cite `./verify parity`.** Parity evidence is the
  paired/motion/matrix capture runs under their fresh
  `target/verification/m6-…` slugs (e.g. `m6-pairs-r16-*`,
  `m6-ui-independent-r16`, `m6-motion-r16`, `m6-matrix-r16`,
  `m6-connection-r16-*`).
- **Actual paired verification (as run — [M6 harness](../e2e/m6/README.md);
  real optimized bundle prerequisite; sequential, fail-fast, fresh dirs):**

  ```bash
  set -eu
  export NODE_HOME=$HOME/.nvm/versions/node/v24.22.3   # Node 24.22.3 (nvm PATH)
  export PATH="$NODE_HOME/bin:$PATH"
  umask 077
  TMPDIR=$(mktemp -d "$PWD/target/verification/m6-private-XXXXXX") || exit 1  # fresh private checkout-local
  export TMPDIR
  pair="target/verification/m6-selected-$(date -u +%Y%m%dT%H%M%SZ)"
  node --test --test-concurrency=1 e2e/m6/test-*.cjs
  node e2e/m6/compare.mjs --seed 20261224 --out "$pair"
  node e2e/m6/proofs.mjs "$pair"
  node e2e/m6/compare.mjs --seed 20261224 --scenario default
  node e2e/m6/motion.mjs --seed 20261224
  node e2e/m6/matrix.mjs --seed 20261224
  ```

  Direct injected `--fault` negatives run **separately** and MUST exit 1
  with diagnostics and no success — **zero exit there is a false green**.
- **Closed failure rule:** any rc≠0, failed/skipped/missing case, or unmet
  required-ID/coverage gate ends the run as FAILED — evidence is preserved
  under the run's fresh slug, assigned owners fix, and the rerun uses a
  **NEW fresh slug** (e2e r1 191/221 NOT ACCEPTED → r2 221/221). Retries
  are diagnostic and cannot turn a first failure into a pass; skipped ≠
  passed; **no thresholds are weakened**.
- **Matched conditions per pair:** same frozen clock, same synthetic data
  fixture, same fonts, viewport size, device pixel ratio, theme, zoom level,
  selection state and settled (post-interaction, no in-flight animation or
  patch) state. Tool versions pinned per the harness lifecycle; frame-budget
  rows use a fixed hardware-accelerated browser (software rendering verifies
  behavior only — the M4 limit is carried: SwiftShader is NOT GPU proof).
- **Fresh real screenshots only, synthetic only.** Captures are produced by
  the run itself — never copied from `docs/images/` (including the theme
  gallery) or reused from older runs or across cases. Every comparison ships
  a labeled reference/new pair, a diff image and pixel/structural measures,
  stored under a fresh unique `target/verification/m6-…` run directory.
  Failures are retained; a retry is diagnostic and cannot turn a first
  failure into a pass.
- **Carried limits (M5, unchanged):** the isolated per-tab demo picker is
  NOT authentication; fake-Canvas evidence covers the Dark Forest side only;
  Canvas-side ownership enforcement evidence remains REQUIRED and BLOCKED
  (mock/synthetic preflight does not count); deployment stays NO-GO under
  separate authorization. Management/explanation UI parity is visual only —
  M4 switches stay default-OFF opt-in.

## Performance checks

These are **initial targets for calibration**, with no measurements yet. Record hardware, network round-trip time and browser renderer. Use a fixed hardware-accelerated browser for frame budgets. Software rendering can verify behavior in CI.

- Seed 100,000 nodes, one million events, one very wide tree, a deep branch, many small roots and sparse matches. Drive 20 concurrent sockets, 50 incoming events per second and one deliberately stalled reader for ten minutes. Keep two real browsers active.
- On a warm private-network test setup, target p95 first usable window within 500 ms of subscribing and p95 claim commit to visible badge within 250 ms. Measure frame intervals during zoom on a 60 Hz reference display. Aim for 60 fps with p95 intervals below 20 ms.
- Start with 256 KiB for the first visible geometry payload, 1 MiB queued application data per socket and a 32 MiB browser scene cache. Record peak and steady-state process memory, CPU, database pool waits, bytes per window, dropped generations and resets. A stalled reader must not delay healthy clients or cause unbounded growth.
- Repeat with ten times as many off-screen nodes at the same viewport. Check that transmitted detail and retained buffers stay bounded. Compare deep and initial window plans, dense and sparse filters, claim lock times and journal contention. Investigate missed targets before ratifying the baseline.

## Reload, migration and deployment

- **Reload.** Change a label and a method body on a disposable checkout. Assert the new label and behavior appear automatically, compatible server edits keep the socket, and navigation state and GPU resources remain bounded. Trigger a structural restart and a failed compile. Check recovery, one active subscription per view and persisted ownership.
- **Migration.** Build a synthetic legacy SQLite fixture with archive clocks, source evidence, a pending job and queued retries. Import twice into staging. Compare independent row counts and visible histories. Rehearse restoring a backup and switching back before writes. After a new claim, demonstrate recovery without losing it or resending an external action.
- **Abacus smoke.** Run only after authorized deployment. Check the private HTTPS route, authenticated WSS upgrade, readiness, a bounded window, an existing synthetic history and reconnect. Stop on failure and record timestamp, route, status, image revision and redacted bounded diagnostics. Leave production data, services and shared inference workloads untouched.
