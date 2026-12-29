# M9 integration lane — `tools/m9/audit/` (STATIC DRAFT; NOT executed)

Owner: the M9 integration lane (assigned area: `tools/m9/audit/`, `e2e/m9/`,
`M9`-prefixed server suites). Every file here is NEW; no existing guard, build,
coverage, support or lane file was edited. Nothing in this directory was
executed, built, linked or accepted by the writing lane — the M9 coordinator
owns every gate after freeze.

## Contents

| File | Role |
| --- | --- |
| `run.py` | Guard-integrated audit driver (stdlib-only; NO standalone mode). Runs ONLY under `tools/engine/m4-slot.sh`. |
| `src/main/scala/darkforest/server/M9Audit.scala` | The audit CHILD (`darkforest.server.M9Audit`): audits the M9 creation/ownership invariants against the REAL reference interpreter (`darkforest.memory.MemoryStore` over the `SyntheticSeed` baseline). One flat count JSON on success; one closed `{"stage": ...}` + exit 1 otherwise. |

## What the audit proves (count-only; the EXACT pinned totals)

The child drives the REAL store algebras synchronously (single lock; no
network, no adapter, no threads, no clock reads) through one deterministic
scenario and emits EXACTLY these counts (all pinned by `run.py`):

```
reservations 3   refusals 4   confirmations 3   staleSettles 1
claims 2         releases 2   replays 3         denials 6
observations 1   dedupes 1    independence 1
```

Mapping (each is a fail-closed invariant check; the FIRST mismatch throws the
closed stage — nothing partial ever passes):

- `reservations`: three pending reservations with server-minted canonical ids,
  author-only status visibility, zero public projection while pending.
- `refusals`: four PRIVATE refusal receipts (unaffiliated actor, reader
  without Plant, unregistered workspace, unregistered profile) — no uuid, no
  phase, no job, no disclosure; a refused command replayed with identical
  input stays refused forever (counted under `replays`).
- `confirmations`: settle exactly once (attempt-CAS; the replayed settle is
  `Stale`, counted under `staleSettles`); the conversation row is BORN OWNED
  by the creator at rev 1 (one `create` journal row, one `confirmed` audit,
  NO synthetic claim receipt); teammate read (worker + reader see it; the
  unaffiliated actor sees nothing).
- `claims`/`releases`: the full release/reclaim chain — owner-only release
  (the ONLY release path), non-owner release refused (`NotOwner`), fresh-revision
  re-claims, teammate steal refused (`AlreadyClaimed` with the fresh owner+rev;
  audited 0-change, NEVER journaled).
- `denials`: stale-revision conflict carrying the FRESH owner+rev with zero
  mutation; cross-family command-key reuse and changed-input reuse
  (`CommandIdReuse`); the three claim/release denials above.
- `replays`: idempotent replays never re-audit, never re-reserve, and NEVER
  resurrect ownership after release (the fact moved ONLY through real
  decisions).
- `observations`/`dedupes`: observation-first ingest — a valid observer batch
  staged while the creation is Pending is NOT public (no lookup, no journal
  row for the creation; the batch advances the head ONCE with the EMPTY
  hint), projects EXACTLY once into the confirmation, and an exact-duplicate
  batch is a deduped no-op (no rows, no journal/head movement, ownership
  untouched).
- `independence`: per-conversation isolation — one creation's whole
  release/reclaim/observation history never touches another conversation's
  owner or revision.
- Disconnect lifetime is checked STRUCTURALLY: the store algebras take NO
  clock in claim/release/lookup (no lease, no TTL, no expiry exists), and the
  durable facts stand exactly as decided after a far-future instant.

## Driver gates (all fail closed; all count-only)

1. **Positive control** — the child summary matches the EXACT pinned totals.
2. **Determinism** — a SECOND identical child run emits the IDENTICAL JSON
   (no clock/uuid/network/threads in the scenario).
3. **Negative control** — a child run with a MALFORMED scenario payload must
   exit nonzero with the closed `input` stage label (`child-input`); the
   child never silently accepts an unknown scenario.
4. **Summary** — the driver writes its own count-only record to
   `<EVID>/audit.txt` (O_EXCL, 0600) and prints ONE sorted JSON.

