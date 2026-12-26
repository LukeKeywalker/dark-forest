# tools/release/README.md — M5 release gate (worker F)

> **Status: LANDED under F3 (2026-12-24); corrected under F4; inventories +
> agent-canvas preflight LANDED under F6 (2026-12-24, offline slot).** F6
> scope (`tools/release/{run,validate.py,README.md,agent-canvas-preflight.sh}`
> only): K2 r1 creation counts + L3 r1 demo suites (111 suites / 1897 /
> server 444), e2e v5 NAMED-id inventory (12 cases / 221 ids, SHA `17844daf…`),
> C6 r02 recover-note pins (pre-creator green evidence refused), 55 self-test
> controls, and the mandatory agent-canvas synthetic-only preflight (F6
> revision: REAL `unittest discover("tests")` with ACTUAL started-id
> inspection, closed JSON validation, whole-package allowlist/cache guard,
> no-overwrite + safe-path rules). Stale 11/200 prose updated. `verify`,
> `smoke`, `preserve.sh` untouched. D4 r2 landed 43/43;
> docker-context preflight fixed (`.Endpoints.docker.Host`, context confirmed
> BEFORE any daemon/PG access, boolean-only output). Still NO real release
> execution: that awaits the assigned M5 build/test slot (P is the exclusive
> test/build owner). Owned paths (live): NEW `tools/release/` (`run`,
> `preserve.sh`, `validate.py`, `smoke`, `smoke.md`, `README.md`) and the
> M5-dispatch ADDITIONS to `./verify` (`migration`, `release`, `smoke`;
> existing verb enforcement untouched). F7 = targeted preflight hardening
> ONLY (`tools/release/{agent-canvas-preflight.sh,README.md}`): full
> `__pycache__` bypass via `-X pycache_prefix` (fresh prefix in EVID; `-B`
> alone still permits READING stale caches), `-S` when supported, discovered-
> SET equality + actual `addSuccess` id recording, caller-safety rules
> (ROOT chain, evid inside `target/verification`, `..` refusal, BOUNDED chain
> walk), and the acknowledged F6 runaway incident (see §7). F9 =
> EXPLICIT FINITE CHECKPOINTING for bounded foreground sessions (STATIC
> DRAFT under `target/verification/m5-F9-draft1/`): `./verify release`
> (no args) is UNCHANGED; `./verify release --checkpoint` and
> `./verify release --continue <basename> <seal64>` split one fresh chain
> into three fixed sections (laws | e2e+reload | scale+migration+final)
> with sealed handoffs, rc 75 PENDING (NOT green) / 0 final — see §8.

> **M6 additive inventory note (worker H, static offline slot — no run):**
> the CURRENT frozen minimums are ADDITIVE only. Unfiltered laws: EXACTLY
> **115 suites** (+ `MemoryWindowTitlesSpec` 5, `PgWindowTitlesSpec` 5,
> `M6RunTitleSpec` 11, `M6RunStatusSpec` 8), minimums total **1928** /
> server **465** (REAL-7 step included — see the note below). e2e: `e2e/coverage.json` **v6**, SHA-256
> `2ac97462934213fc6b3d7bae3a7822009d38252f77fc9d02a3c0dbe9be857f17`,
> **13 cases** (+ `m6-real` 10 named ids), **231 named**. This is a reviewed
> inventory update applied to `validate.py` by the validation-code owner —
> never derived from a live run. ALL M5 historical results, the pinned prior
> version (v5 / 111 / 1897 / 444 / 12 / 221), the negative controls and the
> 55/89 preflight stay INTACT and were never re-measured. No release or
> checkpoint was started; nothing was reopened for M5; no successor,
> acceptance or authorization is implied.

> **REAL-7 inventory note (2026-12-25, static source slot — no run):**
> `M2ProtocolSpec` minimum **66 → 68** — H adds TWO deterministic tests for
> the stale-base collision safeguard (two focused assertions in the EXISTING
> suite; no new suite — the inventory stays EXACTLY **115 suites**). Laws
> totals **1926 → 1928**, server **463 → 465**, updated in the current
> descriptions, comments, inventory pin and exact per-suite minimums of
> `validate.py`. No other count changes; no weakening; history preserved
> (M5 baseline 1897/444 and the M6 additive step 1926/463 remain recorded
> history, never re-measured). M6-real slot is coordinator-sole.

## 1. What the release gate is

`./verify release` (NO arguments) dispatches `tools/release/run`: ONE
fail-closed foreground release run over EXACTLY five unfiltered verify
invocations in a FIXED serial order:

```text
./verify laws        (fresh Stainless + mutation controls + unfiltered root test)
./verify e2e         (all 13 canonical cases; 231 named required coverage ids)
./verify reload      (c1..c10 development-tooling proof)
./verify scale       (full acceptance: 100k/1M, 2 x 600 s holds, 79 gates)
./verify migration   (the M5 rehearsal gate — tools/migration/run, worker H)
```

* First failure aborts — **no retry, no masking, one faithful exit status**.
  Missing/partial/skipped/stale/duplicate/malformed/errored/timed-out child
  results, guard failures and source drift all FAIL the run.
* **NO smoke** (strictly separately authorized; DEFAULT BLOCKED; §6).
  **NO background jobs. NO outer timeout. NO long-lived lock over any child.**
  The ONLY lock is the SHORT exclusive read-only-fd lock around the one-shot
  prior-evidence preservation (§4); `project/build.properties` is NEVER opened
  for writing.
* **CLEAN-CHECKOUT SAFE**: every prior generated artifact is OPTIONAL. Present
  artifacts are preserved privately with hash verification; symlinks anywhere
  (including inside roots and parent chains) are refused; absent artifacts are
  recorded and skipped; nothing is deleted or overwritten; logs are never
  copied (the two generated files are MOVED).
* **NO supplied inputs**: no arguments; calling-environment DB credentials /
  PG / DOCKER / provider / target overrides are refused BY NAME AND PATTERN
  (names reported only; values never read). Children run ONLY from the repo
  root (bounded CWD); preflight runs BEFORE the source snapshot (drift).
  Docker must be the LOCAL DEFAULT context (read-only check).

Exit codes: `0` all five verbs + validators + self-test + postlude clean;
`1` any failure; `2` bad invocation or fail-closed preflight.

### 1b. Mandatory agent-canvas preflight (synthetic only — F5 addition)

