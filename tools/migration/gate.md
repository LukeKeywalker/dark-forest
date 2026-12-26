# tools/migration/gate.md — M5 migration rehearsal gate contract (worker H)

> **Status: EXECUTED (guarded, test-only). The M5 build/test slot was assigned
> (H3, 06:56:55 UTC) and ran: H3/C3/H4 failure runs RETAINED + tabulated from
> `phases.rc`/`meta.txt` (ledger A4 entry — exact run IDs, last phase, rc);
> H4 `m5-migration-20261224T072543Z-3135282` passed both imports + the 23505
> transactional rollback, then failed shadow `s11` `session:enrich`
> (`tool_label`); C4 `m5-migration-20261224T072905Z-3163137` is GREEN 32/32 via
> `tools/migration/run` after C's redaction-set fix. Historical note: this line
> was authored STATIC-only (H1 static; H2 corrections) before the slot was
> assigned. Test-only/isolated: synthetic data, run-owned lifecycle, guarded
> env, no live resources; NOT a substitute for `./verify release` (F). Doc
> ownership: transferred to the integration scribe for the A5 static sync;
> original owner H. Ledger: `docs/milestones/m5.md`.
> Owner: direct executor H (Pi-Base-Local Qwen4 High). Owned paths: NEW
> `tools/migration/run` (executable bash; NO arguments), NEW `tools/migration/harness/`
> (stdlib python only), this file. Read-only consumed:
> [rewrite §7](../../docs/dark-forest-rewrite.md),
> [e2e runbook](../../docs/dark-forest-e2e.md) (migration section),
> [M4 FINAL handoff](../../docs/milestones/m4.md),
> [legacy.md](legacy.md) (worker A), [importer.md](importer.md) (worker B),
> [runtime.md](runtime.md) (worker C — the rehearsal executable contract; §2 division of
> labour, §3 invocation, §8 environment, §9 RUN_DIR layout),
> `server/src/test/scala/darkforest/server/M5Rehearsal*.scala` (the implementation of
> that contract), and the lifecycle conventions of
> `tools/engine/{pg-lifecycle.sh,pg-guard.sh,m4-restore.sh}` (patterns mirrored; NEVER
> modified). Worker F later dispatches this gate (planned
> `./verify migration` wiring is F's; this file freezes the API F aggregates against).

---

## 1. What the gate is

ONE fail-closed foreground rehearsal of the M5 cutover over the REAL stack —
synthetic-only, bounded, no live resources — producing sanitized evidence for F:

```text
tools/migration/run            # the gate; executable; NO arguments
tools/migration/harness/       # stdlib-python helpers (isolated children)
tools/migration/gate.md        # this contract
```

Execution order (dependency-ordered; every phase bounded; failure fails the gate and
skips — never silently drops — the remaining phases):

| # | Phase id | Bounded child | Proves |
|---|---|---|---|
| 1 | `fixture_r1` | A fixture, `env -i`, fresh `m5-legacy-<tag>-r1` child of RUN_DIR | 51/51 self-checks; WAL proof |
| 2 | `fixture_r2` | same, `…-r2` | run-twice determinism input |
| — | (rename) | gate-internal no-overwrite `mv` | r1 → `RUN_DIR/legacy/` (the migration source), r2 → `RUN_DIR/legacy-r2/` (identity evidence) |
| 3 | `fixture_validate` | `validate_fixture.py` | 51/51 ×2; WAL-only 0 main vs 34 committed; counts 34/18/3/3/1/1; version 40; queued shape; retries pending rev 2; backup integrity; **seven artifacts byte-identical across runs (meta.json excluded)** |
| 4 | `offline_check` | B `offline_check.py` (26 checks) | B offline control surface green |
| 5 | `offline_transform` | B `offline_transform_check.py` (10 checks) on a dedicated `m5-B3-<tag>` dir holding ONLY a backup copy | real transform pipeline; source sha prefix pin |
| 6 | `sbt_classpath` | ONE `sbt -batch 'server/Test/compile' 'export server/Test/fullClasspath'` | test classpath built (NO `sbt testOnly`) |
| 7 | `extract_classpath` | `extract_classpath.py` | classpath line extracted fresh-only |
| 8 | `create_shadow_db` | guarded `psql -c "CREATE DATABASE m5_shadow TEMPLATE template0"` | fresh shadow DB beside `darkforest` (H owns ALL DB lifecycle; dies with the run tmpfs) |
| 9 | `bootstrap` | `java -cp <cp> darkforest.server.M5Rehearsal bootstrap RUN_DIR` + `check_phase.py` | C migrates BOTH databases (V1..V9 exact); cores empty; `m5_rehearsal` absent |
| 10–14 | `neg_changed_source` `neg_malformed_source` `neg_oracle_present` `neg_nested_run_dir` `neg_constraint_rollback` | `negative_controls.py` (+ guarded psql for the rollback control) | all refuse/fail closed on the EMPTY stage; stage stays empty; no output files (see §6) |
| 15 | `preflight_darkforest` | B `preflight --database darkforest` | read-only preflight green |
| 16 | `import_darkforest` | B `import --database darkforest` (pinned defaults: forest main; oak+maple; ana/ben/rae grants) + `--expect-source-sha256` + `--report-out RUN_DIR/import-report-darkforest.json` | real transactional import #1 |
| 17 | `preflight_m5_shadow` | B `preflight --database m5_shadow` | read-only preflight green |
| 18 | `import_m5_shadow` | B `import --database m5_shadow` (same sha; same defaults) + report | real transactional import #2 (same snapshot, fresh stage) |
| 19 | `assert_equality` | B `assert-equality report_a report_b` | replay equality of the two fresh imports |
| 20 | `compare_sqlite_pg` | `compare_sqlite_pg.py` | **H's independent SQL-rows-vs-SQLite comparison (see §5)** |
| 21 | `digest_pre` | B `digest --database darkforest --report-out RUN_DIR/digest-pre.json` | stage digest baseline (read-only) |
| 22 | `shadow` | `java … M5Rehearsal shadow RUN_DIR` + `check_phase.py` | C read-only old/new runtime parity |
| 23 | `digest_post` | B `digest` → `digest-post.json` | post-shadow digest |
| 24 | `digest_compare` | `digest_compare.py` | **shadow wrote NOTHING (digests identical)** |
| 25 | `drain_rollback` | `drain_queued.py` | **pre-write rollback rehearsal**: restore disposable backup copy → integrity ok → drain `queued.json` through the REAL Python reducer TWICE → exactly one fresh commits once, duplicates suppressed (see §5) |
| 26 | `write` | `java … M5Rehearsal write RUN_DIR` + `check_phase.py` | C writes darkforest ONLY: real queued dedup + claim + interrupted fake Canvas; head advances |
| 27 | `nonempty_refusal` | `negative_controls.py --control nonempty-refusal` | B import into the WRITTEN stage REFUSED (`target-not-empty`); stage counts UNCHANGED by the refused attempt; head ≥ 1 (writes happened) |
| 28 | `digest_shadow_postwrite` | B `digest --database m5_shadow` → `digest-shadow-postwrite.json` | shadow stage digest after darkforest writes |
| 29 | `equality_shadow_postwrite` | B `assert-equality import-report-m5_shadow digest-shadow-postwrite` | **darkforest writes never touched the shadow stage** (replay-after-writes isolation control) |
| 30 | `restore_create` | guarded `psql -c "CREATE DATABASE m5_restore TEMPLATE template0"` | fresh restore DB (H-owned lifecycle) |
| 31 | `restore_pipe` | `bash -c 'set -o pipefail; timeout 300 docker exec pg_dump -w -Fc -U … -d darkforest \| timeout 300 docker exec pg_restore -w -U … -d m5_restore --exit-on-error'` | **pipe-only** dump/restore INSIDE the same run-owned container; NO raw dump file ever exists; private log only |
| 32 | `recover` | `java … M5Rehearsal recover RUN_DIR` + `check_phase.py` | C recover: post-write claim + receipts preserved, remote lookup NOT resent, explicit release restored only |

Postlude (ALWAYS runs): single verified teardown via the guard → pin/tracking/idle
post-checks → lock release + free-confirmation → post source manifest + drift compare
→ sanitized `meta.txt` → `summary.json` (see §7) → faithful exit status.

## 2. Exact API (frozen)

```text
tools/migration/run            # NO arguments; any argument exits 2
```

* Called from the repository root (the gate `cd`s to its own repo root regardless);
  foreground; exactly one invocation per run; NO outer timeout/flock wrapping by the
  caller (the gate owns pre/post pin checks, the read-only-fd lock and the traps —
  m4 helper contract).
* Exit codes: `0` the full rehearsal passed; `1` any phase failed/skipped, teardown
  failed, post-check failed, lock not free, source drift, or summary not ok;
  `2` bad invocation or a fail-closed preflight (supplied DB config, pin drift,
  pre-existing tracking, non-idle fixture, missing tools).
* Evidence root (fresh, unique, 0700): `target/verification/m5-migration-<UTC>-<pid>/`.
  The gate REFUSES any existing path. Sub-layout:

```text
RUN_DIR/
  legacy/                  # fixture run 1, RENAMED in (the migration source:
                           #   backup.sqlite, oracle.json, expectations.json,
                           #   retries.json, queued.json, selfcheck.json, meta.json,
                           #   state/, wal-proof/) — consumed by C + copied for B
  legacy-r2/               # fixture run 2 (byte-identity evidence)
  fake-canvas-ledger.jsonl # C's run-private counting FAKE ledger (write CREATES it,
                           #   fresh-only; recover reads it) — the gate NEVER touches it
  log/<phase>.log          # PRIVATE per-phase child logs (never displayed)
  markers/<phase>.rc       # per-phase exit codes (stage markers)
  phases.rc                # append-only "<phase-id> <rc|skip|dup>" ledger
  stage.log                # bounded "step=<id> (rc=)<n> utc=…" lines only
  guard.token              # importer grant token (0600; NEVER echoed)
  classpath.txt            # extracted server/Test/fullClasspath (0600)
  fixture-validate.json    # A-line validation summary
  offline-transform-report.json
  import-report-darkforest.json / import-report-m5_shadow.json   # B reports
  digest-pre.json / digest-post.json / digest-shadow-postwrite.json
  compare-sqlite-pg.json   # H independent comparison summary
  digest-compare.json      # pre/post shadow digest equality
  drain-summary.json       # pre-write rollback drain proof
  neg-<control>.json       # per-negative-control sanitized outcomes
  rollback-drain/          # disposable restore+drain work dir (0700)
  bootstrap.json / shadow.json / write.json / recover.json   # C PHASE reports
  check-<phase>.json       # sanitized phase-report gates
  manifest-pre.sha256 / manifest-post.sha256   # source drift manifests
  meta.txt                 # sanitized run meta (slug/rc/UTC only)
  summary.json             # F aggregation surface (§7)
```

* Dedicated B import run dirs (each holds ONLY a backup copy — the oracle never
  travels): `target/verification/m5-import-darkforest-<tag>/`,
  `…/m5-import-shadow-<tag>/`; negative probes: `m5-neg-<control>-<tag>/` (+ one
  nested probe under RUN_DIR); B3 probe: `m5-B3-<tag>/`. All fresh-only; failures
  keep their evidence (nothing is ever deleted).
* C invocation (exact, per the frozen API in `M5Rehearsal.scala`):
  `java -cp <server/Test/fullClasspath> darkforest.server.M5Rehearsal PHASE RUN_DIR`
  with `RUN_DIR` absolute, cwd = repo root, env `DF_M5_SYNTHETIC=1` plus the
  fixture-only `DF_PG_URL/DF_PG_USER/DF_PG_PASSWORD` from the guarded lifecycle
  (sourced internally; never echoed, never on argv). Phases
  `{bootstrap, shadow, write, recover}`; each writes `<phase>.json` exclusively;
  the gate additionally requires `ok=true`, zero failures, no skips via
  `check_phase.py`.
* Guard token (importer.md §3): single line
  `darkforest-m5-importer-grant <PG_OWNED_RUN> <PG_OWNED_ID>` written fresh 0600;
  the importer re-validates raw bytes at start AND end of every call; the gate
  never rewrites or removes it mid-run (C-style revocation is possible by
  rewriting the file externally; the gate holds the lock the whole run).

## 3. Safety model (mirrors m4-restore.sh; nothing novel)

* **Fixture**: the existing single guarded default pg-lifecycle lifecycle — unique
  labeled run-owned container, bounded memory/cpu, run-owned 256m tmpfs, loopback-only
  random port, `--rm`. Container identity verified EXACTLY (three labels + exact run
  id + AutoRemove + running + SINGLE loopback mapping agreement + tmpfs bounds + zero
  extra mounts + the container's image id == the pinned `postgres:16-alpine` digest)
  before any database work; identity values compared, never echoed.
* **Lock**: `flock -x` on fd 9 opened READ-ONLY on `project/build.properties`
  (the pin file is NEVER opened for writing); busy-before-start refusal; post-release
  free-confirmation is a hard check. No nested locks; no manual flock probes outside
  this helper; no lifecycle interruption (lifecycle/guard calls carry no timeout).
* **Teardown**: the guard's SINGLE verified stop (`stop_owned_run_once`) through
  `pg-lifecycle.sh stop` only — never retried, never force-removed; `m5_shadow` and
  `m5_restore` die with the run-owned tmpfs (no standalone deletion, ever).
* **Fail-closed preflights**: supplied DB config / production URLs / `DOCKER_HOST` /
  `DOCKER_CONTEXT` in the calling environment (names only are reported); docker
  remote-context refusal (context must be `default` on `unix:///var/run/docker.sock`;
  `/usr/bin/docker` pinned as the binary); the EXACT local image pin
  `postgres:16-alpine == sha256:f67ed0fd71923a18e1e67a6a1a3592056b3b85616fdff9c8dc17ef2ea0ebc729`
  (verified present locally — this gate NEVER pulls; pg-lifecycle itself also runs
  `--pull=never`); pin inode/size/SHA drift; ANY pre-existing `pg.run`/`pg.env`/
  `e2e.lock` (incl. symlinks); non-idle fixture; missing tools; existing evidence
  dir; duplicate phase ids.
* **No secrets on argv**: every in-container PG client (`psql -X -w`, `pg_dump -w`,
  `pg_restore -w`) uses the container's LOCAL trust socket; `pg.env` is sourced
  INTERNALLY (`set -a`) exactly like m4-restore.sh and never copied/displayed;
  every harness/importer child runs under the EXACT stripped env
  `env -i PATH=/usr/bin:/bin` as an executable+args ARRAY (`ISO_ENV`) — never a
  shell function, because `timeout` runs EXTERNAL programs only (a function name
  there would fail with rc 127). Verified: `/usr/bin/docker` works under this
  stripped env with no HOME (client + daemon query, rc 0).
* **Harness container ownership is PROVEN, not assumed**: every harness psql
  entry point first proves (ONE bounded verification per process) that the
  bound container id is the live run-owned fixture: the nonsecret
  `target/verification/pg.run` tracking cross-check (the importer's
  `load_pg_run_tracking` shape — tracked ID == bound container, tracked RUN ==
  bound run id + the guard default-profile `m1-YYYYmmdd-HHMMSS-pid` format;
  NEVER `pg.env`), then ONE bounded read-only `docker inspect` for: running,
  the three labels (`darkforest.m1=1`, `darkforest.lifecycle=pg`,
  `darkforest.run` == the recorded run id via argv), the ABSENCE of the scale
  profile label (`darkforest.profile` — the guard's actual scale marker;
  `docker inspect` on a container has no `.Spec` field and it is never used),
  `--rm`, and image == the pinned digest; the database must be in the owned
  allowlist (`darkforest`/`m5_shadow`/`m5_restore`). The harness never issues
  arbitrary CLI docker exec (only the read-only ownership inspect + the guarded
  psql shape).
* **No raw logs**: phase child stdout/stderr land in private 0600 logs and are never
  displayed; importer/harness failure diagnostics are CLOSED codes; `stage.log`,
  `meta.txt` and `summary.json` carry bounded sanitized facts only (ids, counts,
  rc, UTC) — never container id, PG run id, port, password, row content, event
  bodies or env values.
* **Source manifests**: pre/post SHA256 manifests over a positive extension
  allowlist spanning ALL production trees (core wire browser memory postgres server
  laws verification e2e characterization darkforest tests deploy), migration
  (`tools/`), plus `abacus/` and `tools/release/` when present; extensionless
  build/deploy names INCLUDED (`Dockerfile`, `Dockerfile.*`, `.dockerignore`,
  `Makefile`, `LICENSE`, `NOTICE`, `run`); ledger `docs/milestones/`, generated
  trees, `target/`, `node_modules/`, fixtures, `stainless-dist`,
  `*.log`/`*.env`/secret-named files excluded (secrets/generated only). Pre/post
  drift is a loud auxiliary failure (bounded diff, ≤20 lines).
* **Toolchain pins (explicit)**: Java 21.0.13.1 (`/usr/lib/jvm/java-21-openjdk-amd64`,
  version string verified), Node v24.22.3 (`$HOME/.nvm/versions/node/v24.22.3`,
  verified), sdkman sbt current 1.13.0 (symlink target verified; the build's own
  sbt declaration stays pinned by the untouched `project/build.properties`).
  Foreground C-rehearsal JVMs run with EXPLICIT `-XX:ActiveProcessorCount=2 -Xmx768m`
  (bounded; never host-wide); sbt keeps `-Xmx1536m -XX:ActiveProcessorCount=2`.

## 4. Harness modules (`tools/migration/harness/`, stdlib only)

| Module | CLI | Role |
|---|---|---|
| `pg.py` | (library) | guarded psql plumbing: `docker exec psql -X -w -U darkforest -d <db>` over the local trust socket; PROVEN ownership (per process: pg.run tracking cross-check — importer `load_pg_run_tracking` shape, tracked ID/RUN + m1 format, NEVER pg.env — then ONE bounded read-only inspect: running + three labels incl. recorded run id + NO scale profile label + `--rm` + pinned image; run id/verif dir via argv); DB allowlist (darkforest/m5_shadow/m5_restore); shape check (12/64 lower-hex) at every entry point; bounded 1 MiB output (overflow = hard fail); stderr drained+discarded (bounded capture variant only for the SQLSTATE-proof control); closed codes only; `<null>` sentinel for nullable columns; `CORE_TABLES` (25) empty/count probes; fresh-only 0600 writer; NEVER starts/stops/creates/removes containers, runs lifecycle/migrations, or issues arbitrary docker exec |
| `validate_fixture.py` | `--run A --run B --out` | A-fixture validation (51/51 ×2, WAL proof 0-vs-34, counts, version 40, queued/retries shape, backup integrity, FROZEN `sampled_histories` key set — the six C2 s11 nodes, so the shadow inventory cannot drift) + seven-artifact byte identity across the two runs (meta.json excluded) |
| `check_phase.py` | `--phase P --report F --out` | C PHASE.json gate against a FROZEN independent minimum named inventory (derived from `runtime.md` §4–§7 AND the actual C2-frozen `M5Rehearsal*.scala` check ids — incl. the common x01–x10 expectations cross-checks, s10b, the six per-node `s11-node-history/<label>/<nodeId>` ids (frozen sampled set, pinned by `validate_fixture`), and w01d): regular nonsymlink, `ok=true`, zero failures, null error, EVERY check ok, every required id present EXACTLY ONCE (missing OR duplicated fails closed — gate-side enforcement of C2's strict-duplicate rule), bootstrap counts 9+9 migrations / 2 databases pinned; extras allowed (floor, not ceiling); malformed/error/skipped NEVER green; sanitized output only |
| `extract_classpath.py` | `--raw --out` | longest `test-classes` line out of the sbt log; absolute-entry validation; fresh-only |
| `compare_sqlite_pg.py` | `--backup --container-id --database --out` | H's independent SQL-vs-SQLite comparison (§5) |
| `digest_compare.py` | `--a --b --out` | report/digest equality (shared identity keys + counts + per-table digests) |
| `drain_queued.py` | `--backup --queued --work --out` | pre-write rollback drain ×2 through the REAL reducer (§5) |
| `negative_controls.py` | `--control NAME --verification-dir --container-id --token --tag [--backup --oracle --nested-parent] --out` | the six controls (§6); importer children run with a stripped env; closed codes parsed from the importer's own failure vocabulary only; constraint-rollback proves the INTENDED failure (SQLSTATE 23505 on the exact insert — see §6) |
| `summary.py` | `--evid --phases --gate-rc --start --end --out` | fixed-inventory enforcement + COUNT validation (not just failure==0: fixture 51/51 + WAL 0-vs-34 + 34/18/3 + byte identity; B3 10/10; C phases re-validated against the frozen `check_phase` inventory + 9/9/2; compare c01–c10 exact + 34/18/3; drain 9 named checks + one-fresh/35; controls' closed codes/proofs; imports 34/18/3 + SAME backup sha) + measurement aggregation (§7) |

## 5. H comparison + drain surfaces (frozen measurements)

`compare_sqlite_pg.py` (read-only on BOTH sides; never reuses the importer's
transform code; never reads oracle.json):

| Check | Surface |
|---|---|
| `c01-arrival-order` | `m5_rehearsal.legacy_order` == SQLite `events.rowid` order, exactly 34 |
| `c02-events` | 34 `ingest_events`: node/kind exact; `source_time` full-precision Double float-equal; payload `data` semantically equal to `events.data` |
| `c03-source-refs` | the 3 `event_sources` rows surface as payload `source_ref` (canvas/call branch rules); no other event carries one |
| `c04-transcript` | the 1 `transcript_failures` row surfaces as payload `transcript` (findings bracket rendering, `is_command` flag string); no other event carries one |
| `c05-nodes-clocks` | 18 `ingest_nodes`: born float-equal; EVERY winning clock `[t, event_id, value]` ↔ `{clock, t, value:{kind,value}}` (flag/text/node/amount decoding); denormalized `parent_id` |
| `c06-managed` | 3 rows: beta archive (native event id), gamma delete tombstone (terminal, event_id NULL), delta local tie-win active (event_id NULL) |
| `c07-quarantine` | 1 row: pending, revision 2, `dispatch='forbidden'`, full provenance (run uuid, created, next_check, warning_count) vs the backup `explanations` row |
| `c08-counts-head` | forests 1 row (`main`, head 0 — NEW watermark); journal EMPTY; conversations 5; nodes 18; node_events 34; ingest_meta source_revision 2; workspaces 2; membership_grants 12; legacy_order 34; `import_audit` sha == the ACTUAL backup sha256 + 34/18/3 |
| `c09-no-fabricated-effects` | receipts/audit/journal/creations/creation_refusals/managed_state/manage_*/explanation_*/node_graves/V1-events ALL zero |
| `c10-visibility-claims` | beta+gamma archived+hidden; alpha/delta/epsilon visible; every conversation `owner_id` NULL, `claim_rev` 0 |

Encoding-boundary equality rules (ProducerJson contract; documented in the module):
integral doubles compare by float equality (integer rendering), flags as
`"true"/"false"` strings, amounts as canonical numbers; everything else (strings,
key sets, lengths, order) is exact. B renders pre-encoded values INSERTED RAW,
so the wire shapes are: transcript `findings` = a real JSON array of
`[label, where]` pairs (never a bracket-rendered STRING), flag clock values =
JSON booleans (the pre-encoded `"true"/"false"` is unquoted on render — the
comparator accepts both forms; `sem_eq` bridges the boundary), text/node clock
values = plain strings. Clock values arrive from the record AFTER `json.loads`
of the `ingest_nodes.record` column — the record WIRE renders text/node values
as quoted JSON strings, but the record parse already decodes them to plain
Python strings; the comparator compares those directly and NEVER re-decodes (a
second `json.loads` on a plain word is a JSONDecodeError). Amount fields
(`AMOUNT_FIELDS` incl. `progress`) render integral doubles in INTEGER form;
float equality bridges the int/float boundary. Verified H4 run 3: c01–c10 all
pass against the real import.

`drain_queued.py` (isolated synthetic env; the REAL `darkforest.web.ingestion`
reducer; the evidence backup is only COPIED, never altered):

* restore: fresh work dir ← backup copy; `PRAGMA integrity_check` ok; 34 events;
* drain 1 (queued.json in order): `dup-1` exact replay + `en-1` plain replay are
  merge no-ops (rows byte-identical, no `source_revision` bump); `queued-fresh-1`
  commits exactly once → 35 events;
* drain 2 (same array again): all three are now duplicates → still 35 events,
  `queued-fresh-1` count 1, max rowid 35, dupes unchanged, revision unchanged;
* integrity ok throughout; one fresh + duplicates suppressed proven.

## 6. Negative controls (expected closed outcomes; all on the EMPTY stage except #6)

| Control | Setup | Expected |
|---|---|---|
| `changed-source` | backup COPY with one structure-preserving byte flip (inside a cell payload string; integrity+schema stay valid), pinned by the ORIGINAL sha | importer rc 1, `source-sha256-mismatch`; stage EMPTY; no output files |
| `malformed-source` | COPY with one invalid event kind, pinned by the COPY's own sha (validation reaches the row) | rc 1, `event-invalid`; stage EMPTY; no outputs |
| `oracle-present` | run dir carrying `oracle.json` | rc 1, `oracle-present` (refused BEFORE guard/source reads); stage EMPTY |
| `nested-run-dir` | run dir not directly under `target/verification` | rc 1, `run-dir-invalid`; stage EMPTY |
| `constraint-rollback` | guarded psql transaction: insert `__m5_neg__` into `forests` (TEXT PK — NO sequence touched), then a duplicate insert inside a DO block whose handler RE-RAISES with SQLSTATE embedded; ON_ERROR_STOP aborts | psql rc ≠ 0 AND bounded stderr carries the control's closed token `m5-control-sqlstate-23505` (the INTENDED SQLSTATE 23505 unique_violation on the exact insert — never an arbitrary rc); transaction rolled back; stage EMPTY; zero sentinel rows; `m5_rehearsal` schema absent |
| `nonempty-refusal` (post-write) | import into the WRITTEN darkforest stage | rc 1, `target-not-empty`; stage counts UNCHANGED by the refused attempt; head ≥ 1 |

No unsafe Docker tests: controls only ever use the tracked run-owned container via
the guarded local-trust psql shape; nothing starts/stops/creates/removes a container
beyond the lifecycle; nothing is deleted afterwards.

## 7. summary.json for F (stable named minimum inventory)

`summary.py` enforces the FIXED 32-phase `PHASE_ORDER` (stable names, frozen order —
§1) against the append-only `phases.rc` ledger: a phase that is MISSING, DUPLICATED,
SKIPPED or ERRORED makes `ok=false` and fails the gate. Collected measurements
(bounded numbers/flags/closed ids only):

* `fixture`: selfcheck_total, wal_main_only_events (0), wal_backup_events (34),
  wal_committed_events (34), counts (34/18/3/3/1/1/2), version_recompute (40),
  backup_sha256, byte_identical;
* `offline_transform`: pass/fail counts + source sha + transform counts;
* `phases.<phase>`: ok + checks_total + failures + counts map for
  bootstrap/shadow/write/recover;
* `imports.<db>`: B report counts + source_sha256 + digest-table count;
* `compare`: per-check ok lists + measurements (rows compared, sha);
* `digest_compare`: tables compared + mismatch count;
* `drain`: events before/after each drain, fresh_committed, max_rowid, revision;
* `controls.<name>`: ok + importer rc/code + stage-empty/unchanged measurements.

COUNT VALIDATION (not just failure==0): every collected artifact is validated
against frozen minimums before `ok=true` — fixture 51/51 + WAL 0-vs-34 + counts
34/18/3 + version 40 + byte identity; B3 transform pass==10/fail==0;
`offline_check` enforced via its rc (its 26 checks exit 1 on ANY failure — the
rc IS the count proof); each C phase re-validated INDEPENDENTLY against the
frozen `check_phase` inventory (missing/duplicate/non-ok/malformed ALL fail)
plus bootstrap 9+9 migrations / 2 databases; compare checks == exactly c01–c10
all ok with 34/18/3 compared; drain == exactly the 9 named checks all ok with
one-fresh + 35-events-after-each-drain; every control ok with its closed code /
SQLSTATE-proof fields (constraint-rollback `sqlstate_proven` + zero sentinel
rows; nonempty-refusal `counts_unchanged` + head ≥ 1); digest compare ok with
≥ 1 table and 0 mismatches; both imports at 34/18/3/34/18 AND carrying the SAME
backup sha as the fixture evidence (cross-artifact sha equality). `validation_notes`
records each validation outcome by name; `artifacts_missing` lists any artifact
that failed validation or is absent.

`meta.txt` (sanitized): run_id, start/end UTC, phase count, gate_phase_rc,
aux_failed, postlude_ok, evidence path. Final gate exit = phases ∧ summary ∧ aux ∧
postlude (faithful; a nonzero phase rc is never masked).

## 8. Integration points

* **A (fixture)**: consumed via `tools/migration/legacy/fixture.py RUN_DIR` only —
  run as a CHILD of RUN_DIR (the fixture's path policy accepts any `m5-*` path under
  `target/verification`), then renamed no-overwrite into `RUN_DIR/legacy/`. A's
  paths are never edited.
* **B (importer)**: consumed via `python3 tools/migration/importer/__main__.py`
  (`preflight`/`import`/`digest`/`assert-equality`) exactly per importer.md §2; the
  gate plays the RUNNING-GUARD role (token writing, lifecycle ownership). B's paths
  are never edited.
* **C (rehearsal)**: the frozen API of [runtime.md](runtime.md) /
  `M5Rehearsal.scala` — `java -cp <server/Test/fullClasspath>
  darkforest.server.M5Rehearsal PHASE RUN_DIR` with `DF_M5_SYNTHETIC=1` + guarded
  `DF_PG_*`; RUN_DIR/legacy inputs; `<phase>.json` reports; `m5_shadow`/`m5_restore`
  database names are C's fixed constants and H creates them (template0) — C never
  creates/drops databases. The strict C ordering (runtime.md §2: H fixture+shadow-db →
  bootstrap → B import → shadow → write → H dump/restore → recover) is preserved by
  the gate; the gate's additional H/B controls are interleaved without reordering any
  C or B phase. Compatibility note: the V6 `routing_stamp` singleton (migration-seeded,
  exactly one row) is excluded from the gate's empty-stage and no-effects closed lists
  by design (C's bootstrap and B's EMPTY_REQUIRED exclude it the same way).
* **F**: dispatches `tools/migration/run` (no args) exactly once per run; aggregates
  `summary.json` + `meta.txt`; wires `./verify migration` (F's task).
* **Coordinator**: execution slot assignment (granted — H3 at 06:56:55 UTC;
  executed; see header + ledger A4).

## 9. Remaining questions / known bounded divergences (honest accounting)

1. **C's `write`/`recover` classes and runtime.md LANDED**
   (`M5RehearsalWrite.scala`, `M5RehearsalRecover.scala`, `tools/migration/runtime.md`);
   the gate codes against that frozen contract. Compilation and execution were
   assigned and ran (H3 slot; see header): the early runs failed closed at
   `sbt_classpath` (rc=1 ×2) while the test sources did not yet compile, and the
   C4 green run (32/32) proves the classpath/compile path end to end.
   Historical: the line was STATIC until the slot was granted.
2. **C's write-phase measurement surface** (head advance, claim/receipt counts,
   fake-Canvas ledger lines) is consumed via the phase JSON `counts` map only — the
   gate does not interpret scenario internals; C's JSON is the contract.
3. **`nonempty-refusal` interpretation**: "nonempty refusal and replay after writes"
   is implemented as (a) import refusal into the written stage with unchanged
   counts + head ≥ 1, and (b) the shadow-stage replay-isolation re-check
   (phases 28–29). The queued replay AFTER writes is C's write-phase dedup proof
   (phase 26); the gate does not duplicate it.
4. **Fractional double rendering / ujson agreement** remains B's documented
   open item (importer.md §11.1); H's comparison uses float equality at the
   encoding boundary and fails closed on non-finite values.
5. **V6 routing-stamp counters** in digests depend on statement counts (B's §11.3);
   identical scripts → identical counters, so the digest controls stay valid.
6. **First real PG runs were mechanical, as anticipated** (B's §11.5): the
   H3/C3/H4 failures (retained + tabulated in ledger A4) surfaced and were fixed
   fail-closed — e.g. H4's shadow `s11` `session:enrich` (`tool_label`) was fixed
   by C4's redaction-set correction (public M3 exact equality) → 32/32 green.
   Residual mechanical risk stays fail-closed by this contract: every fix must
   preserve every fail-closed assertion.
7. **`docs/milestones/m5.md` ledger** is worker A's alone; this gate adds no ledger
   entries (the coordinator/scribe does that).
8. **C2's parallel strict-duplicate checks**: the gate-side `check_phase` inventory
   enforces the SAME rule from the gate (every required id present EXACTLY once;
   duplicates fail closed). The frozen minimum inventory is a FLOOR: checks C2 adds
   beyond it are allowed (they must still be ok), but if C2 RENAMES or REMOVES a
   frozen id the gate fails closed until worker H updates `check_phase.PHASE_CHECKS`
   (owned path) against the new sources + runtime.md — that update is a gate-side
   contract change and goes through H first.
9. **H2 corrections applied in the STATIC round** (historical — H1/H2 were
   static-only; execution was assigned afterwards and ran; see header +
   ledger A4): `iso` shell function removed in
   favour of the exact `env -i PATH=/usr/bin:/bin` args array (`ISO_ENV`) — `timeout`
   runs EXTERNAL programs only, a function there would rc-127; `/usr/bin/docker`
   pinned + remote-context refusal + exact local image-id pin (no pull; verified
   present); foreground JVM `-XX:ActiveProcessorCount=2 -Xmx768m`; `check_phase`
   frozen minimum named inventory + distinctness + count pins; `summary` count
   validation; constraint-rollback SQLSTATE-23505 proof; pg.py owned-id shape
   enforcement; extensionless names in the pre/post manifest allowlist.

**FROZEN** after this report: the API in §2, the inventory in §1/§7 and the control
table in §6 are the contract F and the execution slot consume. Any content change goes
through worker H first (owned paths only); the document itself was transferred to
the integration scribe for the A5 static sync only.
