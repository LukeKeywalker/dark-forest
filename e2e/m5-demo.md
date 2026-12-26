# e2e/m5-demo.md — M5 `demo` e2e case (M5-M) — isolated demo surfaces acceptance

> **Status: STATIC DRAFT (`target/verification/m5-M-draft2/`, NOT landed, NOT
> executed; supersedes `m5-M-draft1/`, which is PRESERVED).** Authored against
> the CURRENT checkout: L1's landed demo implementation (`server/m5-demo.md` —
> the DEFINITIVE API/DOM/selector contract, `server/Demo.scala`, `ServerApp`
> demo routes, `browser/Demo.scala` `DemoContract`/`DemoShell`,
> `browser/Main.scala` `mountDemo`/`mountPickerBar`/`demoSwitch`,
> `browser/ProtocolClient.scala` subprotocol channel) and K's landed decision-2
> auto-claim (`core/Creation.scala` `CreationAutoClaim`; PgStore
> `confirmCreationPG`). **L2's demo-UI fixes are LANDED in the checkout and
> verified here**: the picker PERSISTS after the exchange as the independent
> top bar (`.df-demo-bar`), the INITIAL picker carries the UNSELECTED
> placeholder option (`data-testid="demo-account-placeholder"`, `value=""`),
> and the dispose-before-clear ORDER IS CONTRACT
> (`demoSwitch` = setStoredAccount → dispose(root) → UiState.clear() → reload;
> `ForestApp.dispose()` WRITES the persisted state at the END of teardown) —
> the draft1 "suspected defect" flag is RESOLVED. **L2 is the exclusive
> build/test owner and is ACTIVE**: this slot ran NO tests, NO syntax
> executors, NO app launches; NOTHING was landed, built or executed. The
> first live run belongs to the coordinator's authorized build/e2e slot.
>
> Design record: `[M5-DEMO-CREATOR-20261224-0859]` decision 1 (isolated mock
> demo identity; per-tab sessionStorage picker; switching clears/disposes +
> reload/rebind; server-recognized identities; NOT authentication) retained by
> `[M5-CANVAS-OWNER-20261224-0901]`. Private deployment stays fail-closed with
> NO picker fallback — the mode-gate negative control (id 16) proves it.
>
> Owner: M5-M (this file, `e2e/harness/demo.mjs`, plus the owned integration
> surface in `e2e/{run,coverage.json}`, `e2e/harness/{main.mjs,server.mjs}` and
> the rev-M5 plant revalidation in `e2e/{m3-plant.md,harness/plant.mjs}`).
> NOT touched: every other case module/fixture, `tools/**`, `verify`, server /
> browser / core sources, docs beyond the owned e2e files, git state.

## 1. What this case delivers

The NEW required `demo` case in the full `./verify e2e` suite (12 canonical
cases; `./verify e2e` runs all, `./verify e2e --case demo` runs only this one —
unfiltered and filtered paths are both first-class; no aliases count):

1. **17 evidence ids** (`M5_DEMO_EVIDENCE_IDS`, execution order; every id
   recorded EXACTLY ONCE; zero skips, zero aliases) covering the whole
   decision-1 surface: mode gate, picker contract (placeholder + 3 accounts),
   strict exchange, binding hygiene, two-real-pages concurrency (+ the
   no-cookie-fallback probe), direct owner/current claim, teammate and
   read-only server permissions (M2 node-keyed + M1 conversation-keyed
   history), the pending-command hold fixture, the switch/reload/rebind
   contract (deterministic fresh-navigation barrier), the pending-command
   DISCARD proof in the fresh window, grant rebinding denial, no-auto-release,
   tab isolation (EXACT zero socket-counter deltas), reload persistence,
   mode-off fail-closed, and the recorded evidence limit (mock demo is NEVER
   Canvas integration).
2. Runs ONLY with the explicit `DF_DEMO_MODE=synthetic` overlay (harness
   in-memory allowlist; `e2e/harness/server.mjs`) — the SAME guarded synthetic
   server, the SAME run-owned disposable PostgreSQL, loopback-only. NO fake
   Canvas stub is started for this case (no `DF_M3_*` env at all): the demo
   performs NO Canvas action, and fake/mock evidence would never count as the
   BLOCKED `[M5-CANVAS-OWNER-20261224-0901]` Canvas-side enforcement evidence
   (N workstream) in any case.