BEFORE the five verbs (after preservation + self-test + the pre-manifest),
`tools/release/agent-canvas-preflight.sh` re-runs the **89 isolated stdlib
tests** in `integrations/agent-canvas/tests/` under `env -i PATH=/usr/bin:/bin`,
`/usr/bin/python3 -X pycache_prefix=<fresh nonexistent prefix in EVID> -S
(when supported) -B`, `timeout 120` around the CHILD only — NO network,
NO services, NO inherited env, NO private/credential access, stdlib +
in-repository test sources only (NOT external installed code; fake DB-API
doubles only). The child uses the REAL `unittest.TestLoader().discover("tests")`
(the proven N4 shape) and inspects the ACTUAL discovered AND ACTUALLY STARTED
canonical ids (`TestResult.startTest` recording — never the requested ids):
the exact 89-test id inventory is pinned independently (sorted canonical-name
SHA-256 `907c2d60…63116` + per-class group counts + `testsRun == 89`); no
skips / failures / errors / missing / duplicates / expected failures /
unexpected successes / retries. The child writes a NARROW structured JSON
(fixed key set; counts/booleans only) that is re-validated under `env -i`
with a CLOSED reason registry; the harness re-checks the shape before
echoing ANY field and NEVER echoes raw child output. Guards: whole-package
allowlist (9 hash-pinned sources + README; `__pycache__/<allowlisted-stem>.
cpython-310.pyc` caches only — sourceless/unapproved-name caches refused;
stale headers tolerated, CPython ignores them), symlink/special-file refusals
incl. parent chains, evid safe-path + no-overwrite rules, child write errors
never swallowed.

F7 hardening: `-B` alone suppresses pyc WRITING but still permits READING
valid-looking stale caches — `-X pycache_prefix` points the interpreter at a
fresh nonexistent prefix (refused if pre-existing incl. symlink; verified
ABSENT after the child: no creation) so NO existing `__pycache__` is
consulted. The ACTUAL DISCOVERED id set must equal the frozen inventory
(not merely count/unique), and the ACTUAL `TestResult.addSuccess` ids are
recorded — exact success names required. Caller safety: the ROOT ancestor
chain is protected too; `..` traversal components in ROOT/EVID are refused;
EVID must live INSIDE the checkout's `target/verification` (path policy
before existence); the chain walk is BOUNDED (depth cap) so any anomaly
exits fail-closed BY ITSELF. The five verbs run
EXACTLY ONCE each only if this preflight is green.

**Scope honesty:** green here means REPOSITORY SYNTHETIC SUITES ONLY — it is
**NOT deployment evidence and NOT M5 acceptance**. Real Agent Canvas
ownership enforcement remains **REQUIRED and BLOCKED** pending genuine
source, sanctioned mapping, real boundary/UI/transport and durable sink
evidence (docs/milestones/m5-demo-creator.md §2b). This preflight does NOT
design or perform real integration, and smoke is never called.

The `integrations/` tree is now part of the pre/post source SHA manifest
(synthetic sources only; `__pycache__` excluded — `-B` writes nothing).

## 2. Independent fixed minimum coverage inventory

`tools/release/validate.py` re-derives every verdict from FRESH evidence
against frozen inventories measured from the latest full sanitized runs
(counts/ids/field names only — never bodies/logs/env):

| Verb | Frozen minimum |
|---|---|
| laws | **EXACT** 115-suite inventory per tree (106 V4 + `PrivateRuntimeSpec`, D4 r2 landed **43/43** + 4 L3 r1 demo suites `DemoBindingsSpec` 9 / `DemoConfigSpec` 7 / `DemoRoutesSpec` 10 / `DemoWsSpec` 8 + 4 M6 additive suites `MemoryWindowTitlesSpec` 5 / `PgWindowTitlesSpec` 5 / `M6RunTitleSpec` 11 / `M6RunStatusSpec` 8): every named suite present AND **no extra fresh suites** (additions require inventory review); **EXACT per-suite minimum test counts** (M6 additive + REAL-7 minimums: total **1928**, server **465** — REAL-7: `M2ProtocolSpec` **66 → 68**, two deterministic stale-base collision tests; the M5 measured baseline **1897 / 444** and the M6 additive step **1926 / 463** are preserved as history, never re-measured; K2 r1: `CreationSpec` **13** JVM+JS, `MemoryCreationSpec` **22**, `PgCreationSpec` **27**); `<testsuite>` root + all four attributes; zero tests / errors / failures / skips; **no `<error>`/`<failure>`/`<skipped>` at any nesting level**; testcase count == tests attribute; **no duplicate testcase names**; Stainless fresh **uncached >= 48/48**, six named proofs, invalid 0 / unknown 0; mutation baseline + **3/3 intended mutants by name** + fresh scratch subdirs; **M1–M4 named laws BOTH stores in the EXACT producer format** (`ConformanceLaws`/`ReadConformance`/`M3Conformance`/`M4Conformance` prefixes, seeds 20250101-04, 4/10/7/8 named laws, exactly one line per law per store, >= 30 examples, `discarded=0`), no `passed=false`, no nonzero discards |
| e2e | **literal SHA-256 pin** of `e2e/coverage.json` (`2ac9746…7f17`, **v6**, 13 cases, **231 named ids**; M6 additive: `m6-real` +10 named ids; the prior v5 pin `17844daf…bcb86` — 12 cases / 221 ids, delta review: plant 22→26, demo +17, obsolete `plant-claim-confirmed-rev0` SUPERSEDED — is SUPERSEDED and kept as history) + the **NAMED required-id inventory** per case (15/6/7/11/20/13/16/26/46/24/20/17 + `m6-real` **10**; `webgl2-nonblank-card` is an intentional cross-case shared observation between claim-race and claim-lifetime; per-case uniqueness enforced); EXACTLY ONE fresh run dir; **fresh metadata** (meta.json, seed 21627); run coverage ok / no problems / coverageVersion 6; per case: fresh junit with nested `<error>`/`<failure>`/`<skipped>` rejected at **every** level, exact testcase id set — **named ids only: obsolete ids, substitutions and duplicates all refused** (no dups), fresh observations.json all `pass`; total 231/231 |
| reload | EXACTLY ONE fresh run dir; `summary.json` inventory expected `c1..c10`, complete, missing/duplicated/skipped empty; passed==10 **all-true**, failed==0, skipped==0; teardown clean; evidence-write failures 0; exitCode 0; each check exactly once |
| scale | EXACTLY ONE fresh run dir; **ALL 79 exact unique junit case names** (36 base + 36 10x + 2 extra + 5 repeat, frozen by name); **ALL gate ids per phase** exact (base 36 / 10x 36 + `extra.event-growth-exact` + `extra.disk-headroom` / repeat 5), closed `ok: true` statuses, phase count exactly 2; **100000 nodes / 1000000 events (base)** and **1000000 / 1030010 (10x)** seed counts; **full holds**: `holdSeconds == 600` AND measured `attribution.holdWindow.holdMs == 600000` per phase (never quick: `acceptance` true, no NON-ACCEPTANCE note); junit tests==79, failures==0, skipped==0, no nested bad elements |
| migration | EXACTLY ONE fresh run dir; `summary.json` ok / inventory_ok / gate_rc 0 / all failure lists empty / validation notes present; inventory == the **frozen 32-phase PHASE_ORDER** in order, each ran rc=0; **fresh `phases.rc` EXACT** (32 pinned lines, every rc `0` — a `skip` token, duplicate, unknown phase or nonzero rc fails closed); **RAW per-phase check reports** `<phase>.json` pinned against the **EXACT frozen named-id inventories (26/65/30/22 = 143)** from `check_phase.py` PHASE_CHECKS — **independent of** `summary.json`/`check-*.json`: no duplicate / missing / extra id, no skipped or failed check, no error; **shadow CLOSED diff registry**: exactly 70 entries with the pinned per-reason counts (order.legacy-tree-vs-pg-projection 22, order.legacy-ui-priority-vs-pg-sibling 10, projection.registered-workspace-inheritance 20, projection.default-state-idle 6, redaction.public-surface 10, redaction.pending-job-meta 2) and closed entry keys; **stable manifests** (pre == post sha256); **import reports**: EXACT 15 digest tables per DB (same table set, matching `digest-compare` tables_compared, tables_missing empty, counts_ok/identity_ok true), digest value shape, EXACT 10-key counts (identical both DBs), SAME WAL-backed backup sha as the source; SQL comparison **c01–c10 exact** with 34/18/3 + provenance counts; **drain 9 named checks** + one-fresh/35-after-each; fixture **51/51 + WAL proof (0 main-only / 34 backup / 34 committed) + byte identity over the TWO real runs** + version 40 + counts 34/18/3/3/1/1/2; B3 10/10; all six negative controls ok; **recover-phase CLOSED numeric notes** for `r02-restored-end-state` / `r05-confirm-once` / `r07-release-restored-only` / `r08-authoritative-invariant` pinned EXACTLY (C6 r02 measured — a pre-creator green run, e.g. the C4-era short notes, is REFUSED: decision-2 exclusive-claim evidence only exists post-creator); `meta.txt` `gate_phase_rc=0 aux_failed=0 postlude_ok=1 phases=32` |

