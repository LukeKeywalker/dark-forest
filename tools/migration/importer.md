# DarkForest M5 — legacy rehearsal importer (interface + implementation notes)

> **Status: COMPLETE — integrated via C4.** Historical progression:
> B1–B2 static review/fixes; B3 OFFLINE slot executed (Python only — no Docker,
> no PostgreSQL, no sbt, no other tests): `offline_check.py` 26/26 and
> `offline_transform_check.py` 10/10 (`m5-B3-r1` failure record 7/10 preserved
> → `m5-B3-r2` clean 10/10; deterministic 38,792-byte script). The real guarded
> PG import then executed through H's gate: H3/C3/H4 failure runs RETAINED +
> tabulated from `phases.rc`/`meta.txt` (ledger A4 entry — exact run IDs, last
> phase, rc); C4 green **32/32**
> (`m5-migration-20261224T072905Z-3163137`) incl. both imports (two fresh
> stages `darkforest` + `m5_shadow`), the harness negative phases, equality,
> drain, write and recover. Test-only/isolated: synthetic data, run-owned
> pg-lifecycle container, durable `m5_rehearsal` quarantine, NO production
> migration change. Doc ownership: transferred to the integration scribe for
> the A5 static sync; original owner B. Ledger: `docs/milestones/m5.md`.
> Owner: direct executor B (Pi-Base-Local Qwen4 High). Owned paths: NEW
> `tools/migration/importer/` + this file. Consumed read-only:
> `docs/dark-forest-rewrite.md` §7, `docs/dark-forest-e2e.md` (migration section),
> `docs/milestones/m4.md` FINAL handoff, `tools/migration/legacy.md` (worker A —
> AVAILABLE, reconciled in §6), the REAL legacy schema
> (`darkforest/web/database.py`, `history_explanations.py`, `management.py`,
> `ingestion.py`, `snapshot.py`, `events/*`), the new storage contracts
> (`postgres/src/main/resources/migrations/V1..V9`, `PgStore.scala`,
> `ProjectionOps.scala`, `core/.../ingest/*`, `wire/.../ingest/ProducerJson.scala`),
> `tools/engine/pg-lifecycle.sh` / `pg-guard.sh` / `m4-restore.sh` (guard + psql +
> tracking conventions). Synthetic-only: no real data, DBs, logs, credentials or
> services; `pg.env` is NEVER read.

---

## 1. What this is

A safe, bounded, transactional, repeatable importer that takes the synthetic legacy
SQLite backup (`RUN_DIR/backup.sqlite` — real legacy schema through the reducer with
committed WAL data) and imports it into an **isolated staging PostgreSQL** running in
the existing run-owned pg-lifecycle container. It imports **directly from the backup —
NEVER from `oracle.json`** (a run dir carrying `oracle.json` is REFUSED: imports run from
dedicated copies holding only `backup.sqlite` + known synthetic inputs).

Pure **Python 3 stdlib** (`sqlite3`, `json`, `hashlib`, `re`, `subprocess`, `argparse`,
`math`, `os`). No third-party packages, no network, no host psql — PostgreSQL access is
exclusively `docker exec -i <cid> psql ...` over the container's local trust socket (the
`m4-restore.sh` pattern): **no password on any command line, no `PGPASSWORD`, no
published port**.

## 2. Invocation (the API worker C consumes)

Run from the repository root; the importer directory is the script dir (no install):

```text
python3 tools/migration/importer/__main__.py <command> [options]
```

### 2.1 `preflight` — read-only checks only

```text
python3 tools/migration/importer/__main__.py preflight \
  --run-dir target/verification/m5-import-r1 \
  --guard-token target/verification/m5-import-r1/guard.token \
  --pg-container-id 4f9c... \
  --database darkforest \
  [--timeout-seconds 300] \
  [--expect-source-sha256 <64-hex>]
```

Checks (ALL fail closed, exit 1, closed code on stderr — §8): run-dir pattern (§2.6) →
guard token + tracked `pg.run` verification + container identity/running/readiness (§3) →
backup existence/symlink/size/integrity/schema (§4) → `schema_migrations` EXACTLY V1..V9
→ core tables empty (fast early refusal; the authoritative check is inside the import
transaction) → `m5_rehearsal` tables empty IF they exist → optional source sha256.