3. **TWO REAL Playwright pages in ONE shared browser context** — NOT separate
   cookies. The context is created WITHOUT any cookie: the demo has no cookie
   path at all and this case performs NO shared login (`loginCookie` /
   `test-session` is never called). Each tab drives the REAL Laminar select
   (`[data-testid="demo-account"]`; the initial card carries the unselected
   placeholder `data-testid="demo-account-placeholder"`) and a REAL
   same-origin reload proven by a DETERMINISTIC fresh-navigation barrier
   (sentinel armed before the choice; its disappearance in the fresh window,
   with `__dfMountCount == 1`, IS the barrier — no "mount meeting" waits).
   Both pages carry the in-page probe (installed BEFORE the first `goto`,
   request listener included): sessionStorage-persisted socket/subscription
   counters and per-commandId send counters (synthetic metadata only), plus
   the PROVEN `holdResultInitScript` result-hold discipline.

## 2. Real vs test-owned

REAL (no mocks stand in for the demo): the `darkforest.server.Main` JVM with
`DF_DEMO_MODE=synthetic`; the server-rendered demo shell + marker; the strict
binding exchange; the dedicated demo WS upgrade (`Sec-WebSocket-Protocol`
binding channel); server-side actor resolution from the allowlist ONLY; the
full mounted app (M2 surface) on the demo sockets; the real claim/release/
conflict/permission path (server Membership grants — the picker adds NO grant
logic); the real PostgreSQL claim/audit/receipt/journal state.

TEST-OWNED (bounded, synthetic): the harness-side raw HTTP/WS probes (same
helpers discipline as every other case), the reload sentinels, the in-page
storage scans (BOOLEAN facts only), the in-page probe counters (socket
construction/close-CALL counts, per-commandId send counts — synthetic command
ids and counts ONLY; never bodies/tokens/headers/frames), the result-hold
wrapper (the proven `holdResultInitScript` discipline; metadata capture only),
and the end-of-case restart overlay that removes `DF_DEMO_MODE` (the frozen
fail-closed default).

## 3. Evidence matrix (17 ids; EXACTLY `M5_DEMO_EVIDENCE_IDS`, execution order)