**Offline negative self-test** (run by the runner BEFORE any verb; synthetic
only — no build/docker/network): for every verb the synthetic GOOD set must be
accepted and each corrupted variant REJECTED — stale, missing, malformed,
skipped, plus verb-specific controls: **fake aggregates** (aggregate without
named laws), **duplicate** law names / junit ids / phase lines / testcases /
raw check ids, **substituted ids**, **embedded `<error>`/`<failure>`**
elements, **fake totals** (junit + import digest counts), **extra raw ids**,
**raw checks not ok**, **shadow diff registry count/reason drift**,
**equal (sequential) freshness** (mtime == marker is NOT fresh), **extra
suites / extra gates**, **below-min counts**, **quick profile**, **wrong
holds**, **manifest drift**, plus the F5 controls: **omitted demo case**,
**obsolete plant id** (`plant-claim-confirmed-rev0` substitution at a
constant count), **old v4 evidence** (version 4 / 11 cases / plant 22),
**pre-creator recover notes**. A self-test failure aborts the release run.
No control may pass from a skipped state. The self-test inventory is **55
controls** (51 + the four F5 controls).

Inventory updates (e.g. a new M5 suite or a new named check) are a reviewed
change to `validate.py` ONLY — never derived from a live run. Unexpected
successful additions FAIL until reviewed (deny-by-default).

## 3. Reproduction (for the assigned M5 build/test slot)

Preflight (all fail-closed, IN THIS ORDER — order is load-bearing):
1. executable prerequisites (`./verify`, `pg-lifecycle.sh`,
   `tools/migration/run`, `validate.py`, `preserve.sh`, `timeout`, `python3`);
   a SYMLINKED `target/` or `target/verification` (or any ancestor up to the
   repo root) is refused BEFORE ANY write.
2. pin `project/build.properties` inode 2936910 / 18 B / SHA `5c151cfd…`
   (`sbt.version=1.10.7`, READ never written); no tracking files.
3. **docker context**: `docker context show` must be `default` AND
   `docker context inspect --format '{{.Endpoints.docker.Host}}' default`
   must be `unix:///var/run/docker.sock` (the field is `.Endpoints.docker.Host`
   — NOT `.Host.URL`, F4 fix). Config-level probes only; prints PIN-MATCH
   BOOLEANS ONLY (endpoint names/values are never echoed). This runs BEFORE
   any daemon access AND before any PG lifecycle access.
4. pg fixture idle (`pg-lifecycle.sh status` == `not running`); build lock
   free (read-only probe).
5. toolchain pins: Java 21.0.13.1; Node v24.22.3; sdkman sbt current ->
   1.13.0; chromium-1255.
6. `docker image inspect postgres:16-alpine --format '{{.Id}}'` ==
   `sha256:f67ed0fd…` (never pulled; BOOLEAN-ONLY output). Daemon access
   happens ONLY after step 3 confirmed the local default context.

```bash
./verify release            # NO arguments; foreground; no wrapper needed
```

Evidence: fresh `target/verification/m5-release-<UTC>-<pid>/` (0700) with
`meta.txt`, `summary.json` (self-test rc, per-verb rc + validate rc +
**unique run-dir names**, guard pre/post, aux/postlude, final exit),
`progress.json`, private `log/`, `validate-*.json`, manifests, `prior/`.

**Expected release time** (from the latest full runs; bounded by each verb's
own guards — the runner adds NO outer timeout): laws ~10 min (V4-r1 574 s),
e2e ~11 min (W3-r1 647 s), reload ~3 min (Z2-r1 175 s), scale ~24 min
(AA1-r1 1438 s), migration ~1 min (H3 r1 51 s) — plus preservation +
self-test (seconds). Plan for **~50 minutes wall clock** on an idle machine
with the pin lock free.

