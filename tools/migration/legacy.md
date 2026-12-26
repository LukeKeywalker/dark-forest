# tools/migration/legacy.md — M5-A legacy fixture contract (worker A)

> **Contract for the M5 legacy WAL-inclusive import line. Owner: worker A
> (doc transferred to the integration scribe for the A5 static sync only).
> Consumer: worker B (PostgreSQL importer, line B). Status: EXECUTED — the
> fixture ran green in the A2 slot (`m5-legacy-A2-r3`/`-r4`: 51/51
> self-checks each, rc=0, all seven artifacts byte-identical; failure evidence
> `r1`/`r2` preserved, never overwritten) and is consumed by the H gate
> (`fixture_r1`/`fixture_r2`/`fixture_validate` phases) and by B's importer
> via `backup.sqlite`. The line is COMPLETE — integrated via C4
> (`m5-migration-20261224T072905Z-3163137`, 32/32 green). Historical note:
> this contract and the implementation were authored STATIC-only first; the
> full execution record is in the ledger (`docs/milestones/m5.md`, entries
> 06:31–06:41 UTC + A4). Everything here is synthetic:
> invented event/node IDs, UUIDs, frozen clocks, a fake Canvas identity set.
> No production data, services, credentials or live dashboard state are touched.**

Related: [rewrite plan §7](../../docs/dark-forest-rewrite.md),
[e2e runbook](../../docs/dark-forest-e2e.md) ("Reload, migration and
deployment"), [milestone ledger](../../docs/milestones/m5.md),
[M4 FINAL handoff](../../docs/milestones/m4.md).

## 1. What this tool is

A deterministic, bounded, synthetic-only fixture that exercises the **real**
existing Python legacy stack (`darkforest.web.database.setup`,
`darkforest.web.ingestion.ingest`, `darkforest.web.snapshot.snapshot`,
`darkforest.web.history.history`, `darkforest.web.history_explanations.*`,
`darkforest.web.management.record_action`) — **no edits to the legacy code** —
and produces the migration inputs and the old-side oracle for M5:

1. a SQLite dashboard database in **WAL journal mode** whose committed content
   lives (deliberately) **only in the WAL** at backup time;
2. `backup.sqlite` — a consistent full backup taken through the **SQLite backup
   API with a writer connection open**, proven to contain committed data that a
   main-file-only read would miss (plus integrity checks);
3. `oracle.json` — a **fixed-time, read-only** export of the old side: the
   actual snapshot projection, sampled histories, badges, tree ordering,
   visibility of hidden records/counts, row counts and job state;
4. `expectations.json` — hand-authored expectations for every pinned behavior;
5. `retries.json` — queued-retries sidecar (pending/explanation job reconciliation
   inputs for B);
6. `queued.json` — queued observer delivery recipe (valid producer-event array;
   C drains it through BOTH the legacy and the new ingest to prove dedup);
7. `selfcheck.json` — bounded self-verification results (each check compares the
   reducer-derived observation against the hand-authored expectation);
8. `meta.json` — run metadata (UTC run time, interpreter/SQLite versions,
   constants, argv). No fixture content depends on wall-clock time.

## 2. CLI (exact)

```sh
env -i PATH=/usr/bin:/bin python3 -B tools/migration/legacy/fixture.py RUN_DIR
```

- **Mandatory isolated environment:** run under `env -i` with
  `PATH=/usr/bin:/bin` — no secrets, no key access, no real service env is
  visible to the legacy imports. The fixture additionally removes every
  `DARKFOREST_*`/`CANVAS_ORIGIN`/`XDG_STATE_HOME` service variable before
  importing the legacy settings module.
- **Secure output path (fail closed, exit 2):** `RUN_DIR` must be a fresh
  `m5-*` directory directly under `target/verification/` — no `..` traversal,
  no symlinked path components, no reuse of an existing directory. Created
  `0700`; every evidence file is hardened to `0600` and directories to `0700`
  after the run. The fixture never touches any other location.
- Exit codes: `0` success (all self-checks pass); `1` a self-check failed or an
  invariant was violated (nothing is silently downgraded); `2` bad invocation
  (path policy violation, RUN_DIR exists, wrong argument count).
- It creates `RUN_DIR`, `RUN_DIR/state/` and `RUN_DIR/wal-proof/` itself.
- Recommended slugs (M5 pattern): `target/verification/m5-legacy-A2-rN` —
  unique per run; every failure keeps its own evidence directory.
- The process is fully isolated **before** importing `darkforest`:
  `DARKFOREST_STATE_DIR`, `DARKFOREST_DB`, `DARKFOREST_KEY_FILE` point inside
  `RUN_DIR`; `CANVAS_ORIGIN` unset; `STALE_SECONDS=60`, `STALL_SECONDS=300`
  pinned. No network, no sockets, no Canvas calls (`MANAGE_SOCKET` unset; the
  fixture never calls `management.manage`/`dispatch` — only the pure
  `record_action` reducer and ingest-driven archive events).
- Determinism: `time.time` is frozen in-process to `NOW = 1767225600.0`
  (2026-01-01T00:00:00Z) for every reducer/snapshot/job call; `uuid4` inside
  `darkforest.web.history_explanations` is replaced by a deterministic counter
  (`00000000-0000-4000-8000-0000000000NN`). Event data, ingestion order, batch
  boundaries and the JSON serialization (sorted keys) are fixed in code.
- Time model: every event `t = NOW - offset` with offsets 20–900 (seconds
  before the frozen now), so badge/run-time arithmetic is exact and all `t`
  are positive finite floats. **Offset direction:** a LARGER offset is an
  OLDER timestamp (and a LARGER `born` is NEWER). Offsets are pinned per event
  in `events.py`; the queued fresh event pins `t = NOW + 60`.

## 3. Pinned synthetic identity (shared data IDs — B must use these)

| Constant | Value | Meaning |
|---|---|---|
| `NOW` | `1767225600.0` | frozen clock for snapshot/badges/jobs |
| `STALE` / `STALL` | `60` / `300` | badge budgets (same as legacy defaults) |
| `CID_ALPHA` | `00000000-0000-0000-0000-000000000065` (UUID int 101) | active workspace canvas, **workspace `oak`**; run_seconds 130; clean badge; newest canvas root |
| `CID_BETA` | `00000000-0000-0000-0000-000000000066` (int 102) | **archived** canvas, workspace `maple` (native metadata event @700) + hidden subtree |
| `CID_GAMMA` | `00000000-0000-0000-0000-000000000067` (int 103) | **delete tombstone** canvas, workspace `maple` (terminal `managed` row) + hidden child |
| `CID_DELTA` | `00000000-0000-0000-0000-000000000068` (int 104) | workspace `maple`; archive @690 then **local tie-win `active` @690/event_id NULL** → visible; oldest canvas root |
| `CID_EPSILON` | `00000000-0000-0000-0000-000000000069` (int 105) | workspace `maple`; visible canvas whose `parent` points at a hidden session → parent stripped, `topLevelCanvas` true |
| `CALL_A` | `"a1" * 32` (64 hex) | tool-scope source call key (session:enrich) |
| `CALL_B` | `"b2" * 32` | second call key (negative/conflict checks) |
| `OUTCOME_X` | `"f3" * 32` (64 hex) | failed-outcome anchor for history sampling |
| Source event IDs | `src-alpha-1`, `src-alpha-2` | `SOURCE_ID`-shaped refs on canvas events |

Nodes (18 total): canvases `canvas:<CID_*>` ×5; sessions `alpha-work`,
`beta-work`, `beta-deep`, `gamma-work`, `epsilon-work`, `clocks`, `clock-tie`,
`late`, `hang`, `failed-then-turn`, `turn-then-failed`, `enrich` (parent
`canvas:CID_ALPHA`), `dup`. Full event-by-event table: `expectations.json`
(`events` section) and the module docstring of `tools/migration/legacy/events.py`.

Ancestry (M5-A2): every session except the already-hidden ones (`beta-work`,
`beta-deep`, `gamma-work`) has a valid VISIBLE canvas ancestry — the formerly
unparented `clocks`/`late`/`failed-then-turn`/`dup` attach to canvas alpha,
`clock-tie`/`hang`/`turn-then-failed` to canvas delta; replays repeat the
committed data identically. `epsilon-work` stays under the visible epsilon
canvas, and canvas epsilon itself keeps the hidden-parent strip case. Every
canvas carries its conversation uuid and workspace pin (oak on alpha, maple on
the other canvases).

Shared identity pins for the NEW-side staging (B/C; the legacy schema has no
membership/claim tables, so these are contract data, not fixture rows):
forest **main**; workspaces **oak** (alpha) and **maple** (all other canvases);
**ana**: read+claim+**plant**, **ben**: read+claim, **rae**: read — granted on
oak and maple. B/C seed these on the PostgreSQL staging side and compare
projections, not legacy rows.

## 4. Outputs in `RUN_DIR` (exact names)

| Path | Producer | Consumed by |
|---|---|---|
| `state/dashboard.sqlite` (+`-wal`,`-shm` while the writer is open) | real legacy reducer | fixture only; **not** the migration input |
| `backup.sqlite` | SQLite backup API, writer open | **B imports DIRECTLY from this file** (real legacy schema, not the oracle) |
| `wal-proof/main-only.sqlite` | byte copy of the main DB file taken while committed content is still WAL-only | evidence only (proves the main-only gap) |
| `oracle.json` | fixed-time read-only export | B comparison + C parity |
| `expectations.json` | hand-authored | B comparison + self-checks |
| `retries.json` | job/retry sidecar | B job reconciliation |
| `queued.json` | queued observer delivery recipe (valid producer events; NOT mixed with the backup) | C drain/dedup via legacy AND new |
| `selfcheck.json` | bounded self-verification | coordinator/test slot |
| `meta.json` | run metadata | coordinator/test slot |

### 4.1 `backup.sqlite` contract for B

- Real legacy schema, exactly as `darkforest.web.database.setup()` creates it:
  `events`, `nodes`, `managed`, `source_revision`, `event_sources`,
  `transcript_failures`, `explanations` (+ their indexes). Column names/types
  unchanged; `nodes.fields` / `events.data` are JSON text; clocks are
  `[t, event_id, value]` triples.
- `journal_mode` of the backup is `delete`: the backup inherits the source WAL
  header, so the fixture explicitly normalizes it after the capture
  (`wal.normalize_backup_journal`). B must not assume WAL on the backup.
- Connection pattern (M5-A2 empirical finding): the legacy `setup()` runs
  FIRST (it initializes the file and engages WAL); the persistent guard
  connection with `wal_autocheckpoint=0` is opened only afterwards — a
  connection opened against a missing file is not registered by SQLite, and
  the next close would checkpoint everything into the main file.
- Content = every committed row at backup time, including everything that was
  WAL-only: 34 `events` rows, 18 `nodes` rows, 3 `managed` rows, 3
  `event_sources` rows, 1 `transcript_failures` row, 1 `explanations` row
  (status `pending`, revision 2 after the queued retry), `source_revision`
  version 2. Exact expected values live in `expectations.json` (`counts`).
- Consistency: taken in one read transaction through a live writer connection;
  `PRAGMA integrity_check` must return `ok` (recorded in `oracle.json`
  `wal_proof`). B may additionally re-verify integrity after import.
- B must treat `backup.sqlite` as read-only evidence; never write to it.

### 4.2 `oracle.json` schema (comparison schema — B and C compare against this)

```jsonc
{
  "schema_version": 1,
  "frozen_now": 1767225600.0,
  "snapshot": {                      // EXACT output of darkforest.web.snapshot.snapshot() at frozen NOW
    "nodes": [ /* {id, born, badge, parent?, conversation?, state?, activity?,
                 progress?, summary?, run_seconds?, topLevelCanvas?, url?} */ ],
    "version": <int>,                // reducer version counter (see 4.3)
    "time": 1767225600.0,
    "capabilities": {"management": false, "explanations": false, "plant": false},
    "canvas_origin": ""
  },
  "sampled_histories": {             // EXACT output of darkforest.web.history.history()
    "session:enrich": [ [t, kind, data, meta?] , ... ],        // tool evidence + meta: pending job + transcript-scope source_ref
    "session:alpha-work": [ ... ],                             // plain newest-first rows, no meta
    "session:turn-then-failed": [ ... ],                       // failed outcome merged with rate_limit diagnostic
    "session:clock-tie": [ ... ],                              // same-time tie: equal t ordered by id DESC
    "canvas:<CID_BETA>": [],         // hidden → refusal is an empty list
    "session:beta-work": []          // descendant of hidden canvas → []
  },
  "tree_order": [ "<node id>", ... ],// RAW ORDER BY born, node over ALL nodes rows (pre-visibility).
                                    // NOT the UI tree order — do not equate the two.
  "ui_dfs_order": [ "<node id>", ... ],// TRUE visible legacy UI render order: pre-order DFS over
                                    // forest.js priorityRank/compareBranches (canvas roots born DESC
                                    // newest first; sessions by propagated severity rank, born ASC, id;
                                    // mirrors the snapshot at default filters; hand pinned)
  "visibility": {
    "hidden_canvases": ["canvas:<CID_BETA>", "canvas:<CID_GAMMA>"],
    "hidden_node_ids": [ ... sorted ... ],   // 5 nodes vanish from the snapshot
    "managed_rows": [ {"conversation": ..., "action": ..., "changed": ..., "event_id": ...} ],
    "counts": {"node_rows": 18, "visible_nodes": 13, "hidden_nodes": 5,
               "managed_rows": 3, "hidden_managed_rows": 2}
  },
  "counts": {                        // independent SQL reads over backup.sqlite
    "events": 34, "nodes": 18, "managed": 3, "event_sources": 3,
    "transcript_failures": 1, "explanations": 1, "source_revision_version": 2
  },
  "jobs": [                          // explanations rows (B reconciliation input)
    {"event": "en-1", "node": "session:enrich", "conversation": "<CID_ALPHA>",
     "status": "pending", "revision": 2, "run": "<deterministic uuid>",
     "next_check": 1767225600.0, "warning_count": 0}
  ],
  "wal_proof": {
    "journal_mode_live": "wal",
    "backup_journal_normalized": "delete",     // normalized after the backup
    "autocheckpoint": 0,
    "committed_events": 34,
    "max_event_rowid": 34,
    "main_only_events_table_present": true,    // setup's schema checkpointed into main
    "main_only_events_rows": 0,                // committed events are WAL-only: gap proven
    "main_only_integrity": "ok",
    "backup_events_rows": 34,                  // backup API saw the WAL-only commits
    "backup_integrity": "ok",
    "writer_was_open": true
  },
  "version_recompute": 40,           // independent: max rowid + hidden + source rev + Σ explanations rev
  "canvas_meta": {                   // independent read: workspace + conversation per canvas (clock values)
    "canvas:<CID_ALPHA>": {"workspace": "oak", "conversation": "<CID_ALPHA>"}, ...
  },
  "unparented_sessions": 0,          // ancestry invariant: every session has a parent
  "queued_fresh_committed": 0,       // queued.json is never mixed into the backup
  "node_clocks": {                   // independent read of nodes.fields (winning [t, id, value] clocks)
    "session:clocks": {"state": [...], "activity": [...]},
    "session:clock-tie": {"summary": [...]},
    "session:late": {"state": [...]}
  },
  "stored": {                        // independent spot reads over backup.sqlite
    "enrich_data": {...},            // en-1 events.data after enrichment (first-seen labels win)
    "dup_committed": {...},          // committed dup-1 row (id/node/t/kind/data) — the queued exact duplicate
    "event_sources": [...],          // all 3 source rows incl parsed ref
    "transcript_failure": {...}      // en-1 evidence with the filled input
  },
  "selfcheck_passed": true
}
```

`url` is absent because `CANVAS_ORIGIN` is unset; B/C must not require it.

### 4.3 Version counter (independent recompute)

`snapshot.version = max(events.rowid) + len(hidden_canvases) + source_revision.version + sum(explanations.revision)`.
For the pinned fixture this evaluates to `34 + 2 + 2 + 2 = 40`. `oracle.json`
records the reducer value; the self-check recomputes it from independent SQL
over the **backup** and compares. B may reuse the same formula when comparing
staged state; any difference needs a documented explanation (rewrite §7).

### 4.4 `retries.json` (queued-retries sidecar)

Documents the explanation-job lifecycle the fixture produced, so B can
reconcile in-flight jobs before enabling workers (rewrite §7):

```jsonc
{
  "schema_version": 1,
  "steps": [
    {"step": "create",  "event": "en-1", "status": "pending", "revision": 1,
     "note": "request_job(start=True) at frozen NOW; run=<uuid 01>"},
    {"step": "simulate_prior_failure", "event": "en-1",
     "note": "row forced to status='failed', next_check=NOW-10 (direct SQL on the real schema; the legacy worker socket is never contacted)"},
    {"step": "queued_retry", "event": "en-1", "status": "pending", "revision": 2,
     "note": "request_job(start=True, retry=True) re-queues the failed job; run=<uuid 05 — the deterministic counter also advances on the ignored INSERT OR IGNORE and the ready-refresh UPDATE inside request_job>"}
  ],
  "final": { ...same shape as oracle.jobs[0]... }
}
```

B's reconciliation rule: for every `explanations` row in the imported data,
carry `status`/`revision`/`run` across; a `pending` row whose `next_check` is
in the past is a queued retry candidate, never auto-executed (no external
actions in M5 scope).

### 4.5 `queued.json` (queued observer delivery recipe — C)

A **bare JSON array of valid producer events** (legacy event shape; every
event passes `darkforest.web.ingestion.validate`). This is an explicit queued
observer delivery recipe — distinct from the job retry sidecar — that C drains
through BOTH the legacy ingest and the new ingest to prove dedup. It is never
committed to the fixture database and never mixed with `backup.sqlite`
(self-check `queued.not-mixed-with-backup` proves `queued-fresh-1` is absent
from the backup and the event count stays 34).

```jsonc
[
  // Q1: EXACT duplicate of committed input (dup-1 as committed, incl. parent)
  //     → legacy: INSERT OR IGNORE + merge no-op; new side: dedup by event id.
  {"id": "dup-1", "node": "session:dup", "t": NOW-450, "kind": "activity",
   "data": {"activity": "reading", "progress": NOW-450, "parent": CANVAS_ALPHA}},
  // Q2: replay of committed en-1 (plain data) → merge no-op; stored source /
  //     transcript / labels untouched.
  {"id": "en-1", "node": "session:enrich", "t": NOW-590, "kind": "tool error",
   "data": {"progress": NOW-590, "activity_summary": "first", "parent": CANVAS_ALPHA}},
  // Q3: FRESH id after cutover: t pinned 60s AFTER the frozen now; each side
  //     must accept it exactly once (dedup by event id), never twice.
  {"id": "queued-fresh-1", "node": "session:dup", "t": NOW+60, "kind": "activity",
   "data": {"activity": "reading", "progress": NOW+60}}
]
```

C's drain rule: deliver the array in order to each side; expect Q1/Q2 to be
idempotent no-ops and Q3 to land exactly once; compare the resulting
projections for equality.

## 5. Behaviors pinned (coverage map)

| Requirement | Fixture element | Where checked |
|---|---|---|
| WAL mode + committed WAL-only content | `setup()` first, then guard connection (`wal_autocheckpoint=0`); ingest commits; main-file copy carries schema but 0 events | `wal_proof`, self-check |
| Backup API with writer open | `source.backup(target)` while writer connection open; integrity + row-count equality vs live reader | `wal_proof`, self-check |
| Duplicate delivery | `dup-1` ingested twice (identical) → one row, no version bump | self-check |
| Late enrichment | `en-1` replayed with `tool_label`/source/transcript fill-in; first-seen labels win | `sampled_histories`, counts |
| Conflicting replay | immutable-field change and conflicting source → `ValueError`, whole batch rolled back (atomic) | negative checks |
| Out-of-order / late older-t | `clocks`, `late` nodes: birth = min t; older-t never displaces newer field clocks | `snapshot`/`tree_order`, self-check |
| Winning field clocks (id tie-break) | `clock-tie`: same t, larger id wins regardless of ingest order | self-check |
| Birth | `born` = min event t per node (e.g. `clocks` 100) | `snapshot` |
| Archive precedence | beta archived by native event @700; OLDER-t `active` attempt (offset 750) loses | `visibility` |
| Local tie-win | delta: local `active` @690 with NULL event_id beats native archive @690 | `visibility` |
| Delete tombstone terminal | gamma: `delete` @680 survives later `active` @660 and `archive` @650 | `visibility` |
| Nearest Canvas visibility | beta subtree (child+grandchild) hidden via `owning_canvas`; history refusal `[]` | `visibility`, `sampled_histories` |
| Parent strip / topLevelCanvas | epsilon visible with hidden parent → `parent` removed, `topLevelCanvas` true | `snapshot` |
| Badges | clean (`alpha`, `alpha-work`), `stale` (`epsilon-work`, `clocks`, `late`, `failed-then-turn`), `possibly hung` (`hang`), `confirmed error` (`turn-then-failed`), `_failed`/`_turn` precedence | `snapshot` |
| run_seconds | alpha 100 + 30 = 130 across running/finished/running; 0 elsewhere | `snapshot` |
| Source evidence | `al-source`/`al-read` canvas refs (direct conversation), `en-1` tool-scope ref + transcript evidence | `event_sources`, `sampled_histories` meta |
| Pending job | `request_job(start=True)` → `pending`, deterministic run uuid | `jobs`, `retries.json` |
| Queued retries | forced prior failure → `request_job(retry=True)` re-queues, revision 2 | `jobs`, `retries.json` |
| Tree ordering | `ORDER BY born, node` full order pinned by hand (RAW birth order) | `tree_order` |
| True visible UI DFS order | forest.js `priorityRank`/`compareBranches` mirror: canvas roots born DESC (newest first), sessions by propagated severity rank / born ASC / id; hand pinned; NOT equated with raw SQL birth order | `ui_dfs_order` |
| Diagnostic merge | `OUTCOME_X` failed outcome merges `tf-3` rate_limit diagnostic in history | `sampled_histories` |
| Same-time history tie | `clock-tie`: equal t rows ordered by id DESC | `sampled_histories` |
| True turn supersedes failed | `ft-2`/`tf-1` are kind `turn` (state running) → `_turn` clock; older `_failed` stays, newer `_failed` wins | `snapshot`, `node_clocks` |
| Ancestry | every non-hidden session has a visible canvas parent (replays identical); `unparented_sessions == 0` | `snapshot`, independent read |
| Workspace + conversation pins | oak on alpha, maple on the other canvases; conversation uuid on ALL canvases | `canvas_meta` |
| Queued observer recipe | `queued.json`: exact committed duplicates + one fresh post-cutover id; never mixed with backup | `queued.json`, self-checks |
| `_failed`/`_turn` precedence | `failed-then-turn` stays running (stale badge); `turn-then-failed` flips to confirmed error | `snapshot` |

## 6. Negative checks (all bounded; each must raise/refuse and leave the DB unchanged)

Checks 1–5 run on a **separate throwaway database** (`state/negative.sqlite`)
so rejected input can never touch the fixture database; each one asserts the
legacy reducer raised AND the committed row counts are identical around the
failed call (atomic batch rollback):

1. conflicting replay (changed `progress` on `en-1`) + a fresh valid event in
   the same batch → `ValueError("conflicting replay")`; **neither** row stored
   (atomic batch rollback).
2. conflicting source ref (`CALL_B` vs stored `CALL_A`) on `en-1` →
   `ValueError("conflicting source")`; stored source unchanged.
3. parent cycle (`cyc-a` ↔ `cyc-b` in one batch) → `ValueError("parent cycle")`;
   both nodes absent.
4. invalid event (`t <= 0`) → `ValueError`; nothing stored.
5. unknown kind → `ValueError`; nothing stored.

Checks 6–7 are assertions in the bounded self-check over the fixed-time export
(and its independent backup reads), not raising checks:

6. `history()` on the hidden canvas and its descendant returns `[]` (refusal,
   not an error) — `histories.hidden-refusal`.
7. `record_action` precedence: older-t `active` on beta does not un-archive;
   the gamma delete tombstone is terminal against later `active`/`archive`;
   delta's confirmed local `active` wins the exact timestamp tie —
   `managed.archive-precedence-tie-tombstone`.

## 7. Coordination notes (A ↔ B)

- **B imports DIRECTLY from `backup.sqlite`** — the real legacy schema — not
  from `oracle.json`. The oracle is only the comparison target.
- Shared pins between A and B: the IDs in §3, the `counts` in §4.1/§4.2, the
  `jobs`/`retries.json` reconciliation inputs, and the version formula §4.3.
- Run-twice rehearsal (M5 scope): run the fixture twice into two fresh
  `target/verification/m5-*` directories; `backup.sqlite`, `oracle.json`,
  `expectations.json`, `retries.json`, `queued.json`, `selfcheck.json` and
  `wal-proof/main-only.sqlite` must be byte-identical across runs (`meta.json`
  wall-clock excluded). **Executed in the A2 slot: `m5-legacy-A2-r3` vs
  `m5-legacy-A2-r4` — all seven artifacts byte-identical, 51/51 self-checks
  each, rc=0.** Failures keep their own evidence directories (r1: validate
  failure on a 128-char `OUTCOME_X`; r2: 14 self-check failures — WAL
  checkpoint ordering, offset direction, clock-triple extraction, DFS pin;
  all preserved, sanitized).
- B must not write to anything under `tools/migration/legacy/`; A must not write
  the importer. Interface changes go through this file first.
- **Line status: COMPLETE** — B integrated via C4 (32/32 green,
  `m5-migration-20261224T072905Z-3163137`; ledger A4). The fixture itself
  stays frozen; no further A edits.

## 8. Module layout (owned paths)

```
tools/migration/legacy.md            this contract
tools/migration/legacy/fixture.py    CLI entry + orchestration (exit codes §2)
tools/migration/legacy/env.py        isolation env, frozen clock, deterministic uuid, repo-root sys.path
tools/migration/legacy/events.py     synthetic event/batch definitions + identity constants (pinned §3)
tools/migration/legacy/wal.py        WAL guard connection, main-only proof, backup API, journal normalization
tools/migration/legacy/oracle.py     fixed-time read-only export (snapshot/histories/order/visibility/counts/jobs)
tools/migration/legacy/expect.py     hand-authored expectations + negative checks + bounded self-checks
tools/migration/legacy/__init__.py   package marker
```

No file outside `tools/migration/legacy/`, this document and
`docs/milestones/m5.md` is touched. The legacy `darkforest/` tree is imported,
never modified.
