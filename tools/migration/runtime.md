# M5 migration rehearsal — runtime contract (DIRECT EXECUTOR C)

Status: **EXECUTED — compiled and run green.** Historical progression: authored
STATICALLY by executor C (C1 static; C2 static corrections: invalid JSON, strict
field/ordering diffs, phase inventory); C3 compiled/bootstrap green after fixes
(the early C3-series failure runs are retained + tabulated in the ledger A4
entry — exact run IDs, last phase, rc, from `phases.rc`/`meta.txt` only);
C4 GREEN **32/32**
(`m5-migration-20261224T072905Z-3163137`, via H's `tools/migration/run`) after
removing the misclassified `tool_label` from the redacted set (public M3 exact
equality) — the H4 run (`m5-migration-20261224T072543Z-3135282`) had failed
shadow `s11` `session:enrich` (`tool_label`) after passing both imports + the
23505 transactional rollback. (Milestone 5 of the DarkForest rewrite,
`docs/dark-forest-rewrite.md` §7; the M5 chain ENDS here —
`docs/milestones/m5.md`.) This document is the normative contract for the rehearsal
executable; the executable's scaladoc references its sections (§4–§7). This document
itself authorizes no build, test run or execution — those are assigned separately;
the executed runs were test-only/isolated (synthetic data, run-owned lifecycle,
guarded env; NOT a substitute for `./verify release` — F). Doc ownership:
transferred to the integration scribe for the A5 static sync; original owner C.

The rehearsal proves the cutover path end to end on SYNTHETIC data only:

1. a fresh PG16 fixture is migrated with the REAL versioned migrations (V1..V9, no seeds);
2. worker A's frozen legacy fixture is imported by worker B's importer into TWO freshly
   migrated databases (`darkforest` and `m5_shadow`) — independently, from the same source;
3. the REAL read surface (PgStore.window / resolve / readRichHistory / runtime
   `ProducerJson` deserialization) is compared against A's frozen oracle, read-only;
4. the REAL write surface (PgStore.accept / submit / plant / takeWork) resumes A's queued
   recipe, claims, and drives a fake-only Plant to a deliberate pre-settle interrupt;
5. H dumps/restores into a fixed third database; the REAL `CreationWorker` startup
   recovery reconciles the abandoned dispatch LOOKUP-ONLY against the same durable fake
   ledger, confirms exactly once, and the owner releases explicitly on the RESTORED copy
   only — while the authoritative database is proven byte-identical throughout.

## 1. Scope and non-goals

- IN SCOPE: the four phases below, executed as one JVM process per phase against H's
  guarded fixture.
- OUT OF SCOPE (owned by other workers, NEVER by this executable): container lifecycle,
  database creation/drop, the pg_dump/restore itself (H); the importer (B); the legacy
  fixture and its oracle (A); `./verify` (F).
- The executable is TEST-SOURCE ONLY (`server/src/test/scala/darkforest/server/`). It is a
  plain object, NOT a munit `Suite`: `sbt test` never registers or executes it. Only the
  explicit `java -cp` invocation in §3 runs it.

## 2. Division of labour

| Worker | Owns |
| --- | --- |
| A | `tools/migration/legacy/` fixture: `backup.sqlite`, `oracle.json`, `queued.json`, `selfcheck.json`, optional `expectations.json` (frozen clock NOW = 1767225600.0). |
| B | `tools/migration/importer/`: loads A's fixture into a migrated database; creates `m5_rehearsal.{legacy_order,quarantine,import_audit}` fresh-only; leaves `forests.head = 0`. |
| H | PG16 lifecycle (`tools/engine/pg-lifecycle.sh`, `pg-guard.sh`): the fixture container, the EMPTY `m5_shadow` database beside `darkforest`, the post-write dump/restore into `m5_restore`, the guarded environment (§8), the runner + inventory. |
| C | THIS executable + this contract: phases §4–§7, shared support, run-private evidence. |
| F | `./verify` orchestration. |

Ordering (strict): H fixture+bootstrap-db → **C bootstrap (§4)** → **B import** into both
databases → **C shadow (§5)** → **C write (§6)** → **H dump/restore into `m5_restore`** →
**C recover (§7)**. Each phase writes its evidence exclusively (§9); a phase may run at
most once per RUN_DIR.

## 3. Invocation and exit codes

```
java -cp <server/Test/fullClasspath> darkforest.server.M5Rehearsal PHASE RUN_DIR
```

- `PHASE` ∈ `{bootstrap, shadow, write, recover}` (exact strings).
- `RUN_DIR` is H-provisioned: `<repo>/target/verification/m5-migration-<id>` — a fresh
  directory whose name matches `m5-migration-[A-Za-z0-9][A-Za-z0-9._-]{0,60}`, carrying the
  A-fixture inputs under `legacy/`. The path is resolved against the repository root and
  MUST stay inside `target/verification/` (no traversal, no symlinks).
- The classpath is obtained the established way, e.g.
  `sbt "export server/Test/fullClasspath"` (same pattern as `tools/e2e/run`).

Exit codes (stderr carries CLOSED codes only — §10):

| Code | Meaning |
| --- | --- |
| 0 | every scenario ran and every bounded assertion passed; `PHASE.json` written. |
| 1 | a failed assertion, a missing/skipped scenario, an internal error, or an unwritable report. |
| 2 | bad invocation or environment violation (§8). |

A phase never reports success while any check failed: `PHASE.json.ok` is true only when
every check passed AND no hard error occurred AND the report was written.

## 4. Phase `bootstrap` (§4 of this contract)

Precondition: H has created the run-owned PG16 fixture and the EMPTY `m5_shadow` database
beside `darkforest`. This phase NEVER creates, drops, or removes a database or container.

1. PG16 verification on BOTH databases (`server_version_num` major == 16).
2. The REAL `Migrations.migrate` (idempotent; V1..V9; NO seeds) applied to BOTH databases;
   the applied inventory in `schema_migrations` must be EXACTLY `Migrations.Versions`
   (no missing, no extra).
3. Every core public table EMPTY on both databases (fresh watermark — the importer has not
   run), with exactly ONE documented exception: the V6 `routing_stamp` singleton, which the
   migration itself seeds (exactly one row). `schema_migrations` is excluded (migration
   inventory).
4. The `m5_rehearsal` schema/tables ABSENT on both (the import creates them fresh-only).

## 5. Phase `shadow` (§5 of this contract)

STRICTLY READ-ONLY against BOTH freshly imported databases. NO workers, NO effects, NO
writes of any kind (the store is constructed without `ensureSchema`; every SQL statement is
a SELECT). Per-database scenario coverage:

- **s01** import presence: `forests.head = 0`; bounded counts derived from the oracle
  (ingest_events/nodes/managed, source_revision, legacy_order, quarantine, audit) — never
  hardcoded.
- **s02/s03** REAL runtime deserialization: EVERY imported event payload round-trips
  through `ProducerJson.decodeEvent`/`encodeEvent` (id, node, clock, wire kind all equal);
  EVERY node record round-trips through `decodeNode`/`encodeNode` (record equality + birth
  millis equality).
- **s04** winning field clocks vs the oracle `node_clocks`: `(t, clockKey, value)` triples
  equal (clockKey = event id; the fixture contains no coordination events, so no `z:`
  prefixes arise).
- **s05** canvas parity: conversation/workspace clocks, `status` derived with
  `IngestProjection.statusForState`, visibility flags (hidden == `hidden_canvases`
  membership; archived == archive/delete membership per the importer mapping), the epsilon
  parent-strip (parent NULL), the unparented-session count, bounded parent-chain
  termination (≤ 512 steps, no dangling/cyclic parents).
- **s06–s09** the REAL `PgStore.window` (authorized as ana, frozen NOW = 1767225600.0,
  RunInfo enrichment via the M4 filter view) vs the oracle: visible ID set, hidden absence,
  unclaimed ownership; birth millis; BOTH order sets preserved — the legacy `tree_order`
  is re-checked against its own `ORDER BY born, node` rule over the PG `nodes` table, and
  the PG projection/window order is re-derived from the legacy facts with the PG rule
  (roots by `-birth, id`; children by severity/birth/id; hidden excluded; stripped edges
  become roots). Expected order differences are recorded PER MOVED NODE with its 0-based
  numeric position in BOTH orders (`legacy=<pos> pg=<pos>` for the tree order, `ui=<pos>
  pg=<pos>` for the UI order; scope = the node id) — lengths alone are never sufficient.
  The A legacy UI order is pinned exactly (`s07b-ui-order-pin`) and the expected PG sibling
  order is re-derived exactly (`windowOrderOk`). NO wildcard ignoring. Badges/state/activity/run-seconds/registered workspace per the
  oracle pins (default-state-idle and registered-workspace-inheritance recorded with
  reasons). Ownership unclaimed for every conversation.
- **s10** `resolve` parity for every visible node + `Unavailable` for EVERY hidden pin.
  **s10b** hidden-lookup refusal: `PgStore.lookup` yields NO row for ANY hidden canvas or
  node id — no conversation or workspace may leak through a hidden ancestor.
- **s11–s13** `readRichHistory` vs the oracle sampled histories: EVERY sampled node gets
  its own named check (`s11-node-history/<db>/<nodeId>`) — comparisons are enforced for
  ALL samples, never best-effort. Field-level data comparison against the CLOSED redaction
  registry: every legacy-only key must appear in `RedactedLegacyKeys` with its per-key
  closed reason AND the redaction is VERIFIED — the key must be ABSENT from the PG public
  surface (presence fails closed; the registry defines no permitted sanitized value). The two
  bounded PUBLIC history labels (`activity_summary` / `tool_label` — m3-store.md §4.6, emitted
  by `IngestProjection.publicEventData` and imported verbatim by B) are NOT redacted: they fall
  through to EXACT-equality comparison against the PG public surface. ANY PG-only key fails
  closed (the public surface is exactly the legacy data minus the closed registry); pending-job
  meta redaction recorded; hidden-history refusal (EMPTY page, never an error) for EVERY actor;
  teammate (ben/rae) history parity.
- **s14** registered order counts (all oracle-derived); **s15** quarantine (job events,
  status, revision, `dispatch = 'forbidden'`) + import audit row; **s16** no-effects
  watermark (head 0; every effect table empty) PLUS the read-only proof: the `routing_stamp`
  singleton is byte-identical to the phase-start baseline snapshot (V6 triggers fire on
  writes only — any movement proves a read had a side effect; SELECTs never touch it).
- **s18** the stored `node_events` public data re-derived with the SCALA authority
  (`IngestProjection.publicEventData/wireKind/millisOf`) — port-drift detection.
- **s17** cross-DB parity: the two independent imports of the SAME source read identically
  (window IDs, births, badges, history shapes, counts).

## 6. Phase `write` (§6 of this contract)

MAIN `darkforest` database ONLY (never `m5_shadow`, never `m5_restore`). All mutations go
through the REAL `PgStore` (no synthetic SQL substitutes for product paths):

- **w01** preconditions: import present (head 0, oracle counts), the run-private FAKE
  ledger does NOT exist yet (fresh-only), A's queued recipe matches the expectations pins;
  the fresh queued id is resolved data-driven (exactly one queued id absent pre-accept).
- **w02/w03** A's `queued.json` resumed through the REAL `PgStore.accept` TWICE: the first
  accept records EXACTLY ONE fresh event (`queued-fresh-1`, t = NOW+60) — the exact
  duplicate `dup-1` and the plain `en-1` replay dedup to no-ops (no enrichment, no
  source-revision bump) — advancing head once and bridging exactly one `node_events` row;
  the second identical accept is a TOTAL no-op (dedup proven for the fresh event too).
- **w04** old tombstones preserved: `ingest_managed` equals A's oracle managed rows
  (conversation/action/changed/event_id); beta stays archived+hidden; the gamma delete
  tombstone stays TERMINAL; delta's local tie-win stays visible; the queued batch
  resurrects nothing.
- **w05** a REAL fresh ana claim rev 0→1 on the clean materialized legacy canvas
  (`canvas:<CID_ALPHA>`): durable receipt (`claimed`, rev 1), audit row, journal batch,
  head advance.
- **w06** teammate (rae) read parity (lookup + history) and an `Unavailable` foreign-claim
  refusal receipt (sentinel revision −1).
- **w07** foreign conflict (ben → `Conflict(Owned(ana), 1)`) + foreign release
  (`NotOwner(1)`) with NO automatic release (no leases anywhere); head unchanged (only
  ownership mutations advance it); audit rows for every decided command.
- **w08** the ana claim command replays idempotently (durable receipt; replayed = true; no
  new effect).
- **w09–w12** a fake-only Plant through the real creation store: reserve (Pending,
  `queued`, attempts 0, planted_at pinned), dispatch via the REAL `takeWork` (CAS attempt
  token, `dispatched_at` pinned), EXACTLY ONE create appended to the durable run-private
  counting FAKE ledger (`LedgerCanvasAdapter`), then INTERRUPT BEFORE SETTLE (pending
  dispatched); the read-only `abandoned` lookup rediscovers it without changing anything.
- **w13** durable summary: bounded counts only (receipts 4, audit 5, journal 2, creations
  1, refusals 0, ingest/node_events +1, head 2, ledger 1).

## 7. Phase `recover` (§7 of this contract)

Precondition: H has dumped the post-write `darkforest` and restored it into the FIXED
`m5_restore` database (H owns that lifecycle; this phase never dumps/restores). This phase
revalidates the decision-2 `[M5-DEMO-CREATOR-20261224-0859]` creator-claim rules against the
RECOVERED creation: the ORIGINAL requesting actor holds owner rev 1 at the first visible
confirmation (incl. the recovered job), and the claim is held until an EXPLICIT owner release —
a same-command replay or a stale settlement never re-acquires it.

- **r01** the durable FAKE ledger carries EXACTLY ONE create line with the expected
  binding (uuid/oak/scout).
- **r02** the restored copy holds the post-write authoritative state (creation
  pending/dispatched/attempts 1, alpha owned by ana rev 1, head 2, receipts 4, audit 5,
  journal 2) and the authoritative `darkforest` is in the SAME end state; the PLANTED
  conversation does NOT yet exist on EITHER copy (the write interrupted before settle).
- **r03** restore fidelity: deterministic content digests (row count + sha256, rendered
  with closed type tokens — never content) of EVERY allowlisted table equal between the
  authoritative PG and the restored copy.
- **r04** the REAL `CreationWorker` startup recovery runs against `m5_restore` with the
  SAME run-private FAKE ledger: the recovery tick rediscovers the abandoned dispatched job
  through the read-only `abandoned` path and reconciles it with a SAME-uuid LOOKUP-ONLY
  verdict — `Found` in the ledger settles Confirmed exactly once via the attempt CAS.
  Recovery NEVER creates. The worker is the production scoped `Resource`; its fiber is
  cancelled once the bounded confirm-wait completes.
- **r05** confirm-once + decision-2 auto-claim evidence: phase `confirmed`,
  `dispatch_state='settled'`, `settled_at` set, attempts still 1; the persisted requester
  `creations.actor_id` equals the known requester (ana) EXACTLY, and the planted conversation
  is materialized on the restored copy Growing/unarchived/unhidden with the ORIGINAL requester
  (ana) as owner at rev **1** (`CreationAutoClaim`, NOT the fresh unowned baseline) — owner
  equality is EXACT `Option` equality against the requester string, NEVER a substring match;
  EXACTLY ONE `confirmed` audit row 0→1 and ONE `create` journal row 0→1 `owner_after`
  creator; NO synthetic claim receipt/audit/journal (receipts stay 4; head advances exactly
  2→3; creations 1; ledger STILL one create); Root node + node_flat projection present; the
  teammate (rae) read returns the SAME exact owner/rev (`Ownership.Owned(ana)` at `claimRev`
  1), not merely a defined result. Then a SECOND fresh store/`CreationWorker` startup on the
  restored copy proves the claim is held across restart: `creations.actor_id` and owner are
  STILL exactly ana rev 1, attempts still 1 (no lease loss), `abandoned` empty, ledger still 1
  (no resend), audit/journal/receipts/head unchanged (no reclaim/duplicate). The startup uses
  a counting store decorator plus a BOUNDED OBSERVABLE wait on the worker's own recovery/poll
  ticks, so a NON-START (counters left at 0) FAILS CLOSED and is never counted as completion —
  this replaces the former arbitrary `sleep`.
- **r06** the authoritative `darkforest` is untouched by recovery (its creation is still
  pending/dispatched).
- **r07** explicit owner release ONLY on the RESTORED copy: ana releases the RECOVERED
  creation (rev 1→2, owner NULL there; head 3→4, receipts/audit/journal +1 each); a
  same-command replay returns the recorded `Released(2)` with ZERO new effect, and a stale
  settlement (`SettleReply.Stale` via the attempt CAS) NEVER re-claims (owner stays NULL,
  rev stays 2, head stays 4, AND the restored receipts/audit/journal are re-verified EXACT
  5/7/4 — the stale settlement adds nothing); the existing alpha release test is retained
  (ana releases alpha rev 1→2, head 4→5) while the authoritative copy keeps ana/rev 1 with
  unchanged durable counts (head 2, receipts 4, audit 5, journal 2).
- **r08** final invariance: the authoritative digests are re-taken and equal to the r03
  snapshot AND the authoritative exact counts are unchanged (head 2, receipts 4, audit 5,
  journal 2; planted conversation still absent) — the recover phase wrote NOTHING to
  `darkforest`.

## 8. Environment contract (H's guarded lifecycle)

Same variables as the M4 restore gate (`tools/engine/m4-restore.md`):

- `DF_M5_SYNTHETIC=1` — REQUIRED, exact string. Any other value fails closed.
- `DF_PG_URL` — EXACTLY `jdbc:postgresql://127.0.0.1:<port>/darkforest` (loopback, port
  1024..65535; no userinfo, no properties, no suffix). The database name is fixed; the
  port is the ONLY free component.
- `DF_PG_USER` / `DF_PG_PASSWORD` — synthetic credentials; never echoed, never logged,
  never written to evidence.
- Alternate database names are FIXED CONSTANTS only (`m5_shadow`, `m5_restore`) on the
  SAME host:port. No other connection input is accepted.
- Connection-override variables (`DF_M5_URL`, `DF_M5_PG_URL`, `DF_M5_JDBC_URL`,
  `DF_M5_REHEARSAL_URL`, `DF_M5_DB`, `DF_M5_SHADOW_DB`, `DF_M5_RESTORE_DB`,
  `DF_M4_RESTORE_URL`) must NEVER be set — their presence fails closed.
- No externally supplied connections or arguments beyond PHASE + RUN_DIR. No real network
  effects: the only "remote" record is the durable run-private ledger file.

## 9. RUN_DIR layout and evidence

```
target/verification/m5-migration-<id>/
  legacy/                      # A's fixture inputs (H places them; C reads only)
    oracle.json  queued.json  selfcheck.json  [expectations.json]
  fake-canvas-ledger.jsonl     # run-private counting FAKE ledger (write creates, 0600;
                               #   recover reads; append-only, one JSON line per create)
  bootstrap.json  shadow.json  write.json  recover.json   # PHASE evidence, written
                               #   EXCLUSIVELY (CREATE_NEW, 0600); a phase runs at most once
```

`<phase>.json` is encoded ROBUSTLY via `ujson.Obj`/`ujson.Arr` (valid JSON by construction,
proper escaping — never hand-interpolated text). It carries: schema_version, phase, ok,
started/finished UTC, the bounded check list (named id + pass flag + bounded numeric/token
note), numeric counts, the recorded expected-difference list (closed reason + scope +
bounded detail — order drift carries PER-NODE numeric positions), the failure list (failed
check ids + recorded error codes), the hard-error code (if any), and — for internal errors
only — the diagnostics object (exception CLASS simple name, SQLSTATE closed 5-char token
from the cause chain if any, top-3 Scala stack frames as file NAME + line NUMBER). No
stack-trace text, no exception messages, no logs, no row content, no secrets, no env values.

Check ids are NAMED and UNIQUE per phase (empty or duplicate ids fail closed); all
collections are bounded (checks ≤ 4096, counts ≤ 512, differences ≤ 1024, ledger lines ≤
64, order comparisons ≤ 10000). A phase that records NO named checks fails closed — empty
scenario sets are impossible. The run directory is validated with NO symbolic links in ANY
ancestor up to the repository root, and its REAL path must stay inside
`target/verification` (traversal-via-links closed).

## 10. Diagnostics policy

- Stderr: CLOSED codes only (`m5-rehearsal: FAILED [<code>]`) plus the CreationWorker's
  own bounded payload-free logging (dispatch counts, phase names, closed reason codes,
  exception class names).
- Internal-error diagnostics (JSON report only): exception CLASS simple name, SQLSTATE
  (closed 5-char token, from the cause chain only), and the top-3 Scala stack frames as
  file NAME + line NUMBER. NEVER exception messages, bodies, credentials or env values.
- Failed closed check ids are always listed in the report `failures` array (failed checks
  first, then recorded error codes); recorded error codes stay in the closed vocabulary
  below — exception class simple names are the only non-vocabulary entries possible there.
- Evidence: bounded numbers, synthetic identifiers, and closed vocabulary tokens only.
- Every unexpected legacy key, every unexplained difference, and every schema drift FAILS
  CLOSED. Expected differences are recorded with per-field closed reasons from the
  `DiffReasons` registry (order.legacy-tree-vs-pg-projection,
  order.legacy-ui-priority-vs-pg-sibling, redaction.public-surface,
  redaction.pending-job-meta, projection.default-state-idle,
  projection.registered-workspace-inheritance, time.seconds-vs-millis, …) — there is NO
  wildcard ignoring anywhere.

## 11. What the executable NEVER does

- Never creates, drops, resizes, or restarts a database or container (H's job).
- Never runs the importer (B's job) or regenerates the legacy fixture (A's job).
- Never seeds data; migrations carry no seeds (the single V6 routing_stamp singleton is
  migration-owned and asserted as exactly one row).
- Never starts a worker in `shadow` or `write` (the write-phase interrupt is deliberate;
  the real worker runs ONLY in `recover`, against `m5_restore` only).
- Never opens a socket beyond the JDBC loopback connection; never reads `state/`, secrets,
  env values, or logs; never prints row content, stack traces, or credentials.
- Never stages/commits/pushes git; never touches paths outside its ownership
  (`server/src/test/scala/darkforest/server/M5Rehearsal*.scala`, this document) plus the
  RUN_DIR evidence files.

## 12. Closed failure codes (vocabulary)

Invocation/environment (exit 2): `bad-args`, `phase-unknown`, `cwd-not-repo-root`,
`run-dir-invalid`, `run-dir-name`, `run-dir-missing`, `run-dir-symlink-ancestor`,
`run-dir-escape`, `phase-already-run`, `output-exists`, `legacy-missing`,
`env-synthetic-missing`, `env-override-set`, `env-pg-url-invalid`,
`env-pg-credentials-missing`, `database-name-invalid`, `identifier-invalid`.

Phase/precondition/scenario (exit 1): `oracle-parse`, `oracle-schema`,
`oracle-clock`, `oracle-selfcheck-failed`, `queued-parse`, `queued-event-decode`,
`expectations-parse`, `expectations-schema`, `selfcheck-parse`, `shadow-db-missing`,
`pg-major-not-16`, `migration-drift`, `core-not-empty`, `rehearsal-schema-present`,
`import-missing`, `event-roundtrip`, `node-roundtrip`, `clock-parity`, `canvas-parity`,
`window-visible-set`, `window-birth-order`, `window-badges`, `ownership-unclaimed`,
`resolve-parity`, `hidden-workspace-leak`, `rich-history-parity`,
`hidden-history-refusal`, `teammate-history`, `registered-counts`,
`quarantine-audit`, `effects-present`, `public-data-authority`, `cross-db-parity`,
`row-cap-exceeded`, `table-missing`, `write-preconditions`, `queued-recipe`,
`queued-fresh-ambiguous`, `queued-fresh-pin`, `queued-accept-rejected`,
`queued-first-accept`, `queued-second-accept`, `tombstones`, `claim-ana`, `teammate-read`,
`foreign-conflict`, `claim-replay`, `plant-reserve`, `plant-dispatch`, `ledger-create`,
`ledger-line-corrupt`, `ledger-bound-exceeded`, `abandoned-rediscovery`,
`durable-summary`, `ledger-exists`, `ledger-precondition`,
`restored-state`, `restore-digest-mismatch`, `recover-confirm-timeout`, `confirm-once`,
`authoritative-mutated`, `release-scope`, `authoritative-not-invariant`,
`fake-binding-workspace`, `fake-binding-profile`, `report-write-failed`,
`check-empty-id`, `check-duplicate`, `checks-bound-exceeded`, `counts-bound-exceeded`,
`diffs-bound-exceeded`, `order-bound-exceeded`.

A code outside this vocabulary never appears. An internal (non-vocabulary) error reports
only the exception CLASS simple name (stderr + `failures`) and the bounded diagnostics
object (class + SQLSTATE + Scala file NAME/line NUMBER) — never messages, bodies or
credentials.