### 2.2 `import` — the full transactional import

```text
python3 tools/migration/importer/__main__.py import \
  --run-dir target/verification/m5-import-r1 \
  --guard-token target/verification/m5-import-r1/guard.token \
  --pg-container-id 4f9c... \
  --database darkforest \
  --expect-source-sha256 <64-hex sha of backup.sqlite> \
  [--forest-id main] \
  [--workspace oak] [--workspace maple] \
  [--grant ana:Read] [--grant ana:Claim] [--grant ana:Plant] \
  [--grant ben:Read] [--grant ben:Claim] [--grant rae:Read] \
  [--timeout-seconds 300] [--report-out PATH]
```

**Required:** `--expect-source-sha256` (synthetic-only backup pin — the dedicated
fixture's exact snapshot; a changed backup fails closed). Pinned defaults (integration
decision): forest `main`; workspaces `oak`+`maple`; grants
`ana:Read ana:Claim ana:Plant ben:Read ben:Claim rae:Read` (permissions validated
against `core Policy.StoreGrant` = Read|Claim|Plant|Manage; `Plant` gates creation
config). `--database` ∈ {`darkforest`, `m5_shadow`}: two INDEPENDENT fresh databases in
ONE verified fixture, same source, same tables/digests.

Sequence (strict — **no side effects on error**):
1. preflight (§2.1);
2. extract + validate the backup; **re-verify the source sha256 pin** (the exact pinned
   snapshot) BEFORE any database write;
3. build every row set deterministically and the atomic script IN MEMORY;
4. `verify_before_write()`: full container re-verification (labels + tracked run +
   running) + raw-token re-check;
5. ONE psql transaction (§5.5): `m5_rehearsal` DDL → `LOCK TABLE … ACCESS EXCLUSIVE` →
   in-transaction empty checks → COPY blocks → integrity checks (no source event loss)
   → COMMIT. Any error rolls EVERYTHING back;
6. ONLY AFTER COMMIT: write `import.sql`, `quarantine.json`, the report — fresh-only
   (O_EXCL; never overwrite, never follow a symlink). A failed import leaves NO files.

Occupied target (any core table or `m5_rehearsal` table has rows — e.g. after a new
claim write) is REFUSED (`target-not-empty` / in-transaction `stage-not-empty`); there is
no destructive replacement, no truncate, no delete.

### 2.3 `digest` — read-only stage digest (no import)

Same flags minus the import-only ones; writes `RUN_DIR/stage-digest.json` (fresh-only).
Digests are `row_to_json`-based per-table ordered scans — the JSON rendering distinguishes
NULL (`null`) from empty string (`""`) and escapes control characters.

### 2.4 `assert-equality` — replay equality

```text
python3 tools/migration/importer/__main__.py assert-equality REPORT_A REPORT_B
```

Exit 0 + `equality: OK` when both reports' per-table digests are IDENTICAL (and
`forest_id` agrees when both carry it); exit 1 `equality-mismatch` otherwise. Same
snapshot is required and checked separately by the caller via `source_sha256`.

### 2.5 Report shape (stable; consumed by C)

```json
{
 "version": 2,
 "run_slug": "...",
 "forest_id": "main",
 "database": "darkforest",
 "source_sha256": "...",
 "counts": {"ingest_events": n, "ingest_nodes": n, "ingest_managed": n,
            "legacy_order": n, "conversations": n, "nodes": n, "node_events": n,
            "node_flat": n, "quarantine_rows": n, "quarantined_in_flight": n},
 "digests": {"<table>": {"count": n, "sha256": "..."}, ...}
}
```

Digest tables: `forests`, `workspaces`, `membership_grants`, `conversations`, `nodes`,
`node_events` (order by `seq`), `node_flat`, `ingest_meta`, `ingest_events`,
`ingest_nodes`, `ingest_managed`, `m5_rehearsal.legacy_order` (order by `legacy_rowid`),
`m5_rehearsal.quarantine` (order by `event_id`), `m5_rehearsal.import_audit`,
`routing_stamp`. Deterministic emission order makes BIGSERIAL `seq` allocation
reproducible across runs.

### 2.6 Paths (fixture + C provisioning rules)