Pre/post manifests span ALL production trees — `core wire browser memory
postgres server laws verification e2e characterization darkforest` (Python
legacy), `tests deploy abacus` (incl. `abacus/image/dockerignore`, Dockerfiles,
pins), `tools` (`tools/migration/`, `tools/release/` incl. extensionless
`run`/`preserve.sh`), `project docs` — with `*.sql`, templates (`*.html`) and
extensionless build/deploy names INCLUDED. Excluded: ledger
`docs/milestones/`, generated `target/` trees, `node_modules`, `.git`,
`dist`, `cache`, `generated`, `stainless-dist`, fixtures, `state/`,
`private/`, `credentials/`, `*.log`, `*.env`, secret/credential names. Drift
is fatal (bounded diff <= 20 lines).

## 4. Prior-evidence preservation (one-shot, BEFORE laws; m4-V4 pattern)

Implemented in `tools/release/preserve.sh` (source-only library; the same code
path is exercised by the offline preservation tests). Under ONE short
exclusive lock (read-only fd; pin/tracking/idle re-checked INSIDE; released
before any child), per path — EXACT four-path scope, every path OPTIONAL:

* **ABSENT** (clean checkout / prior failures / partial runs) → recorded
  `state=absent`, skipped. No failure.
* **SYMLINK** (including a BROKEN symlink — refused BEFORE the absent check) →
  fail closed. The symlink check also walks the FULL PARENT CHAIN of every
  source and destination path.
* **PRESENT tree** → symlink/special file ANYWHERE inside refused; hash lists
  over plain files (NUL-safe list files); identical across a same-FS
  no-overwrite `mv -T -n`; empty parents recreated 0700 only for moved paths.
* **PRESENT file** (`root-test.log`, `stainless-report.txt`) → MOVED, NEVER
  copied (no log copies anywhere); hash-verified by **CONTENT ONLY** across
  the move (the destination name differs on purpose:
  `root-test.log` -> `root-test-log`; name-based comparison would always
  fail — F2 bug, fixed in F3).
* Prior direct-module XML is COPIED flat `<module>__<name>` with content
  hashes (originals in place; `find` enumeration — no glob literals, so an
  absent tree yields nothing; symlinks refused; no minimum count imposed —
  the fresh-run validator pins the full inventory).
* **Every error propagates explicitly** (the library carries its own `||
  return 1` guards because the `|| rc=1` call site disables errexit inside
  the function). Any uncertainty stops the run (fail closed; no retry).

## 5. Safety limits (honest accounting)

* Landed under an offline-only slot: the runner, validators and the extended
  self-test HAVE been exercised offline (self-test + preservation scenarios +
  read-only validator exercises — see `target/verification/m5-F3-*/`), but no
  real release run has occurred; the first execution belongs to the assigned
  M5 slot. Bugs found there must preserve every fail-closed assertion.
* The release validator re-checks inventories/freshness independently; it does
  not re-run suites — each child gate's own enforcement stays authoritative
  inside its verb.
* Synthetic fixtures only; fake Canvas; no live resources, production data,
  external requests, inference or model downloads.
* The Python legacy dashboard, Canvas services, shared infrastructure and
  system software are never touched.

## 6. Opt-in smoke procedure (deny-default; NO invocation here)

`./verify smoke --target abacus` is the ONLY smoke entry: exact target only,
env-enable refused, **DEFAULT BLOCKED with no exit-0 path**, never invoked
from release. Required before any future run (none may be guessed): an
approved operational authorization artifact provisioned OUTSIDE this repo, a
provisioned private HTTPS/WSS route + IdP, and an externally provisioned
READ-ONLY runner. Full contract: `tools/release/smoke.md`. The M5 chain ends
at M5; no live approval exists.

## 7. Release preflight & manual troubleshooting (durable)

**Exit codes.** `0` fully green; `1` a verb / validator / self-test / drift /
guard failure (faithful, no retry); `2` bad invocation or fail-closed
preflight.

**Offline self-test (no build, no Docker, no network, synthetic only).** Run
before any real release, from the repo root:

```bash
python3 -B tools/release/validate.py --selftest --scratch <FRESH-DIR>
```

`<FRESH-DIR>` must NOT exist (the self-test refuses a non-fresh scratch).
Every verb's synthetic GOOD set must be ACCEPTED and every corrupted variant
REJECTED (stale / missing / malformed / skipped + the verb-specific fake
aggregate, duplicate-id, substituted-id, embedded-error/failure, fake-total,
raw-id, diff-registry, quick-profile, wrong-hold, drift controls). rc `0`
means green; any rc `1` aborts the release run. The runner executes this
automatically (evidence: `validate-selftest.json`) — the manual command is
for slot preparation and debugging ONLY.

**Preflight failures print FIXED messages only** (names / booleans — never
endpoint values, digests, env values or secrets). Reading them:

