# e2e/m3-plant.md — M3 creation `plant` e2e case (M3 executor I) + ingest integration

> **REVISED for M5-M rev-M5 (static draft `target/verification/m5-M-draft2/`, NOT
> landed, superseding `m5-M-draft1/` which is PRESERVED): decision-2
> revalidation + coordinator-review corrections.** The creator auto-claim of
> `[M5-DEMO-CREATOR-20261224-0859]` decision 2 (retained by `[M5-CANVAS-OWNER-
> 20261224-0901]`; `CreationAutoClaim` in `core/`, landed by K) changes the
> acceptance of EVERY confirmed creation: the conversation is born **owner = the
> ORIGINAL requester at rev 1** — ONE `confirmed` audit 0→1, the single `create`
> journal row carries rev_before 0 / rev_after 1 / owner_after the creator, NO
> synthetic claim receipt/audit, and ONE head bump per creation. Consequences
> for this case (all recorded, no skips, no loosened bounds):
> * the OBSOLETE id **`plant-claim-confirmed-rev0`** (a rev-0 claim on a
>   confirmed creation no longer exists) is REPLACED by the superset
>   **`plant-autoclaim-rev1-release-replay-reclaim`** (auto-claim record at
>   confirmation → explicit owner release rev 2 → same-input replay must NOT
>   re-claim or duplicate a remote effect → fresh claim by another actor rev 3);
> * THREE new ids: **`plant-autoclaim-first-visible-owner-rev1`** (actual first
>   visibility in the live teammate UI + SQL owner=creator rev 1, distinct
>   creators), **`plant-autoclaim-nonowner-denied-zero-effects`** (teammate
>   conflict / non-owner release notOwner / reader unavailable — zero effects),
>   **`plant-autoclaim-teammate-view-history`** (authorized teammate +
>   read-only history intact; ownership-only, no grant change);
> * **draft2 (coordinator review)**: the first-visible id is STRENGTHENED —
>   the FIRST PUBLISHED owner/rev of BOTH newly visible roots is captured
>   from the REAL initial projection/window updates (a passive per-page wire
>   capture armed BEFORE any submit: the first-seen `canvas:` root row on
>   BOTH creator windows already carries owner = creator at rev 1 — NO
>   transient free/unowned window; restricted synthetic metadata only) IN
>   ADDITION to the DOM badge and SQL evidence; and ONE new id
>   **`plant-autoclaim-nonowner-manage-denied-m4`** joins — a REAL M4
>   non-owner guarded action (m4.manage archive by ben on ana's auto-claimed
>   creation) through the guarded case's ACTUAL protocol controls
>   (`connectM4` from `e2e/harness/guarded.mjs`; the case runs with
>   `DF_M4_MANAGE=synthetic` via the main.mjs in-memory overlay): notOwner
>   at the current revision, zero manage jobs, zero effects, normal read
>   access intact. No skip.
> * the overlap / timeout / response-first / telemetry / observer-first / crash
>   ids keep their names and ALL prior assertions and GAIN the decision-2
>   assertions (owner=creator rev 1, audit/journal 0→1, no claim receipt, one
>   head bump; the ORIGINAL requester is HELD across delayed lookup and
>   crash/restart recovery — no implicit takeover/lease);
> * pending (`plant-pending-unclaimable-no-public-row`) and terminal
>   (`plant-terminal-no-public-visibility`, `plant-definite-refusal-failed`)
>   behavior is UNCHANGED — no claims on pending/failed/uncertain; the
>   unrelated seeded claims (cross-family `conv-oak-target`, legacy imports)
>   are untouched.
> The case is now **26 evidence ids** (was 22: −1 replaced, +5 new). Everything
> else below is PRESERVED verbatim; the historical R1/R2 execution record is
> history only and does NOT accept rev-M5 (revalidation requires a live run in
> the coordinator's authorized slot).
>
> **Status: PUBLISHED (authored in the STATIC-ONLY slot; first executed in the coordinator's
> authorized build/e2e slot, M3-I-R2).
> REVISED for M3-I-R1 static review: deterministic stub manual gates replace every fixed
> reply delay; refusal records effect=false; crash preconditions verified before signaling;
> record-once verdicts; exact pg_locks topology assertions; sanitized evidence only.
> REVISED for M3-I-R2 (live runs, seed 21627): `plant-teammate-live-dom` is virtualization-
> aware (the forest renders only viewport rows, so the check PANs down in bounded steps —
> each << BandRows=40, never a window refetch — until BOTH overlap roots are in view; this
> replaced a wrong "both roots always in the DOM at once" assumption and is VERIFIED passing).
> The reader form check now asserts VISUAL non-rendering (computed display/visibility/box),
> not the `hidden` attribute alone. **PRODUCT DEFECT FOUND (reassignment, NOT worked around):**
> `browser/web/style.css` `.control.plant { display: flex }` (author origin) overrides the
> UA `[hidden] { display: none }`, so the plant control's `hidden` attribute does NOT fold it —
> an unauthorized reader SEES the (empty) plant form, violating `browser/m3-contract.md` §5
> "Hidden (`hidden` attribute) until authorized". `plant-reader-no-choices-denied` correctly
> FAILS on this leg (all protocol legs pass); the case is blocked on it pending a browser fix.**
> **M5-P1 RESOLVED + LIVE-RUN CORRECTION (coordinator build/e2e slot, seed 21627, slugs
> M5-P1-plant-r1/r2):** (a) the `plant-reader-no-choices-denied` product defect above is
> RESOLVED PRODUCT-SIDE — `browser/web/style.css` now carries the strong global
> `[hidden] { display: none !important; }` guard (folding the plant control despite the
> author-origin `.control.plant { display: flex }`); the id-15 VISUAL-hidden assertion is
> UNCHANGED and now PASSES legitimately (no assertion weakened). (b) id 1 (overlap) — the
> case runs with `DF_M4_MANAGE=synthetic` (draft2 id 12), which starts the M4 worker's IDLE
> `takeManageWork` poll; that poll takes the SAME topology advisory namespace and is a
> deterministic THIRD waiter at the S1 barrier (r1 failed: `distinctWaitersSeen=3`). The
> barrier now captures a PRE-SUBMIT BASELINE of stable waiters and proves the TWO CREATORS
> are exactly the waiters BEYOND that baseline, each still blocked by the holder — the M4
> poller is excluded by CAPTURED PID, never by assumption; with the switch OFF the baseline
> is empty and the predicate reduces to the original "exactly two". Overlap evidence
> strength UNCHANGED (r2: `blockedPids` = the two creators, `baselineExcluded` = the poller,
> holder among every creator's blockers). r1->r2: 26/26 ids pass, coverage enforced.**
> **M5-P2 REVIEW FIX (fail-closed baseline, coordinator targeted slot, slug M5-P2-plant-r1):
> the P1 baseline was too permissive (it accepted ANY number of pre-submit waiters and even
> on TIMEOUT returned the current set or []). Because M4 management is MANDATORY and ON for
> this case, the pre-submit waiter set is now REQUIRED to be EXACTLY ONE — the M4 idle
> `takeManageWork` poll is the only possible waiter (recovery `manageAbandoned` does NOT take
> the topology namespace; `DF_M4_EXPLAIN` stays OFF). `captureTopologyBaseline` now demands
> EXACTLY ONE stable PID confirmed across TWO consecutive reads, holder-blocked,
> wait type=`Lock` / event=`advisory`, and FAILS CLOSED on ambiguity (>1 distinct waiter) or
> on timeout — it NEVER returns `[]` or the current set. During overlap the barrier requires
> that SAME baseline PID to REMAIN plus EXACTLY TWO NEW distinct creator backends, each
> holder-blocked with type=`Lock`/event=`advisory`, for EXACTLY THREE total waiters — NO
> unknown waiter is tolerated. Prior checks/dispatch and the existing timeout budgets
> (baseline 10s, barrier 20s, poll 150ms) are PRESERVED; no timeout is accepted. Evidence
> remains counts / synthetic holder-waiter metadata only (pids, wait type/event enums,
> blocker pid lists) — never raw pg_stat_activity rows or query text.**
> REACTIVATION STATIC-PREP (M3-I, strictly static — NOTHING executed, no syntax checks): the
> three named integrated checks were reviewed line-by-line in `e2e/harness/plant.mjs` and all
> R2 harness corrections are present and sound — (1) `plant-teammate-live-dom` bounded PAN
> observation (2-row steps, <=6 steps, each << BandRows=40 so the window is never refetched)
> with dom/canvas/sample/indicator diagnostics; (2) `plant-reader-no-choices-denied` VISUAL
> non-rendering assertion (computed display/visibility/box, never the attribute alone) with
> `formVis` evidence, fail-closed on eval error — this deterministically separates a genuine
> product defect (attribute set but CSS-visible) from a properly hidden form; (3)
> `plant-unauthorized-refusal-receipt` neutral command ids (no self-matching) + no-leak regex +
> durable refusal / no-effect counts. NO concrete harness defect was found, so NO speculative
> churn was applied. The integrated tree additionally carries G's scoped CSS reader fix and H's
> revocation fix (both NEWLY REVIEWING, not yet frozen) alongside my corrections; the integrated
> run (awaiting the coordinator's explicit build grant + freeze) will confirm ALL 22 ids with
> those three watched specifically. The R2 failure history is PRESERVED in
> `target/verification/m3-I-e2e-2144/rounds-summary.txt` and the risk log (section 7), not
> erased by the new round.
> Owner: M3 executor I (Pi-Base-Local High). Owned paths touched by this slot:
> `e2e/harness/plant.mjs` (NEW), `e2e/m3-plant.md` (this file), plus the integration surface
> in MY owned `e2e/**`: `e2e/harness/main.mjs` (dispatch), `e2e/harness/server.mjs` (allowlisted
> in-memory env overlay + `crash()`), `e2e/harness/pg.mjs` (topology-lock holder, additive),
> `e2e/run` (CASES_ALL + attestation), `e2e/coverage.json` (ingest + plant inventories).
> **NOT touched**: E's frozen `e2e/harness/ingest.mjs`, `e2e/harness/synthetic-reporter.py`,
> `e2e/m3-ingest.md` (READ/USED only); every M1/M2 case, fixture and gate; all non-e2e paths.
> No staging/commit/clean, no branches, no installs, no node_modules/generated artifacts.
> Behavior sources (source-only reading): `browser/m3-contract.md` (G, FROZEN),
> `server/m3-session.md` (H), `server/m3-outbox.md` (D, FROZEN contract v2 — §6 is the stub
> contract), `server/m3-ingest.md` (C) §§5-6, `tools/engine/m3-creation.md` (B),
> `e2e/m3-ingest.md` (E, PUBLISHED), V7/V8 SQL, `PgStore` creation/ingest sections,
> `Policy.scala`, `M3Session.scala` (wire, pure), `ForestApp.scala` plant form,
> `docs/dark-forest-{rewrite,e2e}.md`, `docs/milestones/m2.md` §§A19-A20 + `m3.md`,
> `e2e/contract.md`, `e2e/m2-contract.md`, M1/M2 harness patterns.

---

## 1. What this slot delivers

1. **The real synthetic `plant` e2e case** (`e2e/harness/plant.mjs`, 26 evidence ids
   since rev-M5; was 22):
   two authenticated mounted Playwright contexts (ana gardener + ben scout) planting
   simultaneously under a test-only topology advisory-lock barrier with EXACT blocked-backend
   evidence (exactly two waiting pids + exact lock type/blocker, sanitized); pending canonical
   ids author-only (gated first reply, probes complete BEFORE release); a third reader (rae) with no choices and
   denied submit/status; unauthorized workspace/profile refusal receipts; duplicate identical
   command (replayed) and different input (commandIdReuse) under the original actor cookie;
   cross-family command-key reuse; claim-on-pending refusal; timeout-after-remote-success
   reconciled by SAME-uuid lookup; response-first and observer-first ingestion of early
   observer events (REAL authenticated POST through E's frozen `postIngest`); claim of a
   confirmed creation at rev 0; telemetry rev/owner invariance; unknown-timeout → visibly
   uncertain; definite refusal → visibly failed; worker crash after remote success with
   SAME-classes/SAME-origin/SAME-DB/SAME-stub restart and lookup-only recovery (NO re-create);
   terminal non-visibility even with a late observer; and an exact end-to-end effect ledger.
2. **E's `ingest` case connected to the unfiltered suite**: `e2e/run` CASES_ALL and
   `main.mjs` CASES now carry `plant` and `ingest`; `DF_INGEST_TOKEN` is generated IN MEMORY
   per run and passed through the new allowlisted overlay; `coverage.json` carries EXACTLY
   E's 46 `M3_INGEST_EVIDENCE_IDS` (literal, execution order) + the 26 plant ids (rev-M5).
3. **Coverage inventory hardening**: `e2e/run` attestation now (a) rejects duplicate ids
   within a case list, (b) checks mapped case modules (`CASE_MODULE`: ingest/plant) for
   literal `recorder.record("<id>"` calls — E's 46 ids live in `ingest.mjs`, not `main.mjs`,
   and the old attestation would have failed them), and (c) requires mapped modules to exist.
   `report.mjs`/`aggregate.mjs` enforcement (missing/failed = hard failure; requested-case
   scoping) is UNCHANGED and now covers the two new cases. JUnit per case unchanged.
4. **Server env overlay** (`e2e/harness/server.mjs`): `extraEnv` constructor option,
   TIGHTLY ALLOWLISTED to exactly `DF_INGEST_TOKEN`, `DF_M3_FAKE_CANVAS_PORT`,
   `DF_M3_CANVAS_MODE`, `DF_M3_FAKE_CANVAS_NONCE`, `DF_M3_CANVAS_TIMEOUT_MS`, each value
   validated (shape/range); merged into EVERY start/restart env; never logged, never in
   argv/files/reports. Plus `crash()`: SIGKILL on the run-owned exact child pid ONLY
   (detached:false — no process-group signal; no other process is ever signalled).
5. **Topology-lock holder** (`e2e/harness/pg.mjs`, additive; R1-hardened): `openTopologyHolder(forestId)`
   takes the SESSION-level `pg_advisory_lock(hashtext('darkforest-topology'), hashtext(forest))`
   — the SAME namespace `PgStore.lockTopology` uses for plant/settle/topology mutations —
   from an independent psql session. The holder pid is CAPTURED from that exact child's stdout
   (`SELECT pg_backend_pid()`), then the lock row is asserted EXACT in `pg_locks`
   (locktype=advisory, granted, objsubid=2 — the two-argument form — classid/objid = the
   hashtext keys, pid exact). EVERY throw path kills + awaits the exact child (bounded,
   SIGKILL on the captured pid only); `release()` verifies the exit status. No DDL.

## 2. Mandatory commands

| Command | Effect |
|---|---|
| `./verify e2e --case plant` | one isolated plant case on a fresh run-owned PostgreSQL fixture |
| `./verify e2e --case ingest` | one isolated ingest case (E's module, unchanged) |
| `./verify e2e` | ALL nine canonical cases (M1 4 + M2 3 + plant + ingest), each on its own fresh fixture |

The suite timeout stays at its default (300 s per case; watchdog +30 s hard abort). The plant
case is designed to fit (R1): worker canvas-phase budget 10000 ms (`DF_M3_CANVAS_TIMEOUT_MS`,
allowlisted overlay) — wide enough for the gated first reply (held until the parallel
privacy/claim probes complete, then released) and the crash window, bounded enough to keep
the timeout (~11 s) and unknown (~21 s) scenarios fast; every wait deadline-bounded over
observable state; NO fixed reply delays anywhere. Estimated typical runtime ~130-150 s,
far below the bound.

## 3. Architecture of the case (what is real vs test-owned)

REAL: the `darkforest.server.Main` JVM (with the REAL M3 outbox worker + loopback Canvas
adapter selected by `DF_M3_FAKE_CANVAS_*`), the optimized Scala.js bundle in isolated
contexts, the real WebSocket sessions (M1 hello for claim probes; `m2:m3:` hello for M3
probes — frame order welcome → m2.supported → exactly one m3.choices), the real PostgreSQL
V7 creation store (plant/settle/confirm/audit/journal/head), the real authenticated
`POST /ingest` (E's frozen `postIngest`, `DF_INGEST_TOKEN` via the overlay), the real M2
projection/journal convergence for the teammate DOM proof.

TEST-OWNED (bounded, synthetic, documented):
* **The fake Canvas stub** — an IN-PROCESS `node:net` server bound to `127.0.0.1:0` ONLY
  (never connects outward, never probes foreign ports), implementing `server/m3-outbox.md`
  §6 wire contract v2 EXACTLY: nonce-free `hello`, `hello-ok` with the exact key set
  `{kind, protocol, synthetic, nonce}` and the per-run nonce (64 lowercase hex chars,
  `crypto.randomBytes(32)`), per-action `create`/`lookup` with exact key sets, protocol==1,
  canonical-uuid + `conversationId == canvas:<uuid>` + registration checks (oak;
  gardener/scout) on EVERY create, duplicate-top-level-key refusal, 4096-byte line bounds,
  actions-before-hello refused. It lives in the HARNESS process, so it survives the JVM
  crash/restart untouched. Effect ledger: per-uuid create/lookup counts, recorded binding,
  `effect` (true only when a remote effect is RECORDED — a refusal is NOT an effect),
  `refused`. Fault directives (test injection, R1): MANUAL reply gates — `hold` (record the
  effect, gate the ack until `releaseHeld()`) and `refuse` (gate the refusal reply) for the
  next N creates; silent lookup. No fixed delays: every pending window is a deterministic
  gate held until the harness's positive conditions are met. `close()` destroys every socket
  + clears every timer + drops held replies on EVERY path (scenario end, case end, watchdog,
  crash handler).
* **The topology barrier** — the session-level advisory holder above; NO DDL, no trigger,
  no production hook. The claim-race single-arg barrier key (8641275) is untouched.
* **The worker crash** — `server.crash()` targets ONLY the run-owned exact Java child pid.

## 4. Evidence matrix (26 ids since rev-M5 draft2; EXACTLY `M3_PLANT_EVIDENCE_IDS`, execution order)

Every id is recorded EXACTLY ONCE (R1): verdicts fold all observations (incl. UI settles)
before the single `recorder.record` call; failure paths record the SAME id once and never
re-record. Evidence details carry synthetic facts only (ids/counts/enum codes/error class
names) — never query/SQL text, pg_stat_activity rows, payloads, nonces or cookies.

| # | id | arrange/act | required observation |
|---|---|---|---|
| 1 | `plant-overlap-two-blocked-backends` | topology holder takes the store-namespace advisory lock (pid captured from the holder child, exact pg_locks row asserted); ana (gardener) + ben (scout) select and submit SIMULTANEOUSLY in two mounted contexts; first create reply GATED | EXACTLY two simultaneously-waiting store backends on the EXACT topology advisory lock (pg_locks join: locktype=advisory, NOT granted, objsubid=2, classid/objid = the hashtext keys), EACH blocked by the holder pid per `pg_blocking_pids` — observed BEFORE the release; evidence = pids + exact wait type/event + blocker containment ONLY (no raw pg_stat_activity text) |
| 2 | `plant-pending-canonical-author-only` | during the GATED pending window (first create held until these probes complete): author raw `m3.status`, foreign (ben) + reader (rae) raw `m3.status` on ana's command (parallel, tight bounds), SQL public-row counts, both UIs | author sees OWN pending phase + canonical `canvas:<uuid>`; foreign/reader get `m3.rejected {unavailable}` with EXACT keys {v,type,commandId,code} and NO uuid leak; conversations/nodes/node_flat/journal counts 0 while pending; both UIs show their own pending canonical id |
| 3 | `plant-pending-unclaimable-no-public-row` | REAL M1 socket claim on the PENDING canonical id at rev 0 (while the first reply is gated) | outcome `unavailable`; NO conversations row; NO audit row for the command — pending is not owner/claimable/public |
| 4 | `plant-overlap-distinct-uuids-effects` | release barrier; positive per-UUID conditions checked BEFORE the gate opens (both pending rows distinct, creates=1/lookups=0, exactly one reply held); gate opens; first job settles, second dispatches AFTER (worker ONE job at a time) and settles | two DISTINCT canonical lowercase UUIDs (first author may be EITHER); one job (attempts=1) + one stub create per uuid; zero lookups; effect recorded per uuid; conversations/nodes/node_flat exactly 1 per cid — **rev-M5: BORN owner=creator at rev 1 (decision-2 auto-claim), folded into this single record**; ONE `confirmed` audit 0→1 per command and ZERO `claimed` audits; the single `create` journal row per cid carries rev_before 0 / rev_after 1 / owner_after creator; forest head +2 (ONE bump per creation); both author UIs settle confirmed |
| 5 | `plant-autoclaim-first-visible-owner-rev1` | **rev-M5 NEW id.** right after both overlap confirmations: bounded virtualization-aware PAN in BEN's mounted window (same discipline as id 13: 2-row steps, each << BandRows=40, ≤6 steps, no fixed sleeps) until BOTH creation roots render; each root is then SELECTED and its LIVE owner badge read | ACTUAL first visibility in the live teammate UI: ana's root shows owner `ana` rev 1 and ben's root shows owner `ben` rev 1 (distinct creators; no rev-0 window ever exists) + SQL owner=creator rev 1 for both cids + **draft2: the FIRST PUBLISHED owner/rev of BOTH roots from the REAL initial projection/window updates** (passive per-page wire capture armed in setup BEFORE any submit: on BOTH creator windows the first-seen `canvas:` row already carries owner = creator at rev 1 — `freeSeen === 0`, NO transient free/unowned window; opened/chunk node records AND patch upsert/claim ops; restricted synthetic metadata only — row ids, actor names, rev strings, bounded counts) |
| 6 | `plant-timeout-lookup-same-uuid-confirmed` | stub RECORDS the create and GATES the ack (never released); worker action phase times out (10000 ms budget) | read-only lookup by the SAME uuid finds the recorded effect → Confirmed; ledger: creates=1, lookups=1, effect recorded; NO second create; author UI settles confirmed (folded into the single record). **rev-M5: the DELAYED lookup-reconciled confirmation lands the SAME auto-claim — owner=creator rev 1, confirmed audit 0→1, journal create 0→1 owner_after creator, NO `claimed` audit, receipts unchanged; the ORIGINAL requester is HELD (no implicit takeover/lease by worker/lookup/anyone)** |
| 7 | `plant-response-first-observer-post` | stub GATES the accept until the exact row+uuid is captured (R1: no missed instantaneous reply), then releases; ONLY THEN the real authenticated ingest POST (activity) on the confirmed cid | 204; `node_events` row materialized (bounded); **rev-M5: conversation owner=creator (ben) rev 1** (the earlier "owner NULL rev 0" acceptance is superseded; every other assertion preserved); ledger creates=1 lookups=0 effect=true; ordering proof: the release strictly precedes the POST |
| 8 | `plant-autoclaim-rev1-release-replay-reclaim` | **rev-M5 NEW id — REPLACES the obsolete `plant-claim-confirmed-rev0` (superset).** on ben's response-first creation: (1) the auto-claim record at confirmation; (2) EXPLICIT owner release by the owner at rev 1; (3) same-input replay under the ORIGINAL creation command id; (4) a FRESH claim by ANOTHER actor (ana) | (1) ONE `confirmed` audit 0→1, journal create 0→1 owner_after=ben, ZERO `claimed` audits, and NO receipt written by the auto-claim (receipts unchanged since scenario start); (2) outcome `released`, owner cleared rev 2, audit released 1→2; (3) `replayed=true` phase confirmed, owner stays cleared at rev 2, attempts unchanged, stub ledger FROZEN (no re-claim, no duplicate remote effect); (4) outcome `claimed` owner ana rev 3, audit claimed 2→3 — ordinary rules at the fresh revision; explicit release is the ONLY path off an owned revision |
| 9 | `plant-telemetry-preserves-rev-owner` | after all observer POSTs + the id-8 claim cycle | **rev-M5: the untouched (ana overlap) creation keeps its confirmation-time auto-claim state (owner `ana` / rev 1 — telemetry must not move it)**; receipts delta == EXACTLY the two explicit M1 commands of id 8 (ben release + ana reclaim) — the auto-claim and the replayed plant wrote NO receipt; audit kinds for the cid ⊆ {planted, confirmed} — telemetry never writes owner/claim_rev/receipts/claim audit |
| 10 | `plant-observer-first-history-after-confirm` | stub GATES the create; POST activity + `link` (child `session:synthetic-plant-child`, parent=canonical cid) + child activity + child tool error WHILE gated (exactly 4 events staged, 204); gate opens ONLY after the staged count is exact — the accept then confirms | zero public rows BEFORE confirm; AFTER: root history >=1 row AND child history >=1 row (bridge backfill), child nodes row under the root, raw-socket history >=1 row, **rev-M5: owner=creator (ana) rev 1** (staged early observer data confirms ONCE with the SAME auto-claim), ledger creates=1 lookups=0 effect=true |
| 11 | `plant-autoclaim-nonowner-denied-zero-effects` | **rev-M5 NEW id.** on ana's auto-claimed observer-first creation (owner ana rev 1): ben fresh claim at rev 1, ben release at rev 1, rae claim at rev 1 — all through real raw M1 sessions | ben → `alreadyClaimed` (no change); ben → `notOwner` (the M1 release family denial; the REAL M4 management denial is the NEW draft2 id 12 below); rae → `unavailable` WITHOUT owner disclosure; ZERO effects: owner/rev unchanged, NO new journal row, ZERO `claimed`/`released` audit rows beyond the confirmation-time auto-claim, stub ledger frozen |
| 12 | `plant-autoclaim-nonowner-manage-denied-m4` | **draft2 NEW id (coordinator directive; no skip).** on ana's auto-claimed observer-first creation (owner ana rev 1): ben (Manage grant) issues a REAL `m4.manage` archive on the cid at observedRev 1 through the guarded case's ACTUAL protocol controls (`connectM4` from `e2e/harness/guarded.mjs` — the same `m2:m3:m4:` negotiation and `m4.manage` frame shape; the case runs with `DF_M4_MANAGE=synthetic` via the main.mjs in-memory overlay; the announcement is store-based, so no other plant UI/protocol behavior changes; `DF_M4_EXPLAIN` stays OFF) | outcome `notOwner` at the CURRENT revision (guarded phase-2 precedent; the reply NEVER carries an owner identity); ZERO `manage_jobs` rows for the command; EXACTLY one new `notOwner` audit row; owner/rev/journal/stub-ledger FROZEN (zero effects); ben's NORMAL read access intact (authorized history read >= 1 row) |
| 13 | `plant-autoclaim-teammate-view-history` | **rev-M5 NEW id.** ben (worker, Read) and rae (read-only, Read) each read the full authorized history of the auto-claimed conversation over their own real sessions | both history reads >= 1 row (authorized teammate viewing intact — the auto-claim records OWNERSHIP ONLY, never grants or restricts beyond the normal rules); owner/rev/journal invariant across the reads |
| 14 | `plant-teammate-live-dom` | BEN's mounted window (different user from the ana-side creator), captured AFTER confirmation. R2: the forest is VIRTUALIZED (only viewport rows render as DOM rows) and the two overlap roots are the OLDEST creation roots, so the check PANs down in bounded 2-row steps (each << BandRows=40 → the window is never refetched) until both are in view | BOTH confirmed overlap roots render as real DOM rows (`[data-m2-id]` contains both canonical ids; bounded steps, no fixed sleeps) — actual browser projection via journal/patch convergence, not the author panel. VERIFIED passing in R2 |
| 15 | `plant-reader-no-choices-denied` | rae raw `m2:m3:` session (handshake order enforced) + rae mounted page | `m3.choices` == `[]`; fresh `m3.plant` and `m3.status` on ana's command → `m3.rejected {unavailable}` EXACT keys, no oak/gardener/canvas disclosure; private refusal receipt reserved; rae plant form VISUALLY hidden (R2: computed display/visibility/box, NOT the attribute alone — see PRODUCT DEFECT below). Currently FAILS on the visual-hidden leg due to the CSS defect; every protocol leg passes |
| 16 | `plant-unauthorized-refusal-receipt` | ana's own cookie: plant on `maple` (no membership) and on unregistered profile `synthetic-rogue` | both `m3.rejected {unavailable}`; two `creation_refusals` rows (the key is bound to this input forever); no creations rows; no stub effects; no workspace/profile/uuid disclosure in the frames |
| 17 | `plant-duplicate-identical-replayed` | identical input under ana's ORIGINAL command id (raw session, original cookie) | `m3.result` with `replayed=true`, phase confirmed, same canonical id; ONE audit confirmed for the command; attempts unchanged; ledger unchanged (no new job, no new effect) |
| 18 | `plant-duplicate-different-input-reuse` | SAME command id, different profile | `m3.rejected {commandIdReuse}` EXACT keys; no new rows; ledger unchanged |
| 19 | `plant-cross-family-command-reuse` | REAL M1 claim on `conv-oak-target` (Failed, free rev 7 — the seed's plain claimable target) reserving command id `plant-xfamily-claim-1`; then `m3.plant` under the SAME id | claim succeeds; plant → `m3.rejected {commandIdReuse}`; zero creations rows for the key — the (forest, actor, commandId) receipt space is shared across families |
| 20 | `plant-unknown-timeout-uncertain` | stub GATES the create ack (never released) AND stays silent on the lookup | terminal `uncertain` with reason `lookupUnresolved`; UI `[data-m3-state]=uncertain` + bounded non-empty reason; ledger creates=1 lookups=1 effect=true — visibly uncertain, never invented (UNCERTAIN is never claimed — decision-2 scope limit preserved) |
| 21 | `plant-terminal-no-public-visibility` | LATE observer: real authenticated POST to the uncertain cid; then M1 claim | POST 204 (staged ingest only); conversations/nodes/node_flat/journal ALL 0; claim `unavailable` — failed/uncertain are never public or claimable, even with late observer data |
| 22 | `plant-definite-refusal-failed` | stub GATES the refusal reply (`uuidMismatch`, test-injected fault; the default path still performs the §3 registration checks) until the exact row+uuid is captured, then releases | terminal `failed` with reason `uuidMismatch`; UI failed + exact reason; ledger creates=1, lookups=0 (definite → NO lookup), **effect=false + refused=true** (a refusal is NOT a remote effect); no public rows; a LATE observer POST after refusal stays 204-staged yet leaves the cid private (public rows 0) and unclaimable (FAILED is never claimed — decision-2 scope limit preserved) |
| 23 | `plant-crash-after-remote-success-recovery` | stub RECORDS the create + GATES the ack; ALL preconditions verified BEFORE signaling: dispatched row (attempts=1, still pending), author UI pending for the EXACT uuid, stub effect recorded for the same uuid, creates=1, lookups=0, reply still gated (no response), zero public rows, first mutation count=1 (frame probe armed before submit); SIGKILL ONLY the owned exact Java child (bounded, exit-event verified); restart SAME classes/SAME origin+port/SAME DB/SAME stub | startup recovery tick reconciles by UUID via the read-only lookup → Confirmed; ledger creates stays 1 (NEVER a second create), lookups>=1. **rev-M5: the recovery confirms EXACTLY ONCE with the SAME auto-claim — owner=creator rev 1, audit 0→1, journal create 0→1 owner_after creator; the ORIGINAL requester is HELD across the restart (no implicit takeover/lease)**. If any precondition is unmet: the ids are recorded failed ONCE and the crash NEVER happens (fail-closed) |
| 24 | `plant-crash-sql-unique-effects` | same scenario, SQL | audit planted=1 + confirmed=1 (total 2) for the command — **rev-M5: the confirmed audit carries 0→1 and ZERO `claimed` audits exist**; journal create=1 for the cid **carrying rev_before 0 / rev_after 1 / owner_after creator**; conversations=1; forest head advances EXACTLY +1 across the crash/recovery — confirmation happened exactly once |
| 25 | `plant-crash-ui-settles-after-restart` | same scenario, after recovery (R1 new id) | the author UI settles on the terminal EXACT id (`[data-m3-state]=confirmed` + `[data-m3-conversation-id]=canvas:<uuid>`); a post-restart `m3.status` poll for the SAME commandId (frame probe); `m3.plant` count for that commandId stays 1 — NO blind resubmit; a confirmed `m3.result` frame observed |
| 26 | `plant-effect-ledger-exact` | end of case | EXACT totals: creates=8 (overlap 2 + timeout 1 + response-first 1 + observer-first 1 + unknown 1 + refusal 1 + crash 1), lookups=3 (timeout found + unknown silent attempt + crash-recovery found), protocol violations=0, EVERY uuid has creates=1, effect=true on every ACCEPTED create, effect=false+refused on the ONE definite refusal, positive per-uuid binding (ana→gardener, ben→scout) — anti-vacuity with exact counts; no replay effects (the id-8 replay and every M1 claim/release command in the rev-M5 cycle touch NO stub effect) |

## 5. Decisions (recorded, not invented)

1. **Overlap proof mechanism (R1-exact).** The assignment demands proof of ACTUAL overlap
   via a test-only independent PG holder on the TOPOLOGY advisory lock, with two exact store
   backend locks observed blocked BEFORE release. `PgStore.lockTopology` takes
   `pg_advisory_xact_lock(hashtext('darkforest-topology'), hashtext(forest))` in plant
   (after the per-command key), settle and topology mutations. The holder therefore takes
   the SESSION-level lock with the SAME two-argument expression (computed in SQL, never
   duplicated in JS) from an independent psql session; the holder pid is captured from that
   exact child's stdout and the granted lock row is asserted EXACT (locktype=advisory,
   granted, objsubid=2 — the two-argument form — classid/objid = the hashtext keys, pid
   exact). The blocked-backends predicate is an EXACT pg_locks join (locktype=advisory,
   NOT granted, objsubid=2, classid/objid = the hashtext keys) + `pg_blocking_pids`
   containment of the holder pid, requiring EXACTLY two simultaneously-waiting pids.
   Evidence = pids + exact wait type/event + blocker containment ONLY — never raw
   pg_stat_activity text. No sleeps, no repeated submits, no DDL (the M1 claim-race
   trigger barrier is untouched and unused here). The claim fast path does NOT take the
   topology lock, so the barrier cannot collide with unrelated M1/M2 activity.
2. **Command-id correlation for UI submits.** The browser mints command ids internally;
   the case correlates via SQL (`creations` row for the actor with `phase='pending'`,
   ordered `planted_at DESC LIMIT 1` — sequential scenarios guarantee at most one per
   actor at a time) and via the author-only DOM canonical id. Raw probes use fixed,
   collision-free synthetic command ids.
3. **Pending-window race control (R1: deterministic gates).** The author-only and
   pending-claim probes must run while the create is still in flight. The FIRST create
   reply is HELD by a stub manual gate (the effect is recorded, the ack is not); the
   harness waits for the first dispatch + the gate to be holding, runs the privacy/claim
   probes in PARALLEL (tight bounds: 5 s handshake / 5 s request — together well inside
   the 10000 ms canvas budget), checks the positive per-UUID ledger/SQL conditions, and
   ONLY THEN opens the gate. The worker processes ONE job at a time: the second creation
   stays QUEUED while the first reply is held (never waited on); the first author may be
   EITHER. The same gate pattern covers refusal and response-first (hold until the exact
   row+uuid is captured, then release — no missed instantaneous replies). No fixed delays,
   no retry masking: a probe that observes the wrong phase FAILS the id.
4. **Observer-first confirmation path (R1: gate-then-accept).** The create reply is HELD;
   the real authenticated POST events (matching UUID + linked child) land while the stub
   holds; the gate opens ONLY after the staged count is exact — the ACCEPTED reply then
   confirms ("confirm it once, whichever response arrived first" — rewrite-plan §3 /
   m3-creation.md §5). Early observer events are staged against the reservation (the V7
   pre-reservation guard blocks early materialization; the confirm-time bridge backfill
   materializes history). Ledger: creates=1, lookups=0 (the ambiguous timeout→lookup path
   is covered separately by the timeout/unknown scenarios). The POST events use E's frozen
   `postIngest` shapes (activity / link / tool error; canonical ids).
5. **Definite-refusal fault injection.** The store's plant validation (registered
   workspace/profiles + per-actor grants) accepts exactly the same set the stub's
   registration checks accept, so a stub-side definite refusal cannot be reached through
   legitimate input. The refusal code (`uuidMismatch`) is therefore TEST-INJECTED for one
   specific create via a stub directive; the stub still performs the §3 registration
   checks on EVERY create, and the injection is recorded in the ledger evidence. This is
   fault injection in the test harness (runbook "Drive": "Keep fault injection in the test
   harness"), not a production hook.
6. **Crash targeting.** `ServerProcess.crash()` SIGKILLs the run-owned child pid ONLY
   (`child.kill()` on a `detached:false` child — no process group, no other pid). The stub
   is in-process and survives by construction; `stub.assertAlive()` proves it around the
   crash/restart. Restart reuses the SAME classpath, bound port, DB and stub; recovery is
   the worker's startup tick (deadline 0) → `abandoned` → lookup-only → settle CAS — no
   re-create is possible by construction (takeWork only dequeues `queued`; the row is
   `dispatched`), and the ledger proves it (creates stays 1).
7. **Effect-ledger arithmetic (R1).** Expected creates=8 / lookups=3 are derived from the
   scenario table (id 22) and asserted EXACTLY at case end, together with per-uuid
   creates=1, effect=true on every ACCEPTED create, effect=false+refused on the ONE
   definite refusal, positive per-uuid binding (ana→gardener, ben→scout), and zero protocol
   violations — positive anti-vacuity (a silently skipped scenario changes the totals and
   fails). A refusal records NO remote effect (effect=false) and its uuid is never
   "found" by a lookup.
8. **Teammate DOM proof.** `plant-teammate-live-dom` reads BEN's mounted window rows
   (`[data-m2-id]`) for BOTH overlap roots (one authored by ana) — real browser projection
   via journal/patch convergence; the author plant panel is never used as the projection
   proof. R2: the forest is VIRTUALIZED (`ForestApp` renders only `range.visible` rows as
   cards), so a fresh TOP viewport (~5 rows) may not show BOTH overlap roots — they are the
   OLDEST creation roots (the last of the creation group in birth-DESC DFS order). The check
   therefore PANs down in bounded 2-row steps (`dragPanRows`, each << `BandRows=40` so the
   window is NEVER refetched, `settleCamera` between steps, ≤6 steps, no fixed sleeps) until
   both canonical ids are in view. VERIFIED passing in R2 (seed 21627).
9. **Ingest integration (E's case).** The dispatcher generates `producerToken` once per
   run (`crypto.randomBytes(32).toString("hex")`) IN MEMORY; the SAME value goes to the
   server as `DF_INGEST_TOKEN` (allowlisted overlay) and to `runIngestCase`/`runPlantCase`
   as a parameter. It is never in argv, files, console or recorded details. E's module is
   imported read-only; `runIngestCase({server, pg, browser, contexts, recorder, repoRoot,
   producerToken})` matches E's frozen signature exactly; contexts are closed by the
   dispatcher (E's documented convention). `python3` remains a suite prerequisite
   (characterization/run.sh check; nothing installed here).
10. **Attestation module mapping.** E's 46 ids are recorded in `ingest.mjs` (frozen), and
    the plant ids in `plant.mjs`; the old `main.mjs`-only literal check would have failed
    both. The attestation now maps case → module (`CASE_MODULE`) and checks the union, plus
    duplicate-id rejection and module-existence. The three-source name agreement
    (CASES_ALL == coverage keys == main.mjs CASES) is preserved.
11. **Suite budgets (R1).** Suite timeout unchanged (300 s default; watchdog +30 s). The
    canvas-phase budget is 10000 ms: the gated overlap window (probes in parallel, ~1-3 s
    typical) and the crash window (~1 s of preconditions after dispatch) fit inside it;
    the timeout scenario settles at ~11 s and the unknown scenario at ~21 s (two phase
    timeouts). All waits bounded over observable state; estimated case runtime ~130-150 s.
12. **Record-once verdicts (R1).** Every evidence id is recorded EXACTLY ONCE: UI-settle
    waits fold into the id's verdict BEFORE the single record (overlap, timeout); the
    crash UI settle has its OWN id (21); failure paths record the same id once with a
    record-once guard (reader/unauth/duplicate/cross-family) and never re-record.
13. **Evidence sanitization (R1).** Recorded details carry synthetic facts ONLY: ids,
    counts, enum codes, error CLASS names (+ numeric rc / protocol code when enum-safe).
    Raw psql stderr, pg_stat_activity rows, Playwright dumps, frame payloads, nonces and
    cookies are NEVER recorded; pg.mjs attaches an additive enum-safe `safeDetail` and
    synthetic-error markers so record boundaries can stay strict without losing diagnosability.
14. **Cookie budget (R1).** Synthetic cookies are logged in ONCE per actor (case-level
    cache): the server's test-session per-peer budget is 20 burst / 20 per 60 s sustained
    (server/RateLimiter.scala); the case now performs exactly 3 logins total.
15. **Handshake order enforcement (R1).** Every raw M3 session asserts the server's actual
    emission order (WsSession.sendHello): welcome < m2.supported < m3.choices, and NO
    m3.result/m3.rejected before m3.choices — a violation fails closed with a synthetic message.
12. **No production hooks.** Nothing outside `e2e/**` was touched; the server stub
    selection uses the EXISTING `DF_M3_FAKE_CANVAS_*` env contract (server/m3-outbox.md §5);
    the topology barrier uses the EXISTING lock namespace; the crash uses the EXISTING
    process lifecycle.
13. **rev-M5 decision-2 revalidation (M5-M, static draft).** The auto-claim assertions
    ride the EXISTING deterministic machinery only: no new stub directives, no new
    barriers, no fixed delays, no loosened bounds. The new M1 claim/release probes use
    the SAME raw-session helpers and fixed collision-free synthetic command ids
    (`plg-m5-*`); the release/replay/reclaim cycle runs INSIDE the existing S3/S4
    scenario blocks and folds into single record-once verdicts. The effect-ledger
    arithmetic (creates=8 / lookups=3) is UNCHANGED: the id-8 replay reserves no new
    job and the M1 claim/release commands touch no Canvas effect. The receipts-delta
    arithmetic in id 9 counts EXACTLY the two explicit M1 state-change commands of
    id 8 (a denial/conflict would also reserve a receipt — none runs before id 9).
14. **rev-M5/draft2 management denial — SUPERSEDED by the coordinator directive.**
    Draft1 exercised "nonowner management denial" through the M1 release family
    (`notOwner`) and the reader's grant denial (`unavailable`) only, treating the
    M4 management surface as the guarded case's frozen territory. **Draft2:
    the M4 surface IS exercised for real** — id 12
    (`plant-autoclaim-nonowner-manage-denied-m4`) issues an actual `m4.manage`
    archive by ben (Manage grant) on ana's auto-claimed creation through the
    guarded case's ACTUAL protocol controls (`connectM4` from
    `e2e/harness/guarded.mjs`; the guarded case's own frozen territory is NOT
    re-run — only its exported client helper and frame shape are reused). The
    plant case runs with `DF_M4_MANAGE=synthetic` (main.mjs in-memory overlay;
    `DF_M4_EXPLAIN` stays OFF — the id needs the manage family only). The
    `m4.capabilities` announcement is store-based (`WsSession`: `m2:m3:m4:`
    prefix + both stores implemented) and the plant app already negotiated it
    before draft2 — the switch changes NO other plant UI/protocol behavior; it
    only makes `m4.manage` ACTIONABLE so the notOwner verdict is the REAL one.
    The M1 release-family denial (id 11) is PRESERVED verbatim alongside.
15. **draft2 first-published wire capture.** The strengthened first-visible id
    captures the FIRST SEEN row of every `canvas:` root from the REAL initial
    projection/window updates (opened/chunk node records AND patch
    upsert/claim ops — `wire/M2Protocol.scala` shapes) on BOTH creator
    windows, armed via `addInitScript` + reload BEFORE any submit (the same
    installation discipline as the R1 M3 frame probe). Restricted synthetic
    metadata ONLY (`canvas:<uuid>` row ids, actor names, rev strings, bounded
    counters ≤ 512) — never payloads, never cookies, never nonces. The
    contract: the first published record ALREADY carries owner = creator at
    rev 1 (`freeSeen === 0`) — NO transient free/unowned window. DOM badge
    and SQL evidence are KEPT (the capture is additive, never a replacement).

## 6. Integration points

* `e2e/run`: CASES_ALL += plant, ingest; attestation CASE_MODULE + duplicate rejection.
* `e2e/harness/main.mjs`: CASES += plant, ingest; imports `runIngestCase` (E, frozen) and
  `runPlantCase`/`startPlantStub`; per-run in-memory `producerToken` + stub nonce; per-case
  allowlisted `extraEnv`; stub started BEFORE the JVM for plant; stub closed in the case
  finally, the watchdog and the crash handler.
* `e2e/harness/server.mjs`: `extraEnv` (allowlisted, validated) + `crash()`.
* `e2e/harness/pg.mjs`: `openTopologyHolder` / `topologyHolderPid` (additive; M1 barrier
  untouched).
* `e2e/coverage.json`: version 3; `ingest` = EXACTLY E's 46 ids; `plant` = 21 ids; all 88
  M1/M2 ids preserved verbatim; note documents the addition.
* Downstream consumers: `aggregate.mjs`/`report.mjs` enforcement and JUnit output are
  unchanged and automatically cover the new cases (requested-case scoping preserved).

## 7. Known risks / findings (honest accounting — updated for the M3-I-R2 live runs)

1. **Execution history**: the two static slots executed NOTHING; the M3-I-R2 build/e2e slot
   ran the case for real (seed 21627): `ingest` PASSED (46/46, rc=0) and `plant` was run
   three times — initial (3 harness failures), rerun-1 (1 harness failure; the formVis
   diagnostic then EXPOSED the CSS product defect), rerun-2 (21/22 pass; `plant-teammate-
   live-dom` VERIFIED passing after the virtualization-aware PAN fix; `plant-reader-no-
   choices-denied` correctly FAILS on the CSS product defect). Every fix preserved all
   assertions (no weakening, no skips, no broad retries); each failure stayed diagnostic.
2. **Unrun dependencies** (expected; the case fails loudly, never silently): the M3 server
   session integration (H), the outbox worker + loopback adapter (D), the creation store
   (B), the wire/browser plant surface (G), the ingest writer/bridge (A/C/F) — all were
   authored static-first in this workspace; any signature/behavior drift fails the case
   fail-closed.
3. **Blocked-backend predicate shape (R1-exact)**: the predicate is an EXACT pg_locks join
   (waiting, non-granted advisory request in PgStore's topology namespace, objsubid=2) +
   pg_blocking_pids containment — no statement-text regex at all. If the live run shows a
   different wait-event spelling for advisory waits, only the RECORDED wait-type/event
   strings change; the predicate and containment stay exact. The holder's own lock row is
   asserted exact (classid/objid/objsubid/granted/pid) before the barrier is used.
4. **Pending-window timing (R1: gated)**: the gate holds the first reply until the parallel
   probes complete; the only race is the 10000 ms canvas budget firing mid-probe on a
   pathologically slow host (then the worker reconciles via lookup and the probe fails —
   recorded, never retried away). Typical probe time is ~1-3 s over loopback.
5. **Crash-window timing (R1)**: the crash must land after dispatch observation + all
   preconditions (~1-2 s after submit) and before the 10000 ms action timeout — a ~8 s
   margin. Precondition misses fail the ids closed and NEVER signal the child.
6. **R2 syntax/behavior status**: the R1 revision was never syntax-checked in its authoring
   slot; the R2 slot ran `node --check` on every edited `.mjs` (all pass) and executed the
   case live. The live runs are the authoritative syntax/behavior check and have now been
   done (ingest pass; plant 21/22 with one product-defect failure).
11. **PRODUCT DEFECT (browser CSS — reassignment, NOT worked around)**: `browser/web/
    style.css` `.control.plant { display: flex }` (author origin) always overrides the UA
    stylesheet's `[hidden] { display: none }`, so the plant control's `hidden` attribute —
    which the state machine sets correctly when the actor has no authorized choices — does
    NOT fold the control. An unauthorized reader (rae: Read-only) VISUALLY SEES the empty
    plant form (observed: `hiddenAttr=true` but computed `display:flex`, box `155x86`),
    violating `browser/m3-contract.md` §5 ("Hidden (`hidden` attribute) until authorized").
    The same override affects `.plant .plant-options { display: flex }` (the profiles row's
    own `hidden` binding). `plant-reader-no-choices-denied` asserts VISUAL non-rendering
    (computed display/visibility/box — never the attribute alone, so a set-but-CSS-visible
    form is caught, not masked) and correctly FAILS on this leg; the case is blocked on it
    pending a browser-owner fix (e.g. scoping the display rule to `:not([hidden])`). This
    is a product file outside `e2e/**` ownership — NOT edited here.
7. **Stub duplicate-key scan** is a bounded raw-line occurrence check (synthetic inputs);
   the JVM never emits duplicate keys — the scan is defensive parity, not a security claim.
8. **The refusal-code injection** (decision 5) is the one place where the stub answers
   outside its registration-check default; it is explicit, recorded in the evidence detail
   and bounded to one create.
9. **Python prerequisite** for the ingest case (`python3` on PATH) is unchanged from E's
   published contract; nothing was installed here.
10. **Seed interplay**: the cross-family scenario claims `conv-oak-target` (the M1 target)
   as ana — harmless in THIS case (no other scenario claims it), recorded here so a future
   shared-fixture change is visible. **rev-M5**: the obsolete rev-0 claim is gone; the
   id-8 cycle claims/releases ONLY ben's own confirmed creation (ana's fresh claim at
   rev 2) — never a seeded conversation.
15. **rev-M5 unrun dependencies (expected; the case fails loudly, never silently):**
   the draft was authored STATICALLY against the CURRENT checkout (`CreationAutoClaim`
   in `core/`, the PgStore `confirmCreationPG` auto-claim writes, K's in-flight work).
   L2 (the exclusive build/test owner) is ACTIVE: no live run, no syntax-level
   execution of the case, and NO landing happened in this slot. Any drift between the
   draft and the tree at landing time is detectable via the recorded source SHA
   manifest in `target/verification/m5-M-draft2/MANIFEST.md` (targeted re-edits only;
   the draft2 SHA re-verification PASSED — all six source files match the
   draft1 §3 manifest, no drift).
   Known live-run risks: (a) the receipts-delta arithmetic in id 9 assumes M1
   state-change commands reserve exactly one receipt each and denials/replays none
   before the measurement point (verified against the claim-race receipt precedent,
   but NOT yet executed); (b) the id-5 live-badge PAN reuses the R2-verified bounded
   pan discipline but runs EARLIER in the scenario order than the R2-verified
   teammate check; (c) `plant-reader-no-choices-denied` still carries the open CSS
   product-defect failure (reassignment, not worked around — §7 item 11);
   (d) **draft2**: the id-12 `m4.manage` denial assumes the guarded phase-2
   precedent holds on a CONFIRMED-CREATION cid (notOwner at the current rev,
   zero jobs, one notOwner audit — verified against `e2e/harness/guarded.mjs`
   phase 2 on a seeded conversation, NOT yet executed on a creation cid);
   (e) **draft2**: the first-published wire capture assumes the creation root
   reaches both windows as an opened/chunk node record or a patch upsert/claim
   op carrying the claim badge (verified against `wire/M2Protocol.scala`
   encoders; the newest-first TOP window includes the fresh roots, but the
   exact frame type is NOT yet executed).

## 8. Ownership / touched paths (this slot)

- NEW: `e2e/harness/plant.mjs`, `e2e/m3-plant.md`.
- EDITED (owned integration surface): `e2e/harness/main.mjs`, `e2e/harness/server.mjs`,
  `e2e/harness/pg.mjs`, `e2e/run`, `e2e/coverage.json`.
- READ-ONLY (not modified): `e2e/harness/{ingest.mjs,synthetic-reporter.py,m2.mjs,browser.mjs,
  wsclient.mjs,report.mjs,aggregate.mjs}`, `e2e/m3-ingest.md`, all contract/spec docs,
  V7/V8 SQL, PgStore/Policy/M3Session/ForestApp sources, M1/M2 case code.
- NOT touched: E's frozen files, any M1/M2 case or fixture, non-e2e paths, git state.
  No staging/commit/clean/branch changes; no installs; no node_modules/generated artifacts.