- Run dirs: a fresh `m5-*` directory DIRECTLY under `<checkout>/target/verification/`
  (the fixture's own rule). Symlinks, outside paths and foreign names are refused
  (`run-dir-invalid`). A run dir containing `oracle.json` is refused (`oracle-present`).
- Per import, C provisions a DEDICATED run dir: copy ONLY `backup.sqlite` (+ known
  synthetic inputs such as the guard token); the oracle never travels with an import.
- Importer outputs (all fresh-only, mode 0600, written only after COMMIT):
  `import.sql`, `quarantine.json`, `import-report.json` (or `--report-out`),
  `stage-digest.json` (digest command). Any pre-existing output path refuses the run
  BEFORE the transaction (`output-exists`).

### 2.7 Exit codes

`0` success; `1` any failure (stderr: `importer FAILED [<code>]: <detail>`; the code is
from the closed vocabulary in `errors.py::CODES` — never row content, never psql stderr
text, never source detail, never credentials).

## 3. Guard handshake (normative; C's running guard OWNS the token)

1. C's orchestrator starts the run-owned pg-lifecycle container (C owns ALL lifecycle:
   `pg-lifecycle.sh start/stop`, migrations application, locks). The importer NEVER
   starts/stops/creates/removes containers and NEVER runs migrations.
2. C writes the grant token file (regular file, NOT a symlink), single line, strict:

   ```text
   darkforest-m5-importer-grant <run-slug> <container-id>
   ```

   `<run-slug>` matches `^[A-Za-z0-9][A-Za-z0-9._-]{2,40}$`; `<container-id>` is the
   12- or 64-hex Docker id. The token must match `--pg-container-id` exactly.
3. Token lifecycle: validated at START; re-checked at END as **raw bytes** plus the
   parsed (slug, container-id) pair — any change fails closed (C can revoke by
   rewriting/removing). The importer NEVER writes, moves or deletes the token.
4. Container verification (read-only `docker inspect`, re-run immediately before the
   write by `verify_before_write()`): the target must be the LIVE tracked fixture —
   image `postgres:16-alpine` (a `darkforest.profile=scale` label is refused), labels
   `darkforest.m1=1` and `darkforest.lifecycle=pg`, label `darkforest.run` EXACTLY
   equals the `RUN` field of the tracked `target/verification/pg.run` record
   (`m1-YYYYmmdd-HHMMSS-pid` — the pg-lifecycle run id, NOT an arbitrary slug), the
   container id EXACTLY matches the tracked `ID` (12-hex prefix or full equality), and
   the container is RUNNING. **`pg.env` is never read** (nor parsed, nor printed).
5. Every database call: `docker exec -i <cid> psql -X -w -U darkforest -d <db>
   -v ON_ERROR_STOP=1` (script) or the same without `-i` plus `-A -t -c <sql>` (read-only
   queries). Bounded timeout (default 300 s). Output OVERFLOW is a hard failure
   (`psql-output-overflow`) — data is never silently truncated. Failure diagnostics are
   CLOSED: the exit code only; psql stderr is drained and DISCARDED (it may quote row
   data or source detail).

## 4. Source contract (backup.sqlite — reconciled with `legacy.md` §4.1)

- Path: exactly `RUN_DIR/backup.sqlite` in a dedicated run dir (§2.6). Opened
  `file:...?mode=ro`; `PRAGMA integrity_check` must return `ok`; bounded size cap
  512 MiB; symlinks refused. The backup's `journal_mode` is `delete` (the backup API
  normalizes it) — WAL is NOT assumed. Never written.
- REQUIRED legacy schema (exact column sets; drift fails closed): `events(id,node,t,kind,
  data)`, `nodes(node,born,fields)`, `managed(conversation,action,changed,event_id)`,
  `source_revision(id,version)`, `event_sources(event,conversation,call_key,helper_key,
  scope,ref,t)`, `transcript_failures(event,node,call_key,evidence)`, `explanations(...)`
  (full history_explanations column set).