| Message (closed) | Meaning / action |
|---|---|
| `release takes no arguments` | invoke `./verify release` with NOTHING after it |
| `refusing supplied DB/DOCKER/target/credential configuration: <names>` | unset the listed exported names in your shell (names only; the runner never reads their values) |
| `symlinked target/verification root` | a symlink exists on the path to `target/` or `target/verification` — fix the directory layout; NOTHING was written |
| `pin changed` / `pin SHA256 mismatch` | `project/build.properties` drifted from the frozen pin — do NOT edit the file; restore the pinned state |
| `docker context is NOT 'default'` / `endpoint is NOT the local unix socket` | switch back to the local default context (`docker context use default` is a USER action, never run by the gate); the probe reads `.Endpoints.docker.Host` |
| `postgres:16-alpine digest pin match ok=false` | the local image is not the pinned digest — do NOT pull; reconcile with the pin owner |
| `pg fixture not idle` | stop whatever is using the pg fixture (the gate never touches it) |
| `build lock is BUSY` | another gate holds the short lock — wait for it; the release never waits longer than 60 s inside the preservation window |
| `agent-canvas-preflight: altered-since-pin:<key>` | the pinned agent-canvas test/bootstrap source changed — a REVIEWED preflight-pin update is required; the release does NOT proceed |
| `agent-canvas-preflight: FAILED closed …` | the 89 isolated synthetic suites were not green (counts only; never messages) — the five verbs did NOT run; reconcile with the milestone owner; no retry |
| `agent-canvas-preflight: output path pre-exists …` | the child log/JSON OR the fresh cache prefix already exists (incl. symlink) — use a FRESH evidence dir; nothing was overwritten |
| `agent-canvas-preflight: evid outside the checkout evidence root` | `--evid` must be inside `<root>/target/verification` — the harness never writes elsewhere |
| `agent-canvas-preflight: … path traversal component` | a `..` component was present in `--root`/`--evid` — pass clean paths |
| `agent-canvas-preflight: chain-depth anomaly …` | the ancestor-chain walk hit its depth cap — the harness exits fail-closed BY ITSELF (bounded guard; see the F6 incident note below) |
| `agent-canvas-preflight: cache prefix was created …` | the fresh `-X pycache_prefix` directory appeared despite `-B` — unexpected; fail closed |
| `release-checkpoint: … state=PENDING rc=75 NOT GREEN …` | F9 checkpoint mode: the slice completed and the chain is INCOMPLETE — this is NOT a pass; the printed seal is the ONLY way forward (`--continue`); rc 75 is authoritative |
| `release: continue: seal mismatch …` | the supplied seal does not match the recomputed sealed checkpoint — wrong chain / replay / tampering; the chain is NOT advanced |
| `release: continuation continue-N ALREADY CLAIMED …` | a continuation was already claimed (even a crashed one) — failed starts can NEVER be retried; start a fresh chain with `--checkpoint` |
| `release: continue: time window violated …` | total > 2 h or pause gap > 15 min — the chain is stale; start fresh |

**Validator failures.** Each verb's validator writes a sanitized
`validate-<verb>.json` with CLOSED problem ids only (e.g. `stale:<name>`,
`run-dir-count-not-exactly-one`, `laws-suite-set-mismatch:<tree>`,
`scale-junit-names`, `migration-raw-id-set`, `migration-shadow-diff-registry`,
`migration-import-digest-tables`). NEVER expect evidence values in these
files — that is deliberate. Map the id back to `tools/release/validate.py`
(the frozen inventory that produced it). A `laws-suite-set-mismatch` or an
unexpected extra suite/gate/check means the inventory needs a REVIEWED
update — never a live-run-derived one.

**Preservation troubleshooting.** `prior/preservation.txt` records one line
per path (`state=absent|moved`) plus `xml-tree=<tree> state=…` lines and
`xml-total=`. Refusals (symlink anywhere incl. dangling, special files,
unreadable file, destination collision, hash mismatch across a move) print a
fixed message naming the KEY only and STOP the run before any verb; state is
left exactly as found up to that point. The empty parents of moved trees are
recreated 0700. Nothing is ever deleted; logs are moved, never copied.

**Evidence layout** (fresh, unique, 0700, nothing overwritten):
`meta.txt`, `summary.json` (self-test rc, agent-canvas preflight rc, per-verb
rc + validate rc + unique run-dir names, guard pre/post, aux/postlude, final
exit), `progress.json`, private `log/<verb>.log`,
`log/agent-canvas-preflight.log` + `log/agent-canvas-child.{log,json}`
(narrow structured counts only), `validate-selftest.json`,
`validate-<verb>.json`, `manifest-pre.sha256` / `manifest-post.sha256`,
`prior/`.

**F6 incident acknowledgment (bounded guard).** The F6 slot's
`preflight-real-1.log` was EMPTY and was NOT a self-contained fail-closed
exit: a relative-path `chain_has_links` walk fell into an unbounded
`dirname .` CPU loop (relative `dirname "." == "."` never converges), and
the coordinator stopped precisely that runaway local helper via pidfd TERM
at 09:16:58 after ~7 minutes. F6 fixed the root cause (absolutization +
`.` stop); F7 adds the bounded depth cap so ANY future anomaly exits
fail-closed by itself. The failed attempt is preserved under
`target/verification/m5-F6-20261224T090922Z/offline/`
(`preflight-real-1-FAILED-relative-path-hang.log`). Acknowledged — no
repeats.

**Do NOT** during a release run: delete or retime evidence, run a verb
manually in parallel, edit `project/build.properties`, or retry a failed verb
—the first failure is the result.

## 8. Explicit finite checkpointing (F9 draft — corrected by F10; STATIC DRAFT, pending review)

**Why.** One full `./verify release` takes ~3000 s; a bounded foreground
worker session may cap at ~1800 s (F8: the session ceiling killed the
foreground wrapper at ~1800 s regardless of the tool timeout — the release
was interrupted mid-scale and produced NO summary, hence NO release). The
default no-argument release is UNCHANGED (use it wherever the session has
no ceiling). F9 adds two EXPLICIT modes that split ONE fresh chain into
three fixed sections that each fit comfortably inside a bounded session:

| invocation | section | typical time | exit |
|---|---|---|---|
| `./verify release --checkpoint` | guards + one-shot preservation + 55 self-controls + 89 synth preflight + **laws** | ~11 min | **75 PENDING** (seal printed) |
| `./verify release --continue <basename> <seal64>` | fresh guards + fresh 55 + fresh 89 + **e2e + reload** | ~15 min | **75 PENDING** (new seal) |
| `./verify release --continue <basename> <new-seal>` | fresh guards + fresh 55 + fresh 89 + **scale + migration** + re-check of ALL FIVE independent validators + cumulative summary | ~25 min | **0 final-green** or **1 failed** |

**Operator flow.** Run `--checkpoint`; it prints ONE closed line:
`release-checkpoint: run=<basename> slice=1 stage=laws state=PENDING rc=75
NOT GREEN (… next: ./verify release --continue <basename> <seal>)`. The
operator copies the EXTERNALLY OBSERVED seal (64 lowercase hex) and the
basename, then runs the two continues in order. The seal is a checksum,
not a secret; it is NEVER the only guard (see below).

**Invariants (all enforced, all closed).**
* EXACTLY ONE new EVID for the whole chain (`m5-release-<UTC>-<pid>/`);
  continuations NEVER create a second evidence dir.
* Prior evidence is IMMUTABLE: every slice's markers, validate JSONs,
  before/after manifests, child logs, selftest/preflight artifacts are
  sealed by SHA-256 at slice end; every continuation recomputes them
  (chain of custody: slice-2 record pins slice-1's record digest; the
  laws XML overwrite table — content digests of all 115 suite XMLs — is
  sealed at slice 1 and rechecked at slices 2/3, so overwritten XML can
  never produce a false green).
