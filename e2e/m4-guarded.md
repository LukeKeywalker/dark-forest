# e2e/m4-guarded.md — M4 `guarded` e2e case (M4-G1 worker, Pi-Base-Local Qwen4)

> **Status: PUBLISHED (authored, STATIC-ONLY slot — nothing compiled, built,
> executed or containerized; not even `node --check` or a module import was run.
> The first live run belongs to the coordinator's authorized build/e2e slot).**
> Owned paths: `e2e/harness/guarded.mjs`, this file. No shared file,
> registration, inventory entry or other worker's tree was touched.
> Behavior sources (source-only reading, synthetic only):
> `docs/dark-forest-{rewrite,e2e}.md` (the `access`/`legacy` rows and the
> claim policy), `server/m4-contract.md` (guard stack, purge axes, worker,
> §10 held-queue cancellation plan), `browser/m4-jobs.md` (§2/§3/§4 flows +
> §8 selector inventory), `wire/m4-contract.md` (§1–§4 frames),
> `postgres/src/main/resources/migrations/V9__management.sql` (durable tables),
> `core/src/main/scala/darkforest/core/{Management,Decision,Model}.scala`
> (closed outcome vocabulary, in-flight fold, my-claim rules),
> `postgres/.../PgStore.scala` (takeManageWork guard recheck, settle CAS,
> key-space conflicts, receipt replay re-authorisation),
> `e2e/contract.md` + `e2e/{m3-ingest,m3-plant,m4-legacy}.md` (harness
> conventions), `e2e/harness/{browser,m2,pg,server,wsclient,ingest,report}.mjs`
> (imports/exports reused, never modified).
> **No real data, state, logs, env files, keys or credentials were used or are
> reachable. No delegating. No build/sbt/test/check script, service or
> container was run in this slot.**

---

## 1. What this case proves

A REAL Playwright functional case against the OPTIMIZED app bundle served by
the real Scala server with **BOTH M4 synthetic switches enabled**
(`DF_M4_MANAGE=synthetic`, `DF_M4_EXPLAIN=synthetic` — dispatcher/server.mjs
relay, §relay). It is COMPLEMENTARY to the frozen inventories: `claim-lifetime`
owns the claim/reclaim lifecycle, `access` owns origin/spoof/reader basics,
`plant` owns creation, `legacy` owns parity/filters/no-auto-explanation. The
`guarded` case owns the M4 guarded surface end to end on ONE run-owned stack
(real browser + WebSocket + server + PG + the app-scoped synthetic worker):

1. **Guard refusals** — non-owner management of the owner's rev-8 target
   (`notOwner`, zero job/effect/claim movement), a spoofed `actor` key (strict
   frame-boundary refusal + close), a foreign-workspace target (closed
   per-target `unavailable`, never an owner identity), and the REAL synthetic
   observer credential refused on the WebSocket while staying valid for
   `POST /ingest` (producer credentials stay separate).
2. **QUEUED authorization recheck** with honest deterministic sync (§sync):
   app stop → explicit queued-job SQL fixture → real Manage-grant loss during
   downtime → restart → the worker's dequeue guard recheck CANCELS the job
   (`cancelled`/`accessRevoked`, `dispatched_at IS NULL`, zero effects) while
   the claim SURVIVES the restart (explicit owner lifetime). "Waiting at
   submit" is NOT queued — the fixture row IS the queued durable job.
3. **Dispatched in-flight release rejection** — a dispatched-job fixture makes
   the claim family answer `Blocked` for the owner's own Release (transfers
   block while dispatched work is unresolved); cleanup returns the fixture to
   a terminal state.
4. **Real guarded multi Archive/Delete** through the mounted UI (pins →
   explicit review with the exact captured revisions → ONE confirm): ordered
   per-target statuses `queued → applied`; stale pin → `conflict` with the
   FRESH revision and the change-back as an EXPLICIT new command; idempotent
   replay of the exact delete command (`replayed`; the M4-C3 applied-delete
   receipt exception discloses ONLY the original accepted result + applied
   jobState to the owner; zero new jobs); NO
   cross-owner cascade (ben's sibling and ana's other claims untouched);
   applied archive HIDES the live projection + denies history + PRESERVES the
   owner revision; the delete tombstone stays TERMINAL under replay and fresh
   archive/delete.
5. **My claims** — self-only minimal rows (active + archived; deleted never
   disclosed; no owner key), other actors see nothing of ana's; the archived
   row is releasable through the REAL `[data-action="claim-release"]` button
   (M1 claim path + receipt tracking) and then leaves the page.