- Every row is validated against the closed producer vocabularies (structural port of
  `ingestion.py::validate`, `events/source.py`, reducer invariants): event id 1..256 cp,
  node id shape, finite `t > 0`, the 14 kinds, per-kind data shapes, closed state/
  activity/step/coordination/tool/failure vocabularies, label bounds, source_ref and
  transcript shapes, node field clocks within the 24-key vocabulary with correct value
  kinds, managed action/uuid bounds, step events require a source_ref. ANY invalid row
  fails the WHOLE import.
- Bounded caps (fail closed): 200 000 events, 100 000 nodes, 50 000 managed rows,
  256 MiB emitted script.
- **Arrival order**: each event's SQLite `rowid` (committed reducer INSERT order,
  independent of t/id) is captured and preserved (§5.7). `oracle.json` is never opened;
  a run dir carrying it is refused. Stale-source detection: `--expect-source-sha256` is
  REQUIRED and re-verified before the write.

## 5. Transform semantics

### 5.1 Raw reducer state → `ingest_*` (verbatim, never re-decided)

- `events` → `ingest_events`: `(forest_id, event_id=id, node_id=node, source_time=t
  FULL-PRECISION Double, kind, payload)`. `payload` is the canonical
  `ProducerJson.encodeEvent` JSON (sorted keys; integral doubles in integer form;
  fractional doubles shortest round-trippable; non-finite/unsafe values refused) and
  round-trips through `ProducerJson.decodeEvent` (the durable reloadability contract).
  **Late source evidence** attaches: `source_ref` from `event_sources.ref`, `transcript`
  from `transcript_failures.evidence`, re-encoded canonically. Duplicate delivery was
  merged/ignored by the legacy reducer in place — one committed row per event id IS the
  dedup state (queued-retries sidecar `retries.json` documents the lifecycle for C).
- `nodes` → `ingest_nodes`: canonical `encodeNode` record `{born, fields:{key:
  {clock,t,value}}}` — birth and every WINNING field clock (t, tie-breaker clock key
  incl. coordination `z:` keys, value) copied verbatim; round-trips through
  `ProducerJson.decodeNode`; `parent_id` denormalized from the Parent clock.
- `managed` → `ingest_managed` (BARE uuid key, lowercase action, changed, nullable
  event_id). Archive precedence and the terminal delete tombstone are already decided in
  the committed row; the importer copies the winner.
- `source_revision.version` → `ingest_meta.source_revision`.

### 5.2 Readable materialization (the real runtime bridge, ported)

Port of `m3-store.md` §4 + `PgStore.materializeIngestPG` + `IngestProjection`:

- A `canvas:<uuid>` root is materializable iff: canonical lowercase UUID; the record's
  `conversation` clock Text EQUALS the uuid; the `workspace` metadata resolves through
  the EXPLICIT synthetic mapping (`oak`/`maple`; `/synthetic/...` aliases) to a
  REGISTERED workspace (no default grant). (A's fixture is adding oak/maple workspace
  clocks + parents per §6 — until then a workspace-less canvas stays stored-only.)
- `conversations`: `conversation_id = canvas:<uuid>`, status from the state clock
  (`failed`→`Failed`, `finished`→`Settled`, else `Growing`), `archived`/`hidden` from
  managed precedence (archive/delete ⇒ both; delete TERMINAL; active/none ⇒ visible),
  **`owner_id` NULL, `claim_rev` 0 — auth/claims UNAFFECTED**: no receipts/audit/journal
  rows are ever fabricated.
- `nodes`: Root (parent NULL) + Run rows under their nearest materializable canvas
  ancestor — bounded chain walk (512, visited-set; corrupt chains fail closed to
  stored-only); root-down projection (parent = the element CLOSER TO THE ROOT); runs
  inherit conversation + workspace; run `archived` FALSE, `hidden` mirrors the root;
  birth = `millisOf(born)`; severity 0.
- **millis parity**: `millis_of` computes `math.floor(t * 1000.0 + 0.5)` — EXACTLY Scala
  `math.round` semantics (half UP), not Python banker's rounding.
- **Nearest Canvas visibility**: runs whose chain does not terminate at a materializable
  canvas are STORED ONLY; nested canvas roots are independent projections.