* The operator seal is checked against the RECOMPUTED seal over the sealed
  checkpoint file bytes; a mismatch, a wrong run-id, a wrong slice, a
  replayed/foreign seal, or a state-shape violation all fail closed.
* Strict layout: no unexpected/missing top-level entries, no symlinks or
  special files anywhere under EVID (bounded walk), EVID mode 0700, strict
  basename/seal regexes at BOTH the `verify` dispatch and the runner.
* Source-snapshot drift between slices (including any edit to the pinned
  tooling itself) fails the chain; each slice re-runs the FULL guard
  sequence (pin/tracking/docker-context/pg-idle/lock-free/toolchain/image)
  and the postlude (drift/pin/tracking/idle/lock).
* Fixed time window: total <= 2 h from chain start; pause gap <= 15 min.
* ONE atomic no-clobber claim per continuation (`claims/continue-<n>/`,
  created AFTER all read-only checks pass): a claimed — even crashed —
  continuation can NEVER be retried; a failed start closes the chain and
  the operator must start a fresh one. Read-only checks failing consume
  nothing (retryable with the correct operator input).
* NO argument can select/skip/reorder verbs, alter targets, reuse an old
  run, resume an arbitrary failure, or retry within a run. No environment
  flags. No manual locks. Nothing is sourced/executed from evidence.
* Partial output can never be mistaken for green: pending slices exit
  **rc 75** with `state=PENDING … NOT GREEN` and write NO summary/meta;
  only the final slice writes `summary.json`/`meta.txt` (state=final) and
  exits **0** iff all five verbs rc=0 AND all five validator re-checks
  rc=0 AND the postlude is clean. rc is authoritative; grep for
  `state=GREEN` only at end-of-final-line.
* Fresh synthetic evidence per slice: each slice re-runs the 55
  self-controls and the 89-test agent-canvas preflight (into per-slice
  dirs `selftest-<n>/`, `preflight-<n>/`; slice 1 uses the default
  layout). Green preflight = repository synthetic evidence ONLY — NOT
  deployment/M5 acceptance; real Canvas ownership enforcement remains
  BLOCKED (docs/milestones/m5-demo-creator.md §2b).
* Preservation is a CHAIN-LEVEL one-shot (slice 1 only); continuations
  never re-preserve (in-chain evidence is immutable; re-preserving would
  move in-chain artifacts).

**Cumulative summary.** The final slice's `summary.json`/`meta.txt`
contain ALL five verb ids with `rc`/`validate`/`run_dir` (+ slice
provenance), the per-slice seals, per-slice selftest/preflight rcs, the
five validator re-check rcs, guards, and `state=final`.

**Offline test plan (to be executed ONLY on the next assignment — static
draft executes nothing).** Negative controls: (1) usage/arg forms at both
layers (bad counts, malformed basename/seal, `--checkpoint --continue`
mixes, unknown flags); (2) seal/state (wrong seal, replayed seal, foreign
chain, tampered checkpoint byte, wrong slice/run-id); (3) evidence
(missing marker/validate/manifest, tampered validate JSON, overwritten
laws XML, extra/missing top-level entries, symlink/special anywhere in
EVID, parent symlink, wrong EVID mode); (4) claim/window (already-claimed
retry, crashed-start retry, gap > 15 min, total > 2 h, future timestamps);
(5) partial-green confusion (rc 75 lines contain NO authoritative green
token; no summary/meta before the final slice); (6) default-mode invariance
(static diff + synthetic rehearsal: no-arg release unchanged, still refuses
arguments at the runner, same five-verb serial order); (7) no-secrets
(closed-line assertions; env guard fires in every mode); (8) per-slice
freshness (slice-2 preflight/selftest artifacts fresh; slice-1 artifacts
digest-unchanged; preservation not re-run).

### 8b. F10 corrections (STATIC DRAFT — this file's §8 design, defects fixed)

The F9 static draft was reviewed and found to carry launch-blocking defects.
F10 corrects every one of them; F9 is NEVER to be launched. The corrected
files are `verify`, `tools/release/run`, `tools/release/checkpoint.py` and
this README, mirrored under `target/verification/m5-F10-draft1/` (nothing
landed; F10 is static-only — NO execution, NO `bash -n`, NO `ast.parse`, NO
tests; the F9 draft and all earlier drafts are preserved untouched).

1. **run — explicit slice-1 section (launch blocker).** `--checkpoint` now
   sets `SLICE=1`, `SECTION_VERBS="laws"` and `STAGE_NAME="laws"` TOGETHER
   (F9 set only the stage name: it would have run ALL FIVE verbs and hit the
   kill). A fixed mode→slice→section combination table is ASSERTED before ANY
   verb runs (defence in depth). The default mode requires EXACTLY zero
   arguments at BOTH layers (`./verify release` and `tools/release/run`):
   `"" other` is refused, never silently accepted. `verify` forwards strictly
   (zero-argc default; `--checkpoint`/`--continue` pass-through unchanged).
2. **checkpoint.py — closed, type-correct, bounded.** `walk_no_symlinks`
   counts ENTRIES (cap 200000; F8 evidence ≈ 7629 entries, zero symlinks)
   AND enforces a real DEPTH cap (64); offending names and tracebacks are
   NEVER echoed — closed problem ids only, on stderr, rc 2. `summarize`
   coerces `final_rc` with `int()` (F9 compared an int against a CLI string —
   always unequal). JSON parsing refuses duplicate keys, extra keys,
   bool-as-int, and schema violations. Each checkpoint is validated against
   its OWN closed stage/next/verb sets; guard/preflight/selftest/
   preservation/child/validator statuses are exact; `rd` run_dirs are
   strictly safe actual names; markers are bound by size (0) + `mtime_ns`;
   the chain is chronological (shared `chain_start_utc`, non-decreasing
   `end_utc`); NO permissive nonzero or skipped prior work is accepted.
   `summarize` RECOMPUTES every digest and recheck before returning 0; the
   postlude (`summary.json` + `meta.txt`) is written LAST, both-or-none,
   with exclusive-create temps and only-own cleanup; a failed final record
   (final_exit 1) is failure-tolerant for ITS OWN verbs while PRIOR sealed
   records stay strict good-only, and their digests are re-verified even on
   the failed path (a tampered prior fails closed with NO summary written).