Guard proof (identical discipline to the M8 audit driver): `EVID` must
ALREADY exist (never created here) — `target/verification/m4-M9-audit-M9-<slug>`,
directory, non-symlink, mode 0700, current-uid owned, fresh `xml-fresh.marker`;
inherited fd 9 must fstat-identify `project/build.properties` itself (never
read/changed/locked); `target/verification/pg.run` must exist regular
non-symlink (stat only; tracking files NEVER opened); cwd == repo root;
`DF_NO_GIT` exactly `1`.

Child env allowlist (exact): `M9_AUDIT=invariants`, `TMPDIR`, `PATH`, `HOME`,
`JAVA_HOME`, `NODE_HOME`, `LANG`, `DF_NO_GIT`. The M9 child performs NO
database I/O, so NO `DF_PG_*` variable ever reaches it (a deliberate
difference from the M8 driver, which audits the live mirror). Values are
validated, never echoed.

## EXACT coordinator wiring proposal (NOT applied — build/guard files are NOT owned by this lane)

1. **`build.sbt`** — add the non-product audit subproject, mirroring the
   frozen `m8Audit` entry EXACTLY (no change to `server`'s own dependencies;
   the existing `memory % "test->compile"` axis in `server` already carries
   `MemoryStore` to a `dependsOn(server)` project):

   ```scala
   // M9 creation/ownership audit child. The ONLY sanctioned caller path is
   // tools/engine/m4-slot.sh for the exact m4-M9-audit-M9-* slugs, which
   // append the HARDCODED tasks 'm9Audit/compile' and
   // 'export m9Audit/Runtime/fullClasspath' to the same bounded sbt command.
   lazy val m9Audit = project
     .in(file("tools/m9/audit"))
     .dependsOn(server)
     .settings(
       name := "m9-audit",
       scalacOptions ++= baseScalacOptions,
     )
   ```

2. **`tools/engine/m4-slot.sh`** — for a fresh `m4-M9-audit-M9-<slug>` slug:
   the same bounded sbt command with the appended tasks
   `m9Audit/compile` + `export m9Audit/Runtime/fullClasspath`, then the
   guard-owned invocation:

   ```sh
   M9_AUDIT=invariants python3 -B "$ROOT/tools/m9/audit/run.py" "$EVID"
   ```

   under the held build lock, foreground only, fresh private evidence dir
   (0700 + `xml-fresh.marker`), after sbt rc=0. The `m9-assets.sh` env
   contract (`SLUG == M9-*`, `DF_NO_GIT == 1`, fresh `M9_GUARDED_WEB`) is
   orthogonal to this audit (the audit child copies NO assets and serves
   nothing); wire it only if the coordinator's slot template requires it.

3. **NOT touched by this lane**: `verify`, `e2e/run`, `e2e/coverage.json`,
   `tools/engine/*` (read-only reference), the M8 audit, the M8 read-only
   preview, any running installation, any published asset, any existing
   ledger.

## Limitations / risks (honest)

- STATIC DRAFT: `M9Audit.scala` and `run.py` were NOT compiled or executed by
  the writing lane. The Scala child uses ONLY API shapes verified against the
  real sources (`MemoryStore.plant/status/takeWork/settle/submit/accept/
  lookup/resolve/readHistory/history/head/journal/audit/close`,
  `SyntheticSeed` facts, the `darkforest.core.ingest` event builders); the
  first real compile belongs to the coordinator's build slot. If the sbt
  entry is missing, `run.py` fails closed at stage `classpath` (it never
  fabricates a classpath).
- The audit targets the REFERENCE INTERPRETER (MemoryStore). The PG-backed
  store and the live WS/e2e boundary are audited by the M9 server suites and
  the `e2e/m9/` cases respectively (see `e2e/m9/README.md`); the shared core
  algebras make the reference-interpreter audit meaningful, but it is NOT a
  substitute for the live-boundary evidence.
- The pinned totals are the lane's contract; a future decision that changes
  any invariant MUST update both `M9Audit.scala` and `run.py` together (the
  driver fails closed on drift either way).