6. **Synthetic on-demand explanation** — request-only (zero
   `explanation_jobs` before the explicit click, zero sent `m4.explain` tags),
   the REAL history-explain seam drives it, the report is BOUNDED (piecewise +
   total) and scoped (opaque seq evidence only); a wrong user looking up
   another actor's command gets the GENERIC closed `unavailable` carrying
   NOTHING; an unauthorized conversation refuses closed.
7. **Disabled capabilities hidden/refused** — grant-level: rae
   (`manageGranted=false`) never renders the manage sections and a raw manage
   command answers closed with zero jobs; config-level: the §relay negative
   control (switches removed → `disabled` refusals BEFORE any store call, zero
   reservations, the command key stays free).
8. **Live Read revocation of a populated peer tab** — the scoped grant DELETE
   purges cards/counts/history/badges/GL and the receipt/status axes, denies
   direct raw reads/writes, and leaks nothing after the mark.

20 evidence ids (`M4_GUARDED_EVIDENCE_IDS`, execution order; every id recorded
by a LITERAL `Recorder.record` call — the `e2e/run` attestation convention).

## 2. Fixed synthetic fixture (deterministic; canonical lowercase UUIDs)

Forest `main`; T0 = `1700000000`. Event ids carry the `grd-` prefix and must
NEVER appear in any wire frame, DOM text or history data (raw-producer-id
non-disclosure). Leak marker `SYNTHETIC-GUARD-LEAK-3f8a` (inside the tool
error transcript) must never reach wire/DOM.

| Node | Role |
|---|---|
| `conv-oak-target` (seeded) | free rev 7 → claimed by **ana** 7→8 (real M1 path) — the non-owner target |
| `canvas:a1b2c3d4-…` ROOT_ARCH1 (+ `session:synthetic-guard-arch1child`) | ana-owned archive target A (UI batch; archived-release phase) |
| `canvas:b2c3d4e5-…` ROOT_ARCH2 | ana-owned archive target B (UI batch) |
| `canvas:c3d4e5f6-…` ROOT_HOLD | ana-owned — the QUEUED + in-flight fixture target (survives the restart claim) |
| `canvas:d4e5f6a7-…` ROOT_DELETE | ana-owned delete target (tombstone + replay) |
| `canvas:e5f6a7b8-…` ROOT_STALE | ana-owned stale/change-back target |
| `canvas:f6a7b8c9-…` ROOT_FAIL + `session:synthetic-guard-diag` | explanation root + approved diagnostic child (tool error / failed outcome / diagnostic) |
| `canvas:a7b8c9d0-…` ROOT_SIB | **ben**-owned sibling (cascade check + peer claims) |
| `conv-maple-1` (seeded) | unauthorized maple conversation (foreign-workspace + explain refusals) |

All fixture rows enter ONLY through the real producer path — `postIngest` on
the mounted `/dark-forest/ingest` (204-truly-empty enforced). Ownership is
established ONLY through real M1 claim frames. Seeded ana/ben/rae oak grants:
workers Read/Claim/Plant/Manage, rae Read-only (V9 widened CHECK).

## 3. DML inventory (§dml — the ONLY SQL mutations; disposable fixture DB)

PgHarness is otherwise READ-ONLY (counts/booleans/rows over safe predicates —
never raw JSON in evidence). The five scoped synthetic DML groups:

1. `INSERT INTO manage_jobs …` — TWO test-owned fixture rows: the QUEUED job
   (`grd-qf-1`, phase 6) and the DISPATCHED job (`grd-if-1`, phase 7;
   `dispatched_at` far in the FUTURE so the read-only abandoned-recovery pass
   can never lookup-settle it mid-phase).