3. **Runner/claim ordering.** The atomic claim is the FIRST action after all
   read-only checks pass — it precedes EVERY write (F9 defect: two progress
   writes preceded it); once claimed, a continuation can never be retried.
   The FULL source manifest is checked BEFORE the continuation tests (entry
   manifest) and AGAIN post-tests (postlude drift check). The previous
   validators are re-run on ENTRY (per-slice names `validate-entry-<n>-<verb>.json`;
   sealed validate JSONs are NEVER overwritten; no warm reuse; stage drift
   fails closed). The operator seal and nested digests are re-verified at
   slice END — before issuing the next seal (slice 2) and before the FINAL
   (slice 3). The chain TOTAL window is checked at FINAL time (`window-total`,
   no 15-min test-runtime limit); the 15-min pause-gap is an ENTRY-only
   check (`window`). A pending slice records `pending 75` in progress.json —
   never `done 0`.
4. **Evidence bindings.** Prior evidence is bound to the checkpoint by
   digests: sealed marker mtime/size, preservation records, XML table and
   source manifests (pre == post), before/after candidate diffs equal to the
   recorded `rd` set, validator freshness. The key per-verb artifacts are
   pinned by digest at slice end (`slice_extras`: e2e coverage/JUnit/
   observations per case, reload summary, scale junit, migration
   summary/phases.rc/manifests, Stainless report) with CLOSED keys and
   runner-side paths (no absolute paths inside sealed records). F11 note:
   the F10 claim that validator re-runs alone ensure byte identity was WRONG
   — re-runs validate CONTENT semantics, not byte identity; F11 replaces it
   with the deterministic key→path map + full digest recomputation (§8d). Raw logs/private material
   are NEVER opened by checkpoint.py — only the approved `validate.py`
   reads verb evidence, and its outputs (unchanged validator results,
   successful 55+89 evidence, existing accepted schema) are required. No
   symlink/special/hardlink overwrite; temps use exclusive create; only
   own cleanup. `verify_record_digests` logic exists ONCE
   (`record_digests`). `--no` argument behaviour, budgets, the five gates
   (no skip/reorder) are preserved.

### 8c. Offline verification plan — stub-wrapper sandbox (NOT executed in F10)

F10 is static-only: NOTHING below is executed in this round. On the next
assignment (H6-supervised, isolated under a NEW private slug, e.g.
`target/verification/m5-F11-offline-<ts>/`), the EXACT product scripts
(`verify`, `tools/release/run`, `tools/release/checkpoint.py`) are exercised
against a small synthetic stub-wrapper sandbox:

- **Sandbox layout.** A scratch ROOT mirror carrying the minimal pinned
  sources the scripts read (build.properties pin, section scripts, stub
  verb wrappers under a sandbox-only `tools/<verb>/run` replaced by a
  PATH-shadowing wrapper dir — NO stub substitution in the product itself;
  the product always invokes the real `tools/<verb>/run`), a stub
  `validate.py` shim ONLY where the real one would read live evidence (the
  shim reproduces the ACCEPTED schema and exit codes; the real `validate.py`
  is used unmodified wherever it reads repo sources), and a synthetic
  `target/verification/` tree. NO actual build, NO Docker, NO PG, NO network.
- **Slice transitions.** All three transitions are driven: default (zero-arg)
  → full five-verb run on stubs; `--checkpoint` → slice-1 laws only + seal;
  `--continue <basename> <seal64>` → slice 2 (e2e+reload) → seal; `--continue`
  → slice 3 (scale+migration) → summary. Each transition asserts: claim is
  the first write; entry manifest + entry validator re-runs fire; seal
  reverify at slice end; pending progress records 75; summary written last.
- **Statuses and failure paths.** Green; verb failure mid-slice (no seal,
  chain dead, failure record + summary on slice 3); foreign/already-claimed
  continuation (claim refusal); tampered prior evidence (digest mismatch,
  fail closed, no summary); stale seal (transcription wrong → read-only
  refusal, retryable); replayed continuation (claim consumed → refusal);
  drift between slices (entry manifest mismatch); gap > 15 min and total > 2 h
  (entry `window` vs final `window-total`); default path invariance (no-arg
  unchanged; arguments refused at both layers).
- **Harness.** One shell driver + one python assertion module (shell drives
  the transitions and asserts rc/exit paths; python asserts JSON schemas,
  digest bindings, chronology, closed problem ids, and that NO forbidden
  token/path appears in output). Every assertion is recorded as a pass/fail
  line under the private slug; FAILED logs are preserved, never deleted.

### 8d. F11 corrections (STATIC DRAFT — launch blockers found in F10)

F10 was reviewed and found to carry four launch-blocking defects (plus a
static sweep). F11 corrects them all; nothing is landed and NOTHING is
executed this round (no tests, no `bash -n`, no `ast.parse`, no syntax
checks — H6 supervises). Preparatory sandbox scripts live under
`offline/` in the F11 draft slug (CODE ONLY; exercised only on the newly
assigned offline slot).

1. **Defect 1 — guaranteed candidate-diff failure (fixed).** `run` passes
   `--hash before_<verb>_sha256=...`/`after_<verb>_sha256=...` (hpaths keys
   carry the `_sha256` suffix), but `cmd_write_record` looked up
   `hpaths.get("before_%s")` WITHOUT the suffix → every slice-1/2 record
   write would have died with `problem:candidate-difference`. Fixed: lookups
   use `before_<verb>_sha256`/`after_<verb>_sha256`.
2. **Defect 2 — backwards chronology (fixed).** `cmd_verify_digests` built
   `recs = [rec2, rec1]` (prior record first, slice-1 appended second); the
   non-decreasing `end_utc` check then compared slice-1's EARLIER end after
   slice-2's LATER end → EVERY continuation with slice ≥ 2 always failed.
   Fixed: slice order `[rec1, rec2]`. The offline control builds records with
   DISTINCTLY separated end seconds (T+10 / T+70 / T+130) to prove the order
   in both directions (valid passes; reversed fails `chain-chronology`).