- `node_events` bridge: ONE row per event on a PROJECTED node — `source_time =
  millisOf(t)`, wire kind (all 14 incl. history-only), `data` = the bounded-safe PUBLIC
  surface (`public_data.py` port of `IngestProjection.publicEventData`: closed
  vocabularies only; identifiers/digests/metadata/transcripts/source evidence are
  UNREPRESENTABLE), `ingest_event_id` = producer event id (dedup key). New runtime
  history is time/id ordered (`idx_node_events_history`); C verifies directly via CLI.
- `node_flat`: full port of `ProjectionOps.rebuild` (bulk entry point): root order
  (birth DESC, id ASC; `root_sort_key = -birth`), child order (severity DESC, birth ASC,
  id ASC), 9-digit padded paths, `path_ids`, resolved hidden (node OR conversation),
  `chain_hidden`, hidden-aware `vdc` / `latest_activity`.

### 5.3 Watermark

`forests` gets ONE row `(forest_id, head=0)` and the journal stays EMPTY: a NEW
consistent watermark (no legacy claims exist to journal). New writes after cutover
advance the head from 0 to 1+ with their journal batches. V6 routing-stamp counters are
advanced automatically by the storage triggers during the import (deterministic for an
identical script; included in the digest).

### 5.4 Tables deliberately NOT written

`receipts`, `audit`, `journal`, `creations`, `creation_refusals`, `managed_state`,
`manage_jobs`, `manage_receipts*`, `explanation_jobs`, `explanation_report_items`,
`explanation_refusals`, `node_graves`, V1 `events` — remain EMPTY (preflight requires
it). Legacy archive/delete lives in `conversations` + `ingest_managed`; legacy nodes are
never deleted; the V1 `events` table is superseded by `node_events` + ingest tables;
legacy explanation jobs are quarantined (§5.6), never imported as V9 jobs (the new
explanation system is request-only and default-disabled).

### 5.5 Atomicity + in-transaction table checks

One `BEGIN ... COMMIT` script: static `m5_rehearsal` DDL → `LOCK TABLE <all checked
tables> IN ACCESS EXCLUSIVE MODE` → static empty-check DO block (every core table AND
the `m5_rehearsal` tables must be empty — closed message `stage-not-empty`) → COPY
blocks → integrity DO block (§5.7) → COMMIT. The checks run INSIDE the transaction after
the exclusive locks, so no concurrent writer can slip a row in between check and write;
ON_ERROR_STOP aborts the whole transaction on any failure.

CSV protocol: every field value is control-checked (C0 incl. newline/CR/NUL and DEL are
REFUSED — `csv-field-invalid`; no line-protocol injection is possible), every non-NULL
value is ALWAYS quoted (the CSV delimiter inside a quoted field is unambiguous to the
COPY parser — JSON payloads legitimately contain commas), NULL is an empty unquoted
field, the COPY statement line carries its terminating semicolon, and no emitted table
is single-column so a data row can never equal the `\.` terminator.

### 5.6 In-flight job quarantine (durable + manifest)

Every legacy `explanations` row is recorded twice, both deterministic:
- DURABLE `m5_rehearsal.quarantine` (fresh-only, created by the import; columns include
  `run`/`status`/`revision`/`created`/`next_check`/`warning_count`/`dispatch` with a
  closed CHECK on dispatch) — digested for replay equality;
- `RUN_DIR/quarantine.json` manifest (written only after COMMIT).
Non-terminal rows (`pending`, `failed`) carry `dispatch: "forbidden"` — RECONCILED by C
before any worker is enabled, never dispatched (legacy.md §4.4: a pending row whose
`next_check` is in the past is a queued-retry CANDIDATE, never auto-executed). Terminal
`ready` rows carry `terminal-cached` (cached reports are not jobs). No report bodies,
source-ref evidence or free text anywhere.

### 5.7 Arrival order + provenance (m5_rehearsal audit schema)

The SEPARATE `m5_rehearsal` schema (created atomically fresh-only by the import; NOT a
public migration — V1..V9 stay untouched) carries:
- `legacy_order(forest_id, event_id, legacy_rowid)` — the committed ARRIVAL order
  (SQLite rowid), independent of t/id; in-transaction integrity checks require its
  count to equal `ingest_events`, every `event_id` to exist there (no source event
  loss), and rowids to be unique;
- `quarantine(...)` (§5.6);
- `import_audit(forest_id, backup_sha256, source_events, source_nodes, source_managed)`
  — replay provenance (the pinned backup sha; deterministic, no wall-clock, no run
  identity).