2. `UPDATE manage_jobs SET state='cancelled', reason='e2e-fixture-cleanup' …`
   — the phase-7 fixture's terminal cleanup (`state IN ('dispatched',
   'uncertain')` guard).
3. `DELETE FROM membership_grants … actor_id='ana' AND permission='Manage'`
   — the phase-6 real revocation (during downtime).
4. `INSERT INTO membership_grants … 'ana','oak','Manage'` — the phase-6
   grant RESTORE (fixture discipline: every revoke is paired).
5. `DELETE FROM membership_grants … actor_id='ben'` — the phase-20 full Read
   revocation of the peer tab.

All rows/actors are synthetic; the database is the run-owned disposable
lifecycle instance (`tools/engine/pg-lifecycle.sh`).

## 4. Synchronization rules (§sync — no sleep-only positives)

- **Queued recheck (phase 6):** the app is STOPPED FIRST, then the queued-job
  fixture is prepared — no worker poll (250 ms) can race between the fixture
  insert and the revocation (a live take would dispatch the job and destroy
  the queued scenario). Revocation COMMITs during the downtime; the restart
  then lets the store's dequeue guard recheck CANCEL the job. Every wait is a
  bounded poll over OBSERVABLE durable state (`manage_jobs.state/reason/
  dispatched_at`, `managed_state`, `audit`, `conversations`).
- **In-flight (phase 7):** the dispatched fixture is immune to recovery by
  construction (future `dispatched_at`); the blocked Release is an immediate
  observable result frame — no timing assumption.
- **Worker settles** (UI archive, stale change-back, delete): bounded polls
  (500 ms) over `manage_jobs.state` / `managed_state` / DOM job rows — the
  driver's 2 s status cadence is a poll bound, never a fixed sleep.
- **Revocation purge (phase 20):** the search input is filled to force a fresh
  watch generation (the server re-authorizes the subscription promptly — a
  pure grant delete may not wake the head-based poller); the assertions are
  the converged DOM/GL/SQL state, bounded.
- A non-converging condition records FAILED (fail-closed; every evidence id
  is always executed). Phase 6 additionally records FAILED instead of throwing
  on its bounded timeout, so phases 7–20 still run.

## 5. Relay contract (§relay — integration points, NOT this worker's files)

1. **Dispatcher env (server.mjs relay — REQUIRED):** `EXTRA_ENV_ALLOWLIST`
   gains `DF_M4_MANAGE` / `DF_M4_EXPLAIN` (both must equal `"synthetic"`;
   fail-closed otherwise); `main.mjs`: `needsToken` gains `"guarded"` and the
   overlay gains `DF_INGEST_TOKEN=producerToken`, `DF_M4_MANAGE="synthetic"`,
   `DF_M4_EXPLAIN="synthetic"` (in memory only — never argv/file/recorded).
   The main run must NOT set `DF_M4_NOW_SECONDS`.
2. **`ServerProcess.restartWithExtraEnv(overlayOrNull)` — REQUIRED for id 19
   (phase 19 only):** merge the overlay into the spawn env
   (`{...baseEnv, DF_PORT, ...overlay}`), restart on the SAME classes/port/DB;
   `null` restores the base overlay. **Additive relay requirement:** the
   overlay keys `DF_M4_MANAGE`/`DF_M4_EXPLAIN` accept `""` (empty string)
   meaning REMOVE the key from the merged env (the current allowlist rejects
   empty values — the next worker's integration must extend validation
   accordingly). WITHOUT the method, id `guarded-config-disabled-refusals`
   records FAILED with the exact gap and the case CONTINUES (never a skip,
   never a waiver; the run still fails coverage — fail-closed).
3. **Dispatch:** add `"guarded"` to `CASES` in `main.mjs` and call
   `runGuardedCase({ server, pg, browser, contexts, recorder, repoRoot,
   producerToken })` (import from `./guarded.mjs`; signature parity with
   `runLegacyCase`; `repoRoot` accepted, unused — no child process).
4. **Coverage:** add `"guarded": [...]` to `e2e/coverage.json` with EXACTLY
   the 20 ids of `M4_GUARDED_EVIDENCE_IDS` (exported, execution order); add
   `"guarded": "e2e/harness/guarded.mjs"` to the `e2e/run` attestation's
   `CASE_MODULE` map and `"guarded"` to `CASES_ALL` (canonical name).
5. **Timeout:** recommend `--case-timeout 420` for `guarded` runs (the default
   300 s is tight): three server restarts (phases 6/19, ~10–20 s each), three
   bounded UI waits (45 s + 30 s + 15 s), worker-settle polls and ~20 protocol
   rounds; the observed-bound sum is ~250 s.

## 6. Evidence matrix (20 ids; EXACTLY `M4_GUARDED_EVIDENCE_IDS`)

| # | id | arrange/act | required observation |
|---|---|---|---|
| 1 | `guarded-fixture-baseline` | 12-event batch via `/dark-forest/ingest` + 7 real M1 claims | all 204; TARGET=ana@8, HOLD=ana@1, SIB=ben@1; oak conversations ≥7; diagnostic child projected; head baseline |
| 2 | `guarded-nonowner-manage-denied` | ben raw `m4.manage` on ana's TARGET@8 | `notOwner("8")`, no owner identity in the reply; zero jobs; no managed_state; TARGET untouched; exactly one `notOwner` audit row |
| 3 | `guarded-spoofed-actor-refused` | injected `actor:"ana"` key on `m4.manage` | refuse `badRequest` + close; zero manage_jobs/receipts; TARGET untouched |
| 4 | `guarded-foreign-workspace-denied` | ana manages `conv-maple-1` | per-target closed `unavailable` (no revision/jobState); no owner/actor/revision text; zero jobs; no managed_state |
| 5 | `guarded-observer-ws-credential-rejected` | WS with the REAL ingest Bearer token, no session cookie | refuse `unauthenticated` (or HTTP ≥400); the SAME token on `/dark-forest/ingest` still 204 (exact duplicate inert); ARCH2 untouched |
| 6 | `guarded-queued-recheck-cancelled` | §sync phase 6 | fixture queued; stop+revoke+restart → `cancelled`/`accessRevoked`, `dispatched_at IS NULL`, zero dispatched effects, zero managed_state; claim SURVIVED (ana@1); one `cancelled` audit; restore → caps `manageGranted=true` |
| 7 | `guarded-inflight-dispatched-blocked` | dispatched-job fixture on HOLD; ana's own Release@1 | result `blocked`; owner/rev unchanged; fixture cleaned terminal |
| 8 | `guarded-ui-multi-archive` | 2 pins → review (exact rev '1') → ONE confirm (mounted UI) | both `[data-m4-job-target]` reach `applied`; manage_jobs applied ×2; managed_state archived ×2; owner/rev preserved; ≥2 audit rows (queued+applied) |
| 9 | `guarded-applied-hide-preserve-owner` | raw window + history reads; mounted DOM | ARCH1/ARCH2/child hidden from the projection (raw rows + DOM); ARCH1 history denied (0 rows); owner/rev PRESERVED (ana@1) |
| 10 | `guarded-stale-changeback-explicit` | stale pin rev '0' on a rev-1 target | `conflict("1")` (fresh revision, audited); NEW explicit command rev '1' → `accepted`, job applied, managed_state archived; no silent retry |
| 11 | `guarded-delete-tombstone-terminal` | guarded delete at rev '1' | accepted → applied → `deleted` (TERMINAL); owner/rev preserved; fresh archive AND fresh delete → closed generic `unavailable` (the hidden tombstone never reaches the lifecycle vocabulary; no revival, no revision/jobState, zero jobs) |
| 12 | `guarded-idempotent-replay` | identical resubmit of the delete command | `replayed=true`; M4-C3 applied-delete receipt exception: original `accepted`(rev '1') + `applied` jobState ONLY (owner's current Read+Manage, matching Applied job, preserved owner rev on the trusted tombstone); zero new job rows (total 1); state stays deleted |
| 13 | `guarded-no-cross-owner-cascade` | after the batch | ben's sibling untouched (ben@1, zero jobs, no managed_state); ana's TARGET untouched (ana@8, zero jobs); managed_state rows EXACTLY the four intended targets |
| 14 | `guarded-my-claims-owner-only` | raw `m4.myClaims` ×3 actors | ana: exact 5-row self-only set (TARGET/HOLD active, ARCH1/ARCH2/STALE archived), closed minimal row keys, deleted NOT disclosed; ben: ONLY ROOT_SIB; rae: 0 |
| 15 | `guarded-archived-release-button` | REAL `[data-action="claim-release"]` on the archived row | row visible owner-only (state=archived); release settles (owner NULL, rev 1→2); row leaves My-claims; hidden history stays hidden |
| 16 | `guarded-explain-on-demand` | real history-explain seam click | request-only: 0 jobs / 0 sent explain tags BEFORE; seam carries the SQL `node_events.seq` + canonical conversation; report ready; items bounded (summary=1, warnings ≤256, evidence ≤64, total ≤65536 chars); ≥1 explain tag AFTER |
| 17 | `guarded-explain-wrong-user-denied` | ben looks up ana's command; ana explains maple | generic closed `unavailable` carrying NOTHING (or closed refusal); maple refusal ∈ {unauthorized, conversationUnavailable} with no state/report |
| 18 | `guarded-capabilities-hidden-denied` | rae caps + raw manage + mounted UI | caps manageGranted=false (enabled switches); raw manage → per-target `unavailable`, zero jobs; manage region HIDDEN, review control absent |
| 19 | `guarded-config-disabled-refusals` | §relay phase 19 (fail-closed gap without it) | switches removed → caps disabled; manage/explain → closed `disabled` BEFORE any store call; zero receipts/jobs/refusals; after restore the SAME commandId answers `replayed=false` (key stayed free) |
| 20 | `guarded-read-revocation-purge` | scoped ben grant DELETE + forced re-watch | rows empty, GL hits empty, history purged, badges purged; receipt/status axis closed-only (refusal / per-target unavailable / silence — never a recorded result); myClaims silent; direct raw claim → `unavailable`; post-mark frames leak-free (type+hit metadata only) |

## 7. Safety envelope (enforced in code)

- Origin validated to EXACTLY the run-owned `http://127.0.0.1:<ephemeral>`
  (port 1024..65535, cross-checked against `server.port`); endpoints built
  ONLY from it; no env endpoint is ever read.
