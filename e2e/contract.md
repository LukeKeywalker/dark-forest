# DarkForest M1 e2e contract (Playwright acceptance suite)

**Owner: executor D (Playwright Canvas `cbe0a680-ad87-5570-b942-6e2f9d328599`).
Status: GREEN — first full run PASSED (39/39 required observations, 0 failed,
0 skipped) on 2026-12-23 under the coordinator's explicit build-slot handoff;
run-id `e2e-20261223T001555Z-seed21627-claim-race_claim-lifetime_stale-owner_access`,
claim-race determinism replay `e2e-20261223T001527Z-seed21627-claim-race`
(15/15). See §10.**

**AUTHORISATION (coordinator directive, 2026-12-22): executor D must not invoke
`e2e/run`, `./verify`, `./dev`, reload, `m1_gate`, PG lifecycle, or anything that
invokes sbt until the coordinator explicitly hands the build slot to D. The
2026-12-22 accidental sbt invocation overlapped C's ACTIVE server-test run at
00:09:46 local — diagnostic only: no build was interrupted, D's own fixture was
stopped cleanly (container removed, e2e lock released, no stray processes), and
no sources/tests were touched. `e2e/run` now carries a serialization flock
(FD 9 read-only on `project/build.properties`, `flock -w 600`, held for the
entire run, taken before any build/PG step). ACQUIRING THAT LOCK IS
SERIALIZATION ONLY — IT IS NOT BUILD PERMISSION. C alone owns the sbt slot now.**

Reconciles with: `tools/engine/contract.md` (A: PG lifecycle, seed),
`browser/contract.md` (B: wire protocol, §7 selectors), `server/contract.md`
(C: server env, sessions, protocol mapping), `docs/dark-forest-e2e.md` (runbook).

---

## 1. Commands

| Command | Effect |
|---|---|
| `./verify e2e` | ALL M1 cases (claim-race, claim-lifetime, stale-owner, access), each on its own fresh run-owned PostgreSQL fixture. |
| `./verify e2e --case claim-race --seed 21627` | One isolated case with the recorded seed. |
| `./verify e2e --case-timeout 300` | Per-case watchdog seconds (default 300; hard-abort is watchdog+30s). |

Exit status: 0 only when every case passed AND the coverage inventory
(`e2e/coverage.json`) shows every REQUIRED observation executed and passing.
No retries, no skips, no disabled aggregation. Any failure fails the run.

Pinned toolchain (enforced fail-fast in `e2e/run`): Java 21
(`/usr/lib/jvm/java-21-openjdk-amd64`), Node v24.22.3
(`~/.nvm/versions/node/v24.22.3`), sbt (`~/.sdkman/candidates/sbt/current`),
root-locked Playwright 1.65.2 (`node_modules`), matching Chromium
(chromium + chrome-headless-shell v1255; install once with
`npx playwright install chromium chromium-headless-shell` — done on this
checkout 2026-12-22). Software WebGL2 only:
`--use-gl=angle --use-angle=swiftshader --enable-unsafe-swiftshader --disable-gpu`
(verified against the pinned Chromium: real WebGL2 context + composited pixel
capture both work).

## 2. Lifecycle (per case)

0. Serialization guard: `e2e/run` takes `flock -w 600 9` on a read-only FD for
   `project/build.properties` immediately after `cd "$ROOT"` and holds it for
   the entire run — before any build or PG step. A busy slot aborts the run
   without interrupting the active build. This is serialization, NOT
   authorization (see the header directive).