3. **Defect 3 — extras never recomputed (fixed).** F10 recorded
   `extra_artifacts` digests but never recomputed them; validator re-runs
   validate CONTENT semantics, NOT byte identity (the F10 §8b claim was
   wrong). F11 derives a DETERMINISTIC key→path map — roots EVID→VERIF
   (evid's parent), verb run_dirs ONLY from strictly-validated record
   fields, the pinned closed 12 e2e case set (`E2E_CASES`, from the
   SHA-pinned `e2e/coverage.json` v5 source) — enforced at write time
   (supplied key/path pairs must equal the map EXACTLY: `extra-key-set` /
   `extra-path-mismatch`) and recomputed at continuation ENTRY (verify-prior
   → verify-digests), END (slice-end reverify) and FINAL (summarize,
   green AND failed paths): `recompute_extras` checks exact key-set equality
   + per-key digest + path-component protection (every component between
   VERIF and the file must be a real dir — symlinks/specials refused:
   `extra-path-component`; target regular non-symlink:
   `extra-path-irregular`). NO path hints from untrusted JSON. Slice-3
   extras exist EXACTLY for verbs with rc == "0" (may be empty when no verb
   ran; green finals require non-empty). Runner `slice_extras` gates
   scale/migration extras on the recorded verb rc (`verb_rc`).
4. **Defect 4 — status JSON shapes + manifest equality + no default ok
   (fixed).** Before issuing ANY seal (slice 1/2 record write, slice-3 final
   record write) checkpoint.py now validates the ACTUAL narrow JSON shapes:
   `validate-selftest[-<n>].json` = exactly {selftest:"validate.py", ok:true,
   results:[55 × {check, ok:true}]} with closed label grammar + uniqueness +
   five-verb coverage; `agent-canvas-child.json` = the exact 17-key protocol
   with discovered/started/tests_run/passed == 89, five zero counters, seven
   `is True` flags, verdict == "ok". Paths are pinned to fixed closed names
   under EVID (`require_evid_file`; traversal → `status-json-path`), and
   summarize re-validates all three slices from deterministic paths.
   Manifest equality: `manifest_pre_sha256 == manifest_post_sha256` is
   enforced in `load_record` (every reader), at write time, and via the
   final recheck. Prerequisites can never be "ok" by default: runner
   `GUARD_PRE`/`GUARD_POST` initialise to "pending" (set "ok" only after
   the full guard sequence); every write-record status arg is required;
   `--preserve` values are checked at write time (slice 1 "ok", slice 2
   "skipped-chain-one-shot"). Closed problem ids only; supplied strings are
   never echoed.
5. **Defect 5 — static sweep findings (fixed/verified).** (a) slice-3
   `record-extra-empty` would have blocked the failure record when no verb
   ran — now expected-map-driven (empty allowed on failure; green finals
   still require non-empty). (b) `load_record` slice-3 extras must accept the
   empty dict on failure paths while keeping the closed key grammar. (c)
   marker cross-field semantics verified: markers are recorded EXACTLY for
   rc=="0" verbs (a failed verb's touched marker file is deliberately NOT
   bound). (d) runner `--continue` arg-count/basename/seal regexes verified
   strict (rc 2); `die` exits 2; default zero-argc refusal verified at both
   layers. (e) GUARD defaults verified "pending" (see 4). (f) the
   strictly-closed mode set and the historical/default contracts
   (`--no` args, budgets, five gates, default five-verb serial order, no
   checkpoint.py invocation) are preserved untouched.

**Sandbox (CODE ONLY this round).** `offline/fixtures-f11.py` builds the
synthetic VERIF/EVID trees (111 XML files, Stainless report, 12-case e2e
artifacts, reload/scale/migration run dirs, slice-1 EVID state, 55-shape
selftest + 17-key 89-shape child JSON, timestamps relative to build time so
windows pass) and drives the product `checkpoint.py` UNMODIFIED via
subprocess; `offline/controls-f11.sh` runs the control groups (fixture +
regression of defects 1–4, layout/claims, runner dispatch + claim ordering
+ replay, windows, no-leak assertions, summarize postlude green/failed).
All fixture state lives inside the private draft slug (`<slug>/target/
verification/...`, matching the product's ROOT derivation); no global /tmp,
no live PG/sbt/docker, no tooling-profile changes, no stub or test path in
the product, no credential/private-log reads. NOT executed in F11.

### 8e. F12 corrections (OFFLINE SLOT — sandbox-harness verified, LANDED)

The F12 exclusive offline slot exercised the FULL bash-section →
Python-checkpoint interaction on a sandbox harness (private harness copies
of the runner; every external probe, the pin/launcher, child verbs, the
lifecycle and sbt replaced by in-sandbox synthetic fixtures; scheduling,
layout, checks, selftest/child schema and checkpoint code preserved
exactly). Measured results: checkpoint chain **75/75/0** (two independent
fresh runs), default no-arg run **0**, guard battery **30/30** (pin,
tracking, pg-idle, toolchain, migration-run/verify/checkpoint absence,
env-override refusal without value echo, bad invocation, verify-layer
zero-argc/bogus refusal, stage-entry drift refused BEFORE any slice-2
verb, verb-failure record with skipped-after-failure and no silent
schedule drop, replay of a completed chain refusing byte-identically),
F11 offline controls **35/35**, real selftest 55-label sorted set SHA256
`7049288d991e8974321af43241887d83d42dd2dfe8be61dfdf6046307538090b`
(newline-joined, no trailing newline), real preflight child JSON exact
17-key 89/89.

**Product fixes (launch blockers, all sandbox-found):**
1. `write-record` validated `--next-stage` for slices 1/2 but never stored
   it — every sealed slice-1/2 record missed a `TOP_KEYS_12` key, so EVERY
   `--continue` failed `record-schema-keys`. Fixed: store it.
2. `load_record`'s guards literal `["aux_failed", "postlude_ok", "post",
   "pre"]` was NOT in sorted order (`"post"` sorts before `"postlude_ok"`),
   so EVERY valid record failed `record-guards-schema` at every reader.
   Fixed: corrected literal.
3. `verify-prior` slice-2: the dedicated `layout-claims-pre-exist` check
   sat AFTER the extra-entry loop, and `claims` is not in `base_allowed` —
   the loop always fired `layout-extra-entry` first, making the dedicated
   id unreachable dead code. Fixed: claims check moved before the loop.

**Sandbox-only fixes (NOT product):** fixtures `build_evid_slice1` was
missing its `slug` parameter (NameError → `problem:internal`; never
exercised in F11, code-only slot); controls `pyedit` double-dash
(`python3 - "$@"` plus callers' explicit `-` made `sys.argv[1] == '-'`,
silently failing every heredoc edit); controls slice-2 fixture was missing
the `selftest-2` directory required by the slice-3 entry layout.

No real release was launched in F12; the actual release must start ENTIRELY
FRESH in an uncapped session (three fresh foreground sections to be
assigned after review).