- `postIngest` (imported, never reimplemented): `redirect:"manual"` (3xx
  throws), 204-truly-empty enforced, per-request bound; the token flows ONLY
  as an `Authorization` header (ingest) / WS refusal probe — never
  argv/file/recorded.
- PgHarness: READ-ONLY verification plus the §dml inventory (five scoped
  synthetic DML groups; synthetic actors only; every revoke paired with a
  restore where later phases need the grant).
- Page capture init script: per received frame ONLY `{type, fixture-hit
  boolean}` (≤800) + sent `m4.*` TYPE TAGS ONLY (≤200) — NO body retention,
  no cookies/headers/secrets.
- Every wait is deadline-bounded over OBSERVABLE state (SQL, DOM attributes,
  GL hit metadata, HTTP statuses, result frames); no sleeps, no time-only
  positives; a non-converging condition records FAILED (fail-closed; every id
  always executed — phase 6 records instead of throwing on timeout).
- No live endpoints/test hooks are used: only the existing `/dark-forest/`
  app, `/dark-forest/ingest`, `/dark-forest/test-session` (synthetic actors),
  `/dark-forest/stream` and `/dark-forest/ready`.
- Recorded details carry bounded ids/counts/statuses only; raw frames/logs/
  user data/secrets are never printed or recorded.