### 5.8 Determinism / replay equality

Every emitted row order is canonical (event_id / node_id / conversation_id / rowid /
DFS). Two imports of the SAME snapshot into two FRESH empty stages (or the two fresh
databases `darkforest` / `m5_shadow` of ONE verified fixture) produce byte-identical
table contents, identical sequence allocation and identical digest reports — verified
with `assert-equality` or C's independent comparison. Importing into a NON-EMPTY stage
is REFUSED; there is no destructive replacement.

## 6. Fixture assumptions (reconciled with worker A's `legacy.md`)

1. `RUN_DIR/backup.sqlite` per A §4.1: real legacy schema, backup-API snapshot with the
   writer open (WAL-only committed content included), `journal_mode=delete`,
   `integrity_check ok`. Pinned counts: 34 events, 18 nodes, 3 managed (archive beta /
   delete-tombstone gamma / local tie-win delta), 3 event_sources, 1 transcript_failure,
   1 explanations row (pending, revision 2 after the queued retry), source_revision
   version 2.
2. **Resolved (A LANDED)**: A landed the oak/maple `workspace` clocks + parents on all
   canvases (A2 slot; ledger 06:36 UTC entry), so the §5.2 materialization rule
   projects them (C4 measured: 5 mapped canvases — ledger A4). The
   workspace-less-canvas rule stays stored-only fail-closed in the importer;
   it simply no longer fires on the pinned fixture.
3. Shared identity pins: A §3 (`CID_ALPHA..EPSILON`, sessions, call keys, outcome id,
   source event ids); duplicate delivery, late enrichment, clock ties, birth=min-t,
   out-of-order late-t — all preserved verbatim by §5.1/§5.7.
4. `oracle.json` / `expectations.json` / `retries.json` are comparison inputs that never
   travel with an import run dir (§2.6); the importer refuses a run dir carrying
   `oracle.json` and never reads the oracle.
5. The stage databases are pre-migrated (V1..V9 applied by C through the normal
   migration runner) and EMPTY; C provides the container (pg-lifecycle), the tracked
   `pg.run` record and the guard token (§3). Run-twice rehearsal (A §7): two fresh
   `target/verification/m5-*` dirs → two fresh stages (or both DBs of one fixture) →
   §5.8 replay equality.

## 7. Destination schema summary

Written in this fixed order, one transaction: `m5_rehearsal` DDL → locks → empty checks
→ COPY of `ingest_meta`, `ingest_events`, `ingest_nodes`, `ingest_managed`, `forests`,
`workspaces`, `membership_grants`, `conversations`, `nodes`, `node_events`, `node_flat`,
`m5_rehearsal.legacy_order`, `m5_rehearsal.quarantine`, `m5_rehearsal.import_audit` →
integrity checks → COMMIT. The V5/V6/V7 storage triggers and checks run against the
import exactly as against any other writer (the V7 pre-reservation trigger passes: no
`creations` rows exist; the V5 visibility trigger only fires on hidden UPDATE
transitions — the import INSERTs final visibility directly).

## 8. Closed error codes (`errors.py::CODES`)

guard-token-{missing,malformed,changed,symlink} · grant-invalid · pg-tracking-{missing,
malformed,mismatch} · container-{id-malformed,not-ours,not-running,not-ready,
image-invalid} · docker-unavailable · psql-{failed,timeout,output-overflow} ·
source-{missing,not-regular,symlink,integrity,schema,too-large,sha256-mismatch,
sha256-unexpected} · event-invalid · node-invalid · managed-invalid · meta-invalid ·
row-limit-exceeded · target-{migrations-incomplete,migrations-unexpected,not-empty,
table-missing} · database-flag-invalid · transform-error · cycle-detected ·
csv-field-invalid · run-dir-invalid · oracle-present · output-exists ·
report-write-failed · equality-mismatch. Details are content-free (closed tokens +
bounded fixed text); no row content, psql stderr, source text or credentials.

## 9. Negative tests (defined here; executed via the H gate)

