# tools/engine/m4-restore.md — M4-P isolated backup/restore evidence gate (STATIC DRAFT)

> **Status: WRITTEN (static-only slot — NOTHING compiled, run or containerized; the first
> real execution awaits the coordinator's explicit followup grant).**
> Owner: M4-P worker. Owned draft paths (NEW files only, no live paths):
> `target/verification/m4-P-draft/tools/engine/m4-restore.sh`,
> `target/verification/m4-P-draft/tools/engine/m4-restore.md`,
> `target/verification/m4-P-draft/postgres/src/test/scala/darkforest/postgres/M4RestoreSpec.scala`.
> Read-only consumed contracts: `tools/engine/pg-lifecycle.sh`, `tools/engine/pg-guard.sh`,
> `tools/engine/m4-slot.sh` (patterns mirrored; NEVER modified), `tools/engine/contract.md` §4
> (synthetic-only credentials), `docs/dark-forest-rewrite.md` §4 ("backup restore"),
> `docs/dark-forest-e2e.md` (Rehearsal). Synthetic-only. No live services/state/data touched.

---

## 1. What this gate proves (and what it is NOT)

Milestone 4 requires a **credible, mandatory, reproducible M4 isolated backup/restore check**
(rewrite plan §4: "Verify access revocation, guarded writes, **backup restore** and every
required end-to-end case"; e2e.md: "Rehearse restoring a backup ... After a new claim,
demonstrate recovery without losing it or resending an external action").

This gate delivers exactly that over the **real PostgreSQL fixture**:

* It is **NOT** the M5 SQLite→PostgreSQL import rehearsal (that is a separate, later
  milestone with its own fixture and comparison against the legacy reducer).
* It is **NOT** a live promotion or deployment path — no Compose project, no production
  database, no switch, no deployment step is touched or implied.
* It runs **only** inside the existing single guarded default lifecycle fixture
  (`tools/engine/pg-lifecycle.sh start`, default profile): a unique labeled run-owned
  container with bounded memory/cpu, a bounded run-owned tmpfs for PGDATA, a loopback-only
  RANDOM host port and `--rm`.

## 2. Prerequisites

| Requirement | Why |
|---|---|
| Docker daemon reachable (no sudo) | the guarded lifecycle fixture |
| `postgres:16-alpine` present locally | the lifecycle NEVER pulls images |
| `sbt` on the pinned PATH, JDK 21 (`/usr/lib/jvm/java-21-openjdk-amd64`), Node 24.22.3 | the two bounded sbt phases |
| GNU `timeout`, `flock`, `stat`, `sha256sum`, `diff`, `python3` | bounded phases, lock, pin + manifest evidence, sanitized fresh-XML gate |
| `project/build.properties` pin intact (inode 2936910, size 18, SHA256 `5c151c…830e`) | m4-slot-style build pin preflight |
| No pre-existing `target/verification/{pg.run,pg.env,e2e.lock}` (incl. symlinks) and an idle fixture | fail-closed preflight; recovery state is never auto-cleaned |
| A fresh slug (no existing `target/verification/m4-restore-<slug>/`) | evidence is never overwritten |

## 3. Usage

```bash
bash tools/engine/m4-restore.sh NEW-SLUG
# evidence -> target/verification/m4-restore-NEW-SLUG/
```

`NEW-SLUG` must match `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`. Exit code is faithful: any nonzero
phase rc is reported verbatim; auxiliary failures (drift/teardown/post-verification/lock)
only ever ADD a failure. Raw sbt/restore logs stay private in the evidence dir and are never
displayed.

## 4. Phase flow

```
preflight (pin / tracking-free / pg-idle / tools)      evidence dir + build lock
        │
        ▼
pg-guard refuse_prior_pg_tracking
pg-lifecycle start  ──►  record_owned_run  ──►  EXACT identity verification:
        │            (single verified stop trap armed)   3 labels + run id + AutoRemove
        │                                                + running + EXACTLY ONE loopback
        │                                                port mapping == fixture record
        │                                                + run-owned bounded tmpfs
        ▼
PHASE SEED   (bounded sbt):  M4RestoreSpec phase=seed
        │   prior-XML preserved ─► marker ─► real PgStore builds the synthetic source state
        │   on the fixture DB and asserts baseline invariants + catalog inventory
        │   ─► FRESH-XML gate (exact suite, zero skips/errors/failures, phase=seed token)
        ▼
PHASE RESTORE (bounded, pipefail, NO raw dump file — the stream stays in memory;
│              LOCAL-UNIX-SOCKET trust, NO secret on argv):
        │   docker exec  psql -X -w  -c "CREATE DATABASE df_m4_restore_probe TEMPLATE template0"
        │   docker exec  pg_dump -w -Fc  |  docker exec  pg_restore -w --exit-on-error
        │   (SAME run-owned container + SAME run-owned tmpfs; never a second container)
        ▼
PHASE VERIFY (bounded sbt):  M4RestoreSpec phase=verify
        │   prior-XML preserved ─► marker ─► connects to BOTH databases (the probe location
        │   is derived BY THE SPEC from the strictly validated fixture URL — the driver
        │   passes NO database location) and asserts the full evidence contract (§5)
        │   ─► FRESH-XML gate (phase=verify token)
        ▼
postlude (ALWAYS): single verified stop ─► pin/tracking/pg-idle re-checks ─► lock
release + FREE-after-release proof ─► sanitized meta.txt (explicit phase attempts) ─►
faithful exit
```

The probe database name is fixed (`df_m4_restore_probe`) and safe: the container is unique
and run-owned, so the name can never collide or pre-exist. It dies with the run-owned tmpfs
at verified teardown — there is NO standalone database or volume deletion, ever.

## 5. Evidence contract (what must hold for the gate to pass)

### 5.1 Source build (SEED phase, real PgStore — no synthetic SQL substitutes)

The seed builds, through the production interpreter only:

1. **claims/audit/journal** — ana claims the free M1 target at rev 7 → 8 (receipt + audit +
   journal + head in one committed transaction);
2. **ingest** — batch A: a materialized legacy canvas conversation (`canvas:<U1>`, oak) plus
   a linked session node whose winning **tool error** backs the explanation request; batch B:
   a second legacy canvas (`canvas:<U2>`, oak);
3. **management jobs** — Archive on U1 (owner rev 1) dispatched + settled Applied → archived
   row (M4-D2 hidden, owner/rev preserved); Delete on U2 dispatched + settled Applied →
   **terminal tombstone** (archived + hidden, owner/rev preserved, `managed_state` deleted);
4. **explanation jobs** — ex-1 requested → dispatched → settled Ready (bounded report items);
   ex-2 left **queued** (an outbox job awaiting reconciliation, never dispatched);
5. **creation outbox awaiting reconciliation** — UC2 (ben, planted earlier) dispatched via
   `takeWork(limit=1)` and left **dispatched + pending** (rediscoverable through the
   read-only `abandoned` lookup, CAS attempt token intact); UC1 (ana, planted later) stays
   **queued, attempts 0** forever; UC3 is an unauthorized rae/maple plant → a PRIVATE
   `creation_refusals` receipt with no uuid disclosure;
6. **grants** — the M1 membership grant rows (9 permission rows) unchanged;
7. **receipts + max revision** — claim receipts in `receipts`; `max(claim_rev) = 8`.

### 5.2 Restoration equality (VERIFY phase — ALL tables, no exemptions)

For **every** public table (V1..V9, 28 tables — enumerated in `M4RestoreSpec.Tables`; V4/V5
add NO tables, verified against the migration SQL):

* **independent row counts** source vs restoration;
* **deterministic content equality**: every column of every row, rendered in ordinal column
  order with a control-char encoding the synthetic fixture can never contain, compared as
  **SHA-256 digests** — the rendered content never leaves the spec, so NO failure diff,
  message or log can carry row content (byte-for-byte equality, not sampled).

Plus:

* **identity sequences** — the public sequence inventory is catalog-verified (pg_class
  `relkind='S'`) to be EXACTLY the four fixture BIGSERIAL identities — `events_seq_seq`,
  `audit_seq_seq`, `journal_seq_seq`, `node_events_seq_seq` (BIGSERIAL on `<table>.seq` names
  the sequence `<table>_seq_seq`) — nothing more, nothing less. PG16 `pg_sequences` does NOT
  expose `is_called`, so `last_value`/`is_called` are read ONLY from those four fixed
  allow-listed relations (`SELECT last_value, is_called FROM public.<fixed name>`); pg_dump
  preserves them via setval;
* **catalog inventory (never the hardcoded list alone)** — the LIVE catalog must carry
  EXACTLY the known public base-table set on BOTH databases (no missing table, no unexpected
  extra; `schema_migrations` included), the applied-migration inventory must equal
  `Migrations.Versions` exactly, and the spec pins the known inventory sizes (28 tables,
  4 sequences, 9 migrations) so drift is a loud failure;
* **owner/revision** — ana owns the target at rev 8; archived U1 and tombstoned U2 carry
  `(archived=true, hidden=true, owner=ana, rev=1)` exactly;
* **history authorization** — rae reads the target history; rae has NO maple access (lookup
  and history both `None`); the hidden seeded conversation stays invisible to ana;
* **receipts/replay** — exact-input replays (claim, plant) replay the recorded outcome with
  `replayed=true` and **no new durable effect**; stale CAS settles (creation, management,
  explanation) are absorbed as `Stale`; journal/audit/head counts and the `creations`
  fingerprint are unchanged across all of it (**NO duplicate effects / NO dispatch**);
* **recheck after explicit Release — restoration ONLY** — Release is OWNER-EXPLICIT (only the
  exact owner at the CURRENT revision releases): on the probe DB, ana's Release(8) →
  `Released(9)`, ownership cleared at rev 9. The two foreign attempts have EXACT, distinct
  replies — the revision check precedes ownership in `Decision.decide`, so there is NO OR of
  conflicting responses: a foreign STALE release (observed 8 ≠ current 9) is exactly
  `Conflict(Unowned, 9)`; a foreign release at the CURRENT revision is exactly
  `NotOwner(9)`. The SOURCE is never released;
* **source unchanged** — the full source snapshot (all table digests + sequence states) taken
  BEFORE any restore-validation write must be digest-identical AFTER it (the Release and all
  replays lived only in the probe); the source is NEVER mutated to achieve restoration; the
  source still shows ana owning the target at rev 8.

All content comparisons are **rendered deterministic equality compared as SHA-256 digests**
plus sequence `last_value`/`is_called` — **never a raw dump diff**, and no row content in any
failure output.

### 5.3 Evidence artifacts (sanitized)

Per evidence dir `target/verification/m4-restore-<slug>/`:

* `manifest-pre.sha256` / `manifest-post.sha256` — m4-slot-style positive allowlist
  (sources/scripts/docs only; target/, node_modules/, fixtures, *.log, *.env,
  secret/credential names pruned); drift between them is a loud auxiliary failure;
* `prior/postgres__<phase>__<suite>.xml` — prior exact-module JUnit XML preserved FLAT
  before EVERY phase (m4-slot `prior/` pattern; nothing deleted; symlinks refused; the
  per-phase prefix means one phase's preserved XML is never clobbered by the next);
* `seed.log`, `restore.log`, `verify.log` — private raw logs (never displayed);
* **fresh-XML gate per phase (no false green)** — a marker is touched before each phase, then
  the gate REQUIRES a FRESH JUnit XML report for the EXACT suite class
  (`darkforest.postgres.M4RestoreSpec`) with positive test count, **ZERO skips/errors/
  failures**, and a testcase carrying the expected phase token (`phase=seed` /
  `phase=verify`). A missing, stale, symlinked, unparseable or non-conforming report FAILS
  the phase; `seed-xml-summary.txt` / `verify-xml-summary.txt` carry the sanitized
  names/counts only. The known inventory (28 tables, 4 identity sequences, 9 migrations, 1
  testcase per phase) is asserted INSIDE the spec, so a silently absent phase or inventory
  drift cannot pass;
* `meta.txt` — sanitized facts ONLY: slug, start/end UTC, explicit per-phase ATTEMPTS
  (`seed_ran`/`restore_ran`/`verify_ran`) with their rcs, `aux_failed`, `postlude_ok`,
  evidence path. A phase not attempted after an upstream failure is recorded as such —
  phases are never silently absent. **Never** container id, run id, port or password
  (pg-guard contract: recorded identity values are compared, never echoed).

**No raw dump is ever stored or emitted**: the `-Fc` stream is piped directly between the two
`docker exec` children under `pipefail`; there is no dump file on disk, in the evidence dir,
or on stdout.

## 6. Safety controls

* Run ownership verified EXACTLY (three labels + exact run id + AutoRemove + running +
  EXACTLY ONE loopback-only port mapping in agreement with the fixture record — never
  `head -1` over an ambiguous mapping set — + the run-owned bounded tmpfs at the PGDATA
  destination with `noexec,nosuid,size=256m` and ZERO other mounts) BEFORE any dump/restore,
  scoped to the RUN-OWNED container ONLY. Any mismatch fails closed and keeps the pointer.
* NO secret value is EVER placed on process argv: the in-container PG clients
  (`psql -X -w`, `pg_dump -w -Fc`, `pg_restore -w --exit-on-error`) authenticate over the
  container's LOCAL UNIX SOCKET under the image's local-trust auth — no password, prompt or
  argv material anywhere. The synthetic env is used only for the loopback PORT agreement and
  the JVM phases' JDBC settings.
* Teardown is the guard's SINGLE verified stop through `pg-lifecycle.sh stop` ONLY — never
  retried, never timeout-wrapped, never force-removed. Lifecycle/guard calls are never
  timeout-wrapped; only the foreground children (two sbt phases + the dump/restore pipe)
  are bounded (570s / 300s / 570s; lock wait 600s).
* Preflight fails closed on pin drift, ANY pre-existing tracking (incl. symlinks — recovery
  state is never auto-cleaned), a non-idle fixture, missing tools, or an existing evidence
  dir. The build lock (flock -x on the pin file) is held through verified teardown and a
  NON-free lock after release FAILS the run.
* The synthetic env file is sourced INTERNALLY (verify-style `set -a`) exactly like
  `m4-slot.sh`; it is never copied, read via tools or displayed. Credentials are
  synthetic-only (contract.md §4); the env supplies the loopback PORT and the JVM JDBC
  settings only — no in-container client ever receives password material.
* No second container, no other containers, no image pulls, no host paths, no named
  volumes, no switches, no deployment or production paths. The JVM never calls Docker: the
  spec is plain JDBC against the loopback fixture; every Docker call lives in the shell gate.
* TRUSTED LOCATIONS ONLY: `DF_M4_RESTORE_URL` is REJECTED — if set, the spec fails closed at
  initialization and its value is NEVER echoed; the wrapper never passes any database
  location. The spec validates the trusted `PgTestEnv` fixture URL BEFORE any JDBC use to be
  EXACTLY `jdbc:postgresql://127.0.0.1:<1024..65535>/darkforest` (no userinfo, no properties,
  no suffix) and DERIVES the restoration target from it: SAME host:port, the FIXED different
  database `df_m4_restore_probe`. Alternate database locations are never accepted.
* `M4RestoreSpec` has NO skips and NO bypass: `PgTestEnv` throws when no fixture is running
  (the house convention), an invalid fixture URL or a set `DF_M4_RESTORE_URL` fails closed at
  initialization, and the default `sbt test` phase executes the same real-PG build +
  invariant assertions. Test names carry the phase token and NEVER the words ignored/skipped
  (the fresh-XML gate matches the token; nothing may masquerade as an ignored case).

## 7. Phase semantics for a normal `sbt test`

A plain `sbt test` (no `DF_M4_RESTORE_PHASE`) runs ONLY the **default** phase: build +
baseline invariants against the default fixture DB, with the `phase=default` testcase in its
JUnit XML. It never dumps/restores and REJECTS `DF_M4_RESTORE_URL` if set. The `seed` and
`verify` phases exist ONLY under this gated driver (which owns the container-local
seed→dump→restore→verify sequence and the per-phase fresh-XML gate); the driver is the only
path that sets those phase env vars. There is no bypass of the default phase and no silently
absent gated phase (meta.txt records every attempt).

## 8. Integration points

* `tools/engine/pg-lifecycle.sh` and `tools/engine/pg-guard.sh` — consumed read-only
  (source the guard; invoke the lifecycle through `"$LIFECYCLE"` only).
* `tools/engine/m4-slot.sh` — untouched; the same preflight/guard/lock/evidence patterns are
  mirrored, and the spec's default phase also runs under
  `bash tools/engine/m4-slot.sh SLUG --pg postgres/testOnly darkforest.postgres.M4RestoreSpec`.
* `postgres/src/main/scala/darkforest/postgres/{PgStore,Seed,Migrations,PgTestEnv}.scala` —
  consumed read-only through their public APIs.
* Future promotion (NOT done here, coordinator-gated): copy the three draft files to
  `tools/engine/m4-restore.sh`, `tools/engine/m4-restore.md` and
  `postgres/src/test/scala/darkforest/postgres/M4RestoreSpec.scala`, then wire the gate into
  the milestone-4 verification checklist as a mandatory run.

## 9. Known limitations (bounded, disclosed)

* Static-only delivery: nothing here has been compiled or executed yet; the first real run
  may surface fixture-timing or XML-reporting refinements (e.g. the exact suite `name`
  attribute emitted by the pinned munit/sbt JUnit reporting, which the fresh-XML gate
  requires to equal `darkforest.postgres.M4RestoreSpec` exactly).
* The dump/restore gate proves the PostgreSQL path only; the SQLite rehearsal comparison
  against the legacy reducer remains M5 scope.
* Evidence is run-local (tmpfs + evidence dir); there is no off-host artifact retention.