1. `tools/engine/pg-lifecycle.sh start` — run-owned disposable container
   (A's script; never reused, never foreign). The suite then waits, bounded,
   for HOST-side TCP readiness on the mapped loopback port: the lifecycle's
   `pg_isready` can pass against the entrypoint's temporary socket-only init
   server (no TCP listener), so a bare `start` return is not sufficient
   (observed race; harness probes reproduced it). `PgHarness.sql` additionally
   retries transient connection failures (bounded).
2. One build phase per RUN (not per case): `sbt --batch 'browser/fullLinkJS'
   'export server/Runtime/fullClasspath'` → the optimized ES-module bundle
   (`browser/web/dist/main.js`) + the exact server classpath
   (`<run-dir>/server-classpath.raw`). No Vite anywhere: the production server
   serves `browser/web` via `DF_ASSET_ROOT`.
3. `e2e/harness/main.mjs` starts the REAL `darkforest.server.Main` JVM
   (`-Xmx512m -XX:ActiveProcessorCount=2`, env from `pg.env` + loopback bind +
   `DF_ASSET_ROOT=<repo>/browser/web` + `DF_PORT=0` random), polls
   `/dark-forest/ready`, then drives Playwright contexts.
4. Synthetic identities ONLY: `POST /dark-forest/test-session` (loopback,
   synthetic actors ana/ben/rae) → `df_session` cookie injected into isolated
   browser contexts. No production endpoint, credential or external service is
   reachable or used; the fake-Canvas surface has no outbound path in M1.
5. Teardown: contexts closed, JVM stopped (SIGTERM → bounded SIGKILL), barrier
   DDL dropped, `pg-lifecycle.sh stop` (run-owned container only), e2e lock
   released. Only run-owned processes/containers are ever touched.

The e2e lock (`target/verification/e2e.lock`) plus a status check make the
suite refuse to start while a FOREIGN pg fixture is running (never disturbs
another worker's lifecycle state).

## 3. Race barrier (claim-race only; test-only DDL, dropped at teardown)

```sql
-- installed by the harness on the disposable fixture only:
CREATE FUNCTION df_e2e_barrier() ... PERFORM pg_advisory_xact_lock(8641275);
CREATE TRIGGER df_e2e_barrier_trg AFTER UPDATE OF owner_id, claim_rev
  ON conversations FOR EACH ROW EXECUTE FUNCTION df_e2e_barrier();
```

* Holder: a controlled `psql` stdin session (via A's `psql` verb) taking the
  session-level advisory lock; released by closing stdin.
* Ana's submit blocks inside the trigger while holding the row lock
  (`pg_stat_activity`: `UPDATE conversations`, `wait_event_type=Lock`,
  `wait_event=advisory` — probe-verified).
* Ben's submit is observed WAITING on the row lock via `pg_blocking_pids`
  BEFORE the commit variant releases the barrier AND BEFORE the rollback
  variant aborts Ana (`pg_terminate_backend`) — both variants assert the
  blocker pid.
* The key (8641275, one-arg bigint form) cannot collide with PgStore's
  two-arg `pg_advisory_xact_lock(hashtext, hashtext)` command keys.
* Probe-verified end-to-end against the real disposable PG
  (`target/verification/e2e-probe/probe-pg-barrier.mjs`).

## 4. Cases and required observations

`e2e/coverage.json` is the mandatory inventory (39 ids across 4 cases).
Highlights:

* **claim-race** — commit variant: Ana held in trigger, Ben observed blocked
  (`pg_blocking_pids`), barrier released → one winner (Ana, rev 8), Ben sees
  the visible conflict AND the authorized history (3 rows), both browsers show
  owner rev 8, SQL audit/journal/receipts exact (2 audit rows: claimed+conflict;
  1 journal change; unrelated rows untouched), real WebGL2 nonblank card.
  Rollback variant: same race, blocker evidence, `pg_terminate_backend` aborts
  Ana → Ben wins at rev 10; Ana's client reconnects (server-side close), its
  unsettled command settles via `lookupReceipt` → `receiptMissing` (the aborted
  transaction recorded nothing) — never a blind retry; audit ends at FOUR
  decided rows [ana claimed, ben conflict, ana released, ben claimed] (the
  aborted claim leaves no audit row), journal 3 changes, head 3.
* **claim-lifetime** — owner persists across an APP restart (same classes, same
  port; DB untouched); Ben auto-reconnects/re-auths via the surviving synthetic
  session; Ana reopens with the cookie; foreign (Ben) release denied
  (`notOwner`, row+journal untouched, refusal audited); explicit owner release
  then Ben reclaims; both browsers see the new owner; WebGL card.
* **stale-owner** — old tab pins revision 8 (the revision at which Ana owns,
  before release/reclaim); churn release(8→9)/reclaim(9→10); tab1's stale
  release at pinned 8 is rejected (conflict; row untouched); protocol-level
  historical receipt fidelity (rev-8 Claimed receipt replayed with owner ana —
  executor C's receipt fix, now VERIFIED in live evidence: the replayed frame
  carries `observed.owner:"ana"`); the REAL mounted UI consumes a delayed
  historical receipt through the production HMR boundary while **Ben** reclaims
  the freed conversation (live owner Ben, rev 12 — never the historical free/11;
  see §5);
  unrelated telemetry = synthetic EVENT rows inserted via the disposable PG
  harness (ownership churn is NOT telemetry) — events never move
  revision/owner/journal/head/badges.
* **access** — foreign Origin WS upgrade 403 (no upgrade), foreign Origin
  test-session 403, forwarded-header 403, unknown actor 400 (no default
  identity), unauthenticated WS `refuse unauthenticated` + close, injected
  `actor` key in a client frame → `refuse badRequest` + close, rae (Read-only)
  sees the owned conversation + full history with the claim control disabled,
  rae protocol claim → `unavailable` with NO owner leak, maple conversation
  absent from every window and empty direct history.

## 5. Delayed-receipt exercise (stale-owner) — mechanism and honest limit

Goal: the actual mounted UI receives a historical (older) receipt through the
real reconnect path and never regresses below the latest owner/revision.

Mechanism (deterministic receipt loss; every component is real except the one
test-only injection noted in step 1):
1. **Deterministic result-frame hold (the only test-only injection).** tab1 is
   opened with a `page.addInitScript` WebSocket interceptor installed BEFORE
   its first navigation, so it wraps every socket the app creates (the current
   socket and every remount reconnect). While armed it holds — never delivers —
   the server `result` frame for the target conversation, deterministically
   reproducing the real failure mode "the server COMMITTED the receipt but the
   client never received the result" (a disconnect between commit and
   delivery). `receipt` frames (the lookupReceipt answers) and all window
   frames are never held. The harness proves the hold actually happened
   (`window.__dfHeldFrames` non-empty) before proceeding — no silent pass.
2. tab1 issues a legitimate Release (pinned 10, owner ana) held open in the
   test-only trigger; the barrier is released so the release COMMITS (receipt:
   released rev 11 — the conversation becomes FREE) and its result frame is
   intercepted (held, never delivered). Command C therefore stays OUTSTANDING.
3. **Ben** (a distinct real browser on a distinct socket) reclaims the freed
   conversation: his badge patch-converges on free/11, an explicit refresh
   pins 11, the claim commits (11→12, owner **ben**) — the LIVE owner is Ben,
   not Ana. tab1's own badge patch-converges on 12/ben in parallel.
4. A clean HMR-boundary remount (`browser/web/main.js` exports `dispose`/
   `mount` — the production boundary; no test-only hooks): `dispose` saves the
   still-outstanding command C to versioned UiState; `mount` restores it and
   the fresh connection issues `hello` + `lookupReceipt` → the server replays
   the historical receipt (released, rev 11) → the real UI settles it (notice
   `/released/i` proves consumption) and the badge stays on **rev 12 / ben**.

Why this is deterministic (and not the old race): the earlier design blocked
the renderer and posted the remount behind a queued result frame, betting the
remount's `dispose` would run before the result frame settled C. That ordering
is NOT guaranteed (CDP-evaluate vs WebSocket-message task queues), and the
2026-12-23 run confirmed the result frame won — C cleared before `dispose`, so
no `lookupReceipt` was ever issued (server/diagnosis.md root cause). Holding
the result frame removes the ordering dependency entirely: C cannot be settled
by a frame that is never delivered, so the reconnect-lookup path is exercised
every run. This is exactly the fix C's server diagnosis requested ("hold/
defer the result frame until after remount").

Honest scope (documented, not a weakening): the interceptor is a test-only
injection of a real production failure mode (commit succeeded, delivery lost);
the recovery path it exercises (`lookupReceipt` on reconnect) is the genuine
production path, and the badge/owner invariant converges on 12/ben across every
snapshot-vs-receipt ordering (browser/diagnosis.md §6). The pure `Model.settle`
guard unit behaviour still belongs to the browser unit suites (B's tree); the
e2e suite asserts the end-to-end invariant, protocol-level receipt fidelity and
SQL-level invariants.

## 6. Evidence layout (`target/verification/<run-id>/`)

```
meta.json                    commit, dirty flag, seed, pinned versions, fixture description
coverage.json                per-case required/observed/passed/missing/failed + problems
sbt-build.log                build-phase stderr
server-classpath.raw         the exact normalized server classpath
logs/server-attempt-N.log    JVM stdout/stderr (banner + synthetic close reasons; no secrets)
cases/<case>/observations.json, junit.xml   sanitized JUnit (cookie/header redaction enforced)
failures/                    per-failure PNG diagnostics + sanitized notes (no session records)
```

Sanitization: `Recorder.record` redacts `df_session=` values and
authorization/cookie/forwarded header remnants from every detail; no cookies,
tokens, env values or session records are ever written. Server logs contain no
credentials by construction (server/contract.md §1).

## 7. SQL evidence helpers (`e2e/harness/pg.mjs`)

All queries go through A's run-owned `pg-lifecycle.sh psql` verb: conversation
rows, audit/journal/receipts, forest head, event counts, `pg_stat_activity`
snapshots, `pg_blocking_pids`, `pg_terminate_backend`, synthetic event inserts
(`insertSyntheticEvents`), barrier DDL/holder lifecycle. Bounded retries for
the init-window race (§2). Synthetic fixture data only.

## 8. Integration points and current status

* Selectors: `browser/contract.md` §7 (frozen). Note: `data-command-pending`
  is listed there but NOT emitted by `browser/` sources; the suite does not
  depend on it (pending state is observed via SQL receipts/audit and UI
  notices instead). Flagged to B/coordinator; not fixed here (not D's tree).
* Server env: `DF_PG_URL/DF_PG_USER/DF_PG_PASSWORD` (pg.env), `DF_BIND_HOST=
  127.0.0.1`, `DF_PORT=0` (restart reuses the bound port), `DF_ASSET_ROOT=
  browser/web`, `DF_WINDOW_POLL_MS=250`, `DF_DB_CONCURRENCY=4`.
* Bundle: `browser/fullLinkJS` output (`browser/web/dist/main.js`) served by
  the real asset server; the HMR shim (`browser/web/main.js`) imports
  `./dist/main.js` — no Vite in the e2e path.
* Verified now (no server needed): all harness modules syntax-clean;
  PNG/WebGL2 pixel capture, WS client framing, report/coverage/JUnit
  sanitization, and the full PG barrier mechanism probe-verified against the
  real disposable PG (`target/verification/e2e-probe/`).
* The first full run required the authorized build slot (sbt) AND an explicit
  coordinator handoff to D — both granted 2026-12-23; the run PASSED (§10).
  Incident record (2026-12-22): an orchestration
  dry-run accidentally invoked the REAL sbt (the run script's pinned PATH
  shadowed the stub) and overlapped executor C's active server-test run at
  00:09:46 local. Per the coordinator this is diagnostic only. Impact: build
  artifacts only (server dependency graph compiled; `browser/fullLinkJS`
  up-to-date; no sources/tests touched); the server booted against the
  disposable PG; `POST /dark-forest/test-session` returned **HTTP 500** on the
  freshly seeded fixture with no error detail in server stdout/stderr —
  integration signal for executor C (server owner) to reproduce in the
  authorized slot. D's fixture stopped cleanly (container removed, e2e lock
  released, no stray JVM/psql processes); `e2e/run` now serializes on the
  build-slot flock (§2 step 0).

## 9. Reload-worker notes

The e2e suite is self-contained: `./e2e/run` needs only the repo, the pinned
toolchain, Docker, the installed Chromium and A's lifecycle script. It never
writes outside `target/verification/` (plus the run-owned container). The
`./verify reload` entry (`tools/reload/run`) is owned by executor B now; e2e
and reload share the disposable-fixture conventions (§2) but not state: e2e
starts/stops its own PG fixture per case and holds the e2e lock while doing so.

## 10. Live run record (2026-12-23, authorized build-slot handoff)

Under the coordinator's explicit build-slot handoff, `./verify e2e` was run to
green against the real stack (optimized Scala.js bundle, real
`darkforest.server.Main` JVM, real disposable PostgreSQL, real WebSocket):

| Run | Command | Result |
|---|---|---|
| `e2e-20261223T001555Z-seed21627-claim-race_claim-lifetime_stale-owner_access` | `./verify e2e` (all 4 cases) | **PASS — 39/39** required observations, 0 failed, 0 skipped (claim-race 15, claim-lifetime 6, stale-owner 7, access 11) |
| `e2e-20261223T001527Z-seed21627-claim-race` | `./verify e2e --case claim-race --seed 21627` | **PASS — 15/15** (determinism replay, same seed) |

HTTP-500 regression (`[M1-D-500]`) VERIFIED end-to-end: zero occurrences of
`500` / `Can't infer the SQL type` / `java.time.Instant` / `setObject` in either
server log, and every case authenticates via `POST /dark-forest/test-session` —
C's `Timestamp.from` bind fix holds.

Harness defects found and fixed during the live runs (all in `e2e/`; each fix
STRENGTHENS a predicate — nothing weakened, skipped, retried or masked):
* `badgeOf` read the badge `textContent` (which nests the owner child) instead
  of the `data-claim-rev` ATTRIBUTE — fixed to `getAttribute` (B's reactive
  badge renders rev + owner as sibling spans; the rev is the attribute value).
* `pg.backends()` truncated the query to 120 chars, so the `FOR UPDATE`
  predicate (~150 chars in) could never match — widened to 600.
* The maple window-collection loop used per-frame `nextText`, which starves when
  `opened`+`ready` arrive back-to-back between waiters (missed-message race) —
  replaced with a single-waiter `nextFramesUntil`.
* The stale-owner delayed-receipt race (§5) — the renderer-block + queued-
  remount ordering bet was replaced with the deterministic `addInitScript`
  result-frame hold.
* Gating hardening: `e2e/run` now gates on each case's exit code (a crash after
  the required ids were recorded can no longer slip past the inventory), and
  coverage enforcement is scoped to the REQUESTED cases (a single-case run is
  not penalised for cases it never ran; a requested case with no evidence file
  is a hard failure).

Cross-scope review: `browser/diagnosis.md` (B) and `server/diagnosis.md` (C)
were read. Both INDEPENDENTLY conclude there is NO browser bug and NO server
bug; the stale-owner failure was harness-side ordering (the queued result frame
settled the pending command before the remount's dispose). C's recommended
harness fix ("hold/defer the result frame until after remount") is exactly the
interceptor implemented in §5. B's optional client hardening (selection
observability, observable save-failure, window-aware restore latch —
browser/diagnosis.md §9) is NOT required for the suite to pass and was not
applied. No cross-scope source defect remains open against D's suite.