Execution record (historical → current): the B3 slot defined these offline;
the H gate executed the harness negative phases in the guarded runs. In the
C4 green run (`m5-migration-20261224T072905Z-3163137`) `neg_changed_source`,
`neg_malformed_source`, `neg_oracle_present`, `neg_nested_run_dir`,
`neg_constraint_rollback` and `nonempty_refusal` all ran rc=0. Honest scope:
the executed runs cover the harness phase inventory above, NOT the full
N1–N17 list — items beyond those phases are defined but unexecuted.

| # | Setup | Expected |
|---|---|---|
| N1 | missing / symlinked / oversized / corrupt backup | `source-*`, exit 1, stage untouched |
| N2 | legacy schema drift (missing table/column) | `source-schema` |
| N3 | invalid row (unknown kind, bad node id, bad clock, step without source_ref, orphan event_sources) | `event-invalid` / `node-invalid` / `managed-invalid` |
| N4 | non-empty stage (any target table has rows, e.g. after a claim write) | preflight `target-not-empty`; in-transaction `stage-not-empty`; NO write |
| N5 | migrations missing/extra | `target-migrations-incomplete` |
| N6 | guard token missing/malformed/symlinked/container-mismatch/changed mid-run (raw bytes) | `guard-token-*` |
| N7 | foreign/unlabeled/not-running/scale container; id ≠ tracked pg.run ID; label RUN ≠ tracked RUN | `container-*` / `pg-tracking-mismatch` |
| N8 | `--expect-source-sha256` vs a changed backup (also missing flag) | `source-sha256-mismatch` / argparse error |
| N9 | run dir carrying oracle.json / outside target/verification / foreign name / symlink | `oracle-present` / `run-dir-invalid` |
| N10 | replay: same snapshot → two fresh stages (or both DBs) → `assert-equality` | exit 0, identical digests |
| N11 | repeat into the SAME (now non-empty) stage | `target-not-empty` (no destructive replacement) |
| N12 | injected constraint violation (scratch copy of the script) | transaction rolls back; stage stays empty; NO output files written |
| N13 | quarantine: pending+failed+ready explanations | durable rows + manifest exact; `dispatch: forbidden` for in-flight; nothing in explanation tables |
| N14 | corrupt parent chain (cycle / depth > 512) | chain fails closed → stored-only; import still succeeds for the rest |
| N15 | pre-existing output path / symlinked output | `output-exists`, refused BEFORE the transaction |
| N16 | psql failure / output overflow | CLOSED diagnostic (rc only); `psql-output-overflow` on cap breach |
| N17 | CSV field carrying newline/CR/NUL/control (scratch transform) | `csv-field-invalid`, no script emitted |

## 10. Integration points

- **Worker C (orchestrator)**: owns container lifecycle, migrations, locks, the guard
  token, the independent comparison against the ORIGINAL reducer/snapshot, rollback and
  the running guard. Consumes: §2 CLI, §3 handshake, §2.5 report, §5.6 manifest, §5.7
  durable rows, direct CLI verification of the new history. Recommended rehearsal loop:
  fixture (A) → dedicated import run dir (backup copy only) → `preflight` → `import`
  (`--database darkforest`) → fresh second run dir/stage → `import` (`--database
  m5_shadow`) → `assert-equality` → C's independent comparison → reconcile quarantine
  BEFORE enabling workers.
- **Worker A (fixture)**: `legacy/fixture.py RUN_DIR` per A's `legacy.md`; A LANDED
  the oak/maple workspace clocks + parents (§6 item 2; A2 slot, ledger 06:36 UTC
  entry) and the fixture is frozen. No edit to A's paths from here.
- **Coordinator**: the `m5_rehearsal` schema is created fresh-only by the import itself
  (no public migration change requested/needed).