| # | id | arrange/act | required observation |
|---|---|---|---|
| 1 | `demo-shell-marker-gated` | raw GET of `/dark-forest/demo` and of the normal index | shell 200 with `<meta name="darkforest-demo-mode" content="synthetic" />`, the visible `demo only / not authentication` notice and the same-origin `main.js` bundle; the NORMAL index 200 WITHOUT the marker (the frozen path stays byte-identical: without the marker NO picker, NO demo request, NO subprotocol) |
| 2 | `demo-picker-contract` | open the demo shell page (request listener installed BEFORE the `goto`); inspect the picker BEFORE choosing | a REAL `<select data-testid="demo-account">` with EXACTLY 4 options: an UNSELECTED placeholder first (`value=""`, `selected`, `data-testid="demo-account-placeholder"`, text `Choose a demo account` — L2 fix; the FIRST real choice is an ACTUAL change event) then one option per account carrying name AND role + `data-role` (`ana`/`Ana — worker`, `ben`/`Ben — worker`, `rae`/`Rae — read-only`); the select's ACTUAL value is `""` (NOTHING pre-selected); label `Demo account`; note text EXACTLY `demo only / not authentication`; ZERO demo requests before a human chooses (the document request itself is covered) |
| 3 | `demo-exchange-strict` | raw same-origin probes of `POST /dark-forest/demo/session` | success: 200, binding grammar `dfdemo-`+32 hex (IN MEMORY only), server-derived `account`/`actor`/`role` echo, positive `expiresIn`, NO `Set-Cookie`; extra key (`role`) ⇒ 400 (injection impossible by construction); unknown + case-folded account ⇒ 400; missing Origin ⇒ 403; foreign Origin ⇒ 403; wrong content-type ⇒ 415; malformed JSON ⇒ 400; wrong method on a demo-known path ⇒ 405; a fresh exchange issues a FRESH DISTINCT binding (compared in memory; never recorded) |
| 4 | `demo-binding-never-stored` | choose ANA through the REAL select (REAL reload + fresh exchange + app mount); scan page storage; inspect the persisted picker bar | tab-scoped `sessionStorage["darkforest.demo.account"]=="ana"` and the owner marker `darkforest.demo.uiOwner=="ana"` (`DemoContract.syncUiStateOwner`); the binding pattern is found NOWHERE (sessionStorage/localStorage/cookie — boolean scan, never a value); NO demo-namespace (`darkforest.demo`) localStorage key — the app's PRE-EXISTING `darkforest.theme` persistence is product state, identical in non-demo mode, NOT demo state (R1 correction: the draft's "localStorage empty" over-asserted the mounted app's own frozen behaviour); zero cookies; app mounted; EXACTLY one exchange for the boot; the picker PERSISTS as the independent top bar `.df-demo-bar` (L2 fix) with the select's ACTUAL value `ana`, NO placeholder option, EXACTLY 3 options, the exact note text, and NO title (bar mode) |
| 5 | `demo-two-users-concurrent-mount` | second REAL page in the SAME context selects BEN; both apps live; raw ana+ben demo sockets; unbound/malformed/COOKIE-ONLY upgrades | both tabs mounted concurrently with independent tab-scoped selections; the server-resolved actor of each raw demo socket is the allowlist actor (`welcome.actor` = ana / ben — the binding is the SOLE actor source); unbound and malformed demo upgrades are refused 401 BEFORE any upgrade; a synthetic garbage `df_session` cookie WITHOUT a valid binding is ALSO refused 401 — the demo overlay has NO cookie auth fallback to consult (`server/Demo.scala`: the actor comes from the binding ONLY, never from a raw request actor, header, cookie or client role field) |
| 6 | `demo-direct-owner-current-claim` | BEN pins the free seed target at rev 7 FIRST; ANA claims it through her tab's REAL app; BEN then claims at his pinned rev | owner `ana` rev 8 in BOTH live tabs and in SQL; BEN's stale-rev claim is a VISIBLE conflict (`someone else claimed`; draft kept — claim-race discipline); EXACTLY one `claimed` + one `conflict` audit delta — the current claim is exercised by both real users concurrently |
| 7 | `demo-teammate-view-ben` | BEN selects the owned conversation in his own tab | authorized teammate visibility intact: the full authorized seed history (EXACTLY 3 rows — `SyntheticSeed.history`; claim/release are NOT history events, so the count is stable across the case's claim cycle) renders; owner/rev invariant across the reads |
| 8 | `demo-rae-read-only-server-perms` | raw rae demo sessions (m2 + m1 hello) | `welcome.actor=="rae"` (server-resolved); authorized history of the owned conversation readable on BOTH raw surfaces with the EXACT seed row count: the M2 NODE-keyed history (`n-oak-a` — the root node mapped 1:1 to `conv-oak-target`, `server/M2CoreBridge.scala`; NEVER the conversation id) and the M1 conversation-keyed history family (`frameHistory` + answer type `history`, `main.mjs` rawSubmit precedent); claim ⇒ `unavailable` WITHOUT owner disclosure — the normal Membership grants, never a client label |
| 9 | `demo-pending-claim-held-before-switch` | on ANA's tab: EXPLICIT owner release (8→9, delivered), re-pin at 9, arm the hold, claim (the REAL claim over the REAL demo socket; the PROVEN `holdResultInitScript` discipline holds the `claimed` result frame AFTER the server committed) | the server COMMITTED (owner `ana` rev 10 in SQL) while the app NEVER saw the result (held count EXACTLY 1; metadata `conversationId`/`outcome` only — no frame/body/token); EXACTLY one new `claimed` + one `released` audit delta (the release is the case's ONLY explicit owner release); the held commandId is captured HERE (synthetic id) for the fresh-window discard proof |
| 10 | `demo-switch-clears-rebinds` | on ANA's tab (pending command outstanding) choose RAE through the REAL select (the §4.4 switch contract; DETERMINISTIC fresh-navigation barrier) | stored tab-scoped account `rae` + owner marker `rae`; the persisted `darkforest.ui` key is ABSENT (dispose(saved) THEN clear() — L2 ORDER IS CONTRACT); REAL same-origin reload proven by the barrier (sentinel gone; `__dfMountCount==1`); fresh exchange + fresh binding + fresh connection; the REAL old socket/subscription teardown is evidenced by the wrapped `close()` CALL counter (synchronous with dispose; the close EVENT can race the navigation) + a fresh socket construction; the previous account's VIEW state is NEVER restored (NO selected NODE card — scoped `[data-node][data-selected="true"]`; plant/other `[data-selected]` carriers never counted); the persisted bar reflects `rae` (ACTUAL selected value, no placeholder); >= 2 exchanges for the page |
| 11 | `demo-switch-discards-pending-commands` | the FRESH window (rae) after the switch with the held claim still outstanding; sessionStorage-persisted send counters survive the reload | the prior command id is NEVER restored, NEVER replayed, NEVER looked up: EXACTLY one original `command` send of it (the pre-switch claim), ZERO `lookupReceipt` frames for it (a restored pending command WOULD be looked up on connect — `ProtocolClient`'s reconnect discipline), ZERO replays; NO residual old commands from the previous account (EXACTLY the 3 synthetic commands this case ever issued from these tabs); a bounded settle re-check shows no late restore/lookup; the OLD owner STILL HOLDS (`ana` rev 10); the fresh identity is the granted one (rae, connected) |
| 12 | `demo-rebound-rae-denied-claim` | the switched tab (server-resolved RAE) selects the owned conversation | correct GRANT rebinding on the fresh connection: rae can SEE the owned conversation (badge owner ana rev 10) but the claim control is DISABLED and no claim can be issued (server permissions; the picker never trusted a client role) |
| 13 | `demo-switch-no-auto-release` | SQL/audit/receipt comparison across the switch | NO automatic release: owner `ana` rev 10 unchanged; audit count and receipt count UNCHANGED across the full teardown/reload/rebind; the case's `released`-audit total stays EXACTLY 1 — the explicit owner release of id 9, never an automatic one (decision 2 invariant, exercised on the demo surface) |
| 14 | `demo-other-tab-unaffected` | BEN's tab inspected through ANA's switch | tab isolation: still connected on its OWN socket with EXACT ZERO socket-counter deltas (no reconnect, no teardown — the same live connection); its own tab-scoped selection (`ben`); NO reload (sentinel intact; mount counter still 1); the persisted bar reflects `ben`; the same visible owner state |
| 15 | `demo-reload-persistence` | REAL reload of BEN's tab | the tab-scoped selection survives the reload (no picker re-choose, no cookie); a FRESH exchange/rebind reconnects; the claim state is UNCHANGED (owner ana rev 10; the `released`-audit total stays EXACTLY 1 — the claim survives a reload exactly like across a restart; no duplicate claim, no release) |
| 16 | `demo-mode-off-fail-closed` | restart the run-owned JVM with `DF_DEMO_MODE` REMOVED (server.mjs restart overlay `""` — the frozen fail-closed default); probe every demo path | EVERY `/dark-forest/demo*` path 404s (shell, stream, session — the shell is server-rendered, never a file; NO picker fallback); the normal index and `/dark-forest/ready` are unaffected (200). This is the LAST interactive id: the pages/sockets are done with the server |
| 17 | `demo-synthetic-no-canvas` | end-of-case SQL | EVIDENCE LIMIT recorded positively: ZERO creation rows and ZERO `create` journal rows for the whole run (the demo performed NO creation and NO Canvas action; the fake-Canvas stub was NEVER started). A passing mock demo NEVER counts as Canvas integration — the Canvas-side ownership enforcement evidence remains BLOCKED for the N workstream (`[M5-CANVAS-OWNER-20261224-0901]`) |

## 4. Decisions (recorded, not invented)

1. **Selectors come from the contract + the actual L code only** —
   `server/m5-demo.md` §3/§4 and `browser/Demo.scala` (`DemoContract`,
   `DemoShell.renderPicker`: placeholder option, `data-role`, bar mode),
   `browser/Main.scala` (`mountDemo`/`mountPickerBar`/`demoSwitch`),
   `server/Demo.scala` (`DemoShellHtml` marker/notice; binding-sole actor
   source), `ServerApp` (demo routes, 405 discipline, mode gate). Nothing
   here invents a selector, a status code or an authority.
2. **No shared login, no cookie path.** The demo context carries NO cookie;
   `loginCookie`/`test-session` is never called by this case; the demo WS
   authenticates SOLELY from the binding. The no-cookie-FALLBACK proof is a
   live probe (id 5): a synthetic garbage `df_session` cookie without a valid
   binding is refused 401 — the overlay never consults cookie auth.
3. **Binding hygiene.** Tokens are held in harness/page MEMORY only; recorded
   evidence carries grammar/boolean/count facts ONLY (never a token, never a
   cookie/header/log access). The storage scans test CONTENT against the
   binding grammar and return a boolean. The in-page probe records ONLY
   synthetic-safe metadata (the case's own `cmd-N-<uuid>` command ids,
   counters, booleans) — never event bodies, secrets, tokens, headers,
   cookies or raw frames.
4. **Deterministic fresh-navigation barrier.** The sentinel is armed BEFORE
   the choice; the barrier waits until the FRESH window proves the reload
   (sentinel gone AND `__dfMountCount == 1` — the existing dev-visible mount
   counter, `browser/Main.scala startApp`). No "mount meeting" waits, no
   fixed sleeps; the app-live waits then bound over real observable state.
5. **Old-socket teardown evidence = the wrapped `close()` CALL counter**
   (sessionStorage-persisted): dispose's `connection.disconnect()` calls
   `socket.close()` SYNCHRONOUSLY before the reload, so the call is the
   deterministic proof; the close EVENT can race the navigation and is
   deliberately NOT asserted. The unaffected tab is proven by EXACT zero
   counter deltas (no reconnect, no teardown).
6. **Pending-command discard via the PROVEN hold discipline.** The
   `holdResultInitScript` pattern (`e2e/harness/main.mjs`) is reused: a REAL
   `claimed` result frame for the target conversation is held in the page
   AFTER the server committed (the app never sees it → the command stays
   outstanding, exactly like a real delayed delivery past a disconnect). The
   switch runs with the pending command outstanding; the FRESH window proves
   via sessionStorage-persisted send counters that the prior command id was
   never restored (zero `lookupReceipt`), never replayed (exactly one
   original send) and leaves no residual old commands (exactly the 3
   synthetic commands of this case). NO fake remote action is needed — the
   hold is a synthetic M1 command over the REAL WS.
7. **Claim cycle.** The demo claim subject is the M1 seed target
   `conv-oak-target` (free at rev 7 — claim-race precedent): id 6 claims
   7→8 (ana) with ben's visible conflict; id 9 performs the case's ONLY
   release (explicit owner release 8→9) and the held re-claim 9→10. Every
   later id asserts rev 10 and the single explicit `released` audit.
   **R1 correction (pin discipline):** the app's pinned observed revision
   moves ONLY on an explicit refresh/re-selection (`Model.select`/
   `applyResolvedTarget` — "patches never move it"); id 9 therefore
   RE-PINS (re-selects the row → real re-resolve at the current rev) before
   the release — releasing at the id-6-era FREE rev-7 pin is a `Conflict`
   (Decision rule 3), never a release (observed in the first live run).
8. **M2 history is NODE-keyed.** `n-oak-a` is the root node mapped 1:1 to
   `conv-oak-target` (`server/M2CoreBridge.scala`); the M2 raw history read
   uses the NODE id, cross-checked against the M1 conversation-keyed history
   family (both surfaces must return the EXACT seed row count 3).
9. **Mode-off control is terminal.** The `DF_DEMO_MODE`-removing restart runs
   LAST (id 16) so no live page/socket depends on the server afterwards; the
   overlay key is allowlisted and `""`-removable in `server.mjs` ONLY for the
   three synthetic switches (bounds/slacks unchanged).
10. **Inventory deltas are reported, bounds are not loosened.** Previous
    inventory: 200 ids / 11 cases. Draft1: 218 ids / 12 cases. This
    revision: 221 ids / 12 cases — `demo` 15→17 (+2: the pending-hold fixture
    and the pending-discard proof); `plant` 25→26 (+1:
    `plant-autoclaim-nonowner-manage-denied-m4`, the strengthened
    first-visible keeps its name — see `e2e/m3-plant.md` rev-M5 draft2);
    every other case's ids preserved verbatim. `./verify release`'s coverage
    pin is owner F's update (later); NO tools/release edits here.
11. **Record-once verdicts; every wait bounded** over observable state (DOM,
    SQL, HTTP status); no fixed sleeps as synchronization (the ONE bounded
    settle in id 11 is a 2 s monotonic re-check of counters that must STAY
    zero — never a synchronization wait); no retries; no skips; a failed id
    fails the run.

## 5. Known risks / open items (honest accounting)

1. **Static draft, never executed.** Authored against the current checkout;
   L2 (exclusive build/test owner) is ACTIVE. Landing is a SEPARATE
   authorized step via targeted edits guarded by the SHA manifest in
   `MANIFEST.md`.
2. **The draft1 suspected defect is RESOLVED (L2 fix landed, verified in the
   source):** `demoSwitch` now runs dispose BEFORE `UiState.clear()` (ORDER IS
   CONTRACT — the dispose tail save would otherwise resurrect the discarded
   state). Id 10 asserts the cleared state POSITIVELY (`darkforest.ui` ABSENT
   after the rebind); a live failure there is a real regression, not a known
   defect. The owner-sync guard (`darkforest.demo.uiOwner` +
   `DemoContract.syncUiStateOwner`) is asserted at bind and switch.
3. **Exchange rate budget.** The case performs ~17 exchanges (10 strictness
   probes incl. refusals + 4 page boots/rebinds + 4 raw-session bindings
   (ana/ben/rae-m2/rae-m1)) against the per-peer bounded demo exchange limit.
   If the live run shows a 429, the bound (not the assertions) is the issue —
   report to the coordinator; do NOT weaken the strictness probes.
4. **Probe counter keys are sessionStorage-persisted BY DESIGN**
   (`dftest.wsCreated`, `dftest.wsCloseCalls`, `dftest.outCounts`) so the old
   window's socket/subscription facts remain provable in the fresh window.
   They are test-owned synthetic keys: they never carry product state, never
   match the binding grammar, and the storage scans (id 4) record only
   counts/booleans (the key list is diagnostic).
5. **`readHistoryRaw` ACK over the demo socket** assumes the demo upgrade is
   the existing authenticated upgrade machinery (contract §3.3 says exactly
   that); a protocol surprise fails the id loudly.
6. **Seed interplay:** none beyond the shared seed target (ids 6–15); the
   case creates NOTHING and touches no other fixture state. The history row
   count is stable (claim/release are NOT history events — `SyntheticSeed`).

## 6. Integration points (owned paths only)

* `e2e/run`: CASES_ALL += `demo`; attestation CASE_MODULE += demo; header docs
  (unchanged from draft1 — the case list did not change in draft2).
* `e2e/harness/main.mjs`: CASES += `demo`; imports `runDemoCase`; the
  `DF_DEMO_MODE=synthetic` in-memory overlay for the demo case ONLY (no
  `DF_M3_*`, no producer token — the demo ingests nothing).
* `e2e/harness/server.mjs`: `DF_DEMO_MODE` allowlisted (exact `synthetic`;
  `""`-removable in the restart overlay for the mode-gate control).
* `e2e/coverage.json`: version 5; `demo` = EXACTLY the 17 ids above; the
  rev-M5 draft2 plant deltas (26 ids); all other cases verbatim; 221 total.
* Downstream consumers (`aggregate.mjs`/`report.mjs`, JUnit) are unchanged
  and automatically cover the new case (requested-case scoping preserved).