## 8. Known risks / unrun (honest accounting — static-only slot)

1. **NOTHING was executed** (no Node/Playwright/Java/sbt/checks — not even a
   syntax check). First live run may surface harness bugs; fixes belong to the
   authorized slot and must preserve every assertion.
2. **§relay dependency** (id 19): `restartWithExtraEnv` with `""`-removal does
   not exist in the current `server.mjs`; id 19 fails closed with the exact
   gap until the relay lands. This is a documented dependency, not a skip.
3. **Browser M4-K1 surface is static source** (`M4JobsPanel`/`ForestApp`
   selectors per `browser/m4-jobs.md` §8): the UI phases (8/15/16) assert
   against the published selector inventory; a drift fails loudly with
   bounded diagnostics (never silently).
4. **Worker settle latency** is bounded by the 250 ms outbox poll + the 2 s
   driver cadence; the 45 s UI wait has ≥10× headroom. The deterministic
   synthetic adapters never fail or hang.
5. **Recovery race immunity**: the phase-7 dispatched fixture uses a future
   `dispatched_at` (recovery selects `dispatched_at <= now - callTimeout`,
   default 2000 ms); the deterministic lookup adapter ALWAYS answers `Found`,
   so a recovery pickup would settle `Applied` — the future timestamp removes
   that race by construction.
6. **Revocation propagation** (phase 20): a pure grant DELETE may not wake the
   head-based poller; the forced re-watch is the observable trigger (same
   precedent as `legacy` id 24). The receipt-axis assertion accepts closed
   refusal / closed per-target unavailable / silence — what is asserted is
   that NO recorded result, revision, jobState or claims row is re-disclosed.
7. **`m4.myClaims` silence**: the wire contract guarantees a blocked or
   unauthorized socket receives NOTHING (no commandId); the assertion reads
   that silence (bounded wait), never an error frame.
8. **Determinism**: all stable clocks/ids are fixed constants; the only
   run-varying values are the ephemeral `producerToken` (never recorded) and
   the ephemeral port. Seed jitter is unused.
9. **Command-id key space**: all harness command ids are `grd-`/`g-` prefixed
   and unique per actor+forest; cross-family reuse violations (`CommandIdReuse`)
   are never triggered intentionally.

## 9. Ownership / touched paths

- NEW (this worker): `e2e/harness/guarded.mjs`, `e2e/m4-guarded.md`.
- READ-ONLY imports (no modification): `e2e/harness/{browser,m2,pg,wsclient,
  ingest,server}.mjs` exports/conventions.
- NOT touched: `e2e/coverage.json`, `e2e/harness/main.mjs`, `e2e/harness/
  server.mjs`, `e2e/run`, any case/fixture/inventory, the Python dashboard,
  Canvas services, shared infrastructure, `build.sbt`, git state. No
  staging/commits/push/cleanup. No delegating.