- **Offline self-checks (B3 — RUN, passing)**: from the repo root, stdlib only, no
docker/PG/network, synthetic fixture only:
  ```text
  env -i PATH=/usr/bin:/bin python3 -B tools/migration/importer/offline_check.py
  env -i PATH=/usr/bin:/bin python3 -B tools/migration/importer/offline_transform_check.py \
      --run-dir target/verification/m5-B3-<slug> --expect-sha-prefix <hex-prefix>
  ```
  `offline_check.py` (26 checks): token/guard/psql/CSV/COPY protocol, canonical +
  millis parity, DDL semicolons + DO blocks, EXACT image match, pg.run re-load before
  write, Guard preconditions, H's API surface, path refusals. `offline_transform_check.py`
  (10 checks) runs the REAL transformation pipeline against a DEDICATED run dir holding
  ONLY a copy of the known synthetic backup (read-only source; never altered): fixture
  pins (34/18/5/3/3/1/rev-2), arrival order (rowids), materialization (5 conversations,
  18 projected nodes incl. the nested-canvas independent root, 34 node_events),
  ProducerJson key-set parity, clock/millis parity, two-build determinism (byte-identical
  script), script protocol, quarantine (pending retry → durable `forbidden`), leak scan,
  source/path refusals. Each run uses a FRESH `m5-B3-*` slug; failure evidence is
  preserved in the run dir's `b3-transform-report.json` (never deleted).

## 11. Risks / known bounded divergences (honest accounting)

1. **Fractional double rendering**: `canonical.py` uses Python shortest round-trippable
   `repr` and FAILS CLOSED (exponent form) outside the fixture's epoch range; ujson
   agreement is documented but NOT machine-verified by a dedicated check (no such
   check ran in the executed slots — see ledger; C's independent shadow
   comparison remains the defense). Negative zero
   renders as `0` (clocks/amounts are strictly positive in practice).
2. **Python bridge/port drift**: `bridge.py`/`projection.py`/`public_data.py` are ports
   of the Scala decisions (millis now pinned to `math.round` parity); the laws/e2e
   suites and C's independent comparison are the defense. The M3 store
   (`IngestProjection`/`ProjectionOps`) remains authoritative.
3. **V6 routing stamp counters** in the digest depend on statement counts — identical
   scripts produce identical counters; any future change to the emitted script changes
   them (expected; documented).
4. **Comma-in-quoted-CSV**: refused-control-chars + always-quoting makes the delimiter
   parser-safe; refusing commas outright would make canonical JSON payloads
   unrepresentable. The `\.` terminator cannot collide (no single-column tables; quoted
   fields cannot start an unquoted line).
5. **PG execution history**: the B3 slot ran the offline suites only (historical).
   The real guarded import, the harness negative phases and the two-fresh-stage
   replay have since EXECUTED through H's gate: H3/C3/H4 failure runs retained +
   tabulated (ledger A4); H4 `m5-migration-20261224T072543Z-3135282` passed both
   imports + the 23505 transactional rollback, then failed shadow `s11`
   `session:enrich` (`tool_label`); C4 removed the misclassified `tool_label`
   from the redacted set (public M3 exact equality) and ran green 32/32
   (`m5-migration-20261224T072905Z-3163137`). Residual scope: the executed runs
   cover the harness phase inventory, not the full N1–N17 (see §9); any future
   fix must preserve every fail-closed assertion. Not a substitute for
   `./verify release` (F).
6. **B3 round — defects found and fixed by execution** (evidence: run dirs
   `target/verification/m5-B3-r1` (failure record) and `m5-B3-r2` (clean pass)):
   (a) three `m5_rehearsal` CREATE TABLE statements were missing their terminating
   semicolons (psql would have merged them); (b) `canonical.num` called the nonexistent
   `math.rint` (now `float.is_integer()`); (c) `public_data._obj` emitted UNQUOTED JSON
   keys (invalid `node_events.data`; keys now canonical-quoted); (d) `legacy_source`
   never imported `MAX_LABEL_LEN` (NameError on the first label-bearing event);
   (e) container image check now EXACT (never `startswith`); (f) `verify_before_write`
   now RE-LOADS `target/verification/pg.run` and requires byte-identical ID/RUN (RUN
   still re-validated against the `m1-*` default-profile format) before the write.
   An AST undefined-name sweep across all importer modules is clean. Measured offline
   transformation of the final synthetic backup (sha `0b274bec…`): 34 events / 18 nodes
   (5 canvas roots + 13 runs) / 5 conversations (2 hidden: archive + delete tombstone)
   / 34 node_events / 34 legacy_order rows / 1 durable quarantine row (`forbidden`,
   revision 2) / 12 membership grants / 38 792-byte script; two independent builds are
   byte-identical; the source fixture is unaltered (sha re-verified).
