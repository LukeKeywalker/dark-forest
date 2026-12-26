# e2e/m3-ingest.md — M3 observer-compatibility `ingest` e2e case (executor E)

> **Status: PUBLISHED (authored, STATIC-ONLY slot — nothing compiled or executed; the first
> live run belongs to the coordinator's authorized build/e2e slot).**
> Owner: M3 executor E (Pi-Base-Local High). Owned paths:
> `e2e/harness/ingest.mjs`, `e2e/harness/synthetic-reporter.py`, this file.
> The `ingest` case is INDEPENDENT: the main-dispatch + coverage integration and the `plant`
> case are a LATER worker's assignment (see §2 for the exact integration surface).
> No existing M1/M2 case, harness file, fixture, or inventory entry was modified.
> Behavior sources (source-only reading, synthetic only): `darkforest/observers/reporter.py`
> (the REAL producer, unmodified), `darkforest/web/ingestion.py`, `darkforest/events/*`,
> `tests/web/test_replay.py`, `server/m3-ingest.md` (C), `tools/engine/m3-ingest.md` (A),
> `tools/engine/m3-creation.md` §5 (B), `e2e/contract.md`, `e2e/m2-contract.md`,
> `docs/dark-forest-{rewrite,e2e}.md`, `docs/milestones/m2.md` §A.19–20 + `m3.md`.
> **No real data, state, logs, env files, keys or credentials were used or are reachable.**

---

## 1. What this case proves

1. **Real producer compatibility**: the ACTUAL `darkforest.observers.reporter.Reporter`
   (emit → SQLite outbox queue → restart persistence → delivery over its REAL unmodified
   urllib opener with `NoRedirect`) runs against the REAL Scala `POST /ingest` endpoint:
   204 drains rows; 400 splits the batch by halving until a single poison row is quarantined
   at 400; 401 retries with backoff and never quarantines; duplicate redelivery enriches
   server-side (first-seen labels win, source/transcript filled); conflicting replay is
   quarantined locally at 400 exactly mirroring server-400 delivery semantics.
2. **Raw HTTP producer matrix** (`postIngest`): auth (missing/wrong/cookie-ignored/
   duplicate-header), invalid mix + wire-shape atomicity, conflicting replay/source/clock,
   field clocks (tie by event-id code point, late-older born=min, newer wins), first-seen
   enrichment, parent cycles in BOTH directions with total rollback, exact-duplicate
   inertness (no row/head/rev movement), batch bounds 1/500/501/empty, the 1 MiB boundary
   (exact + over) on BOTH mounts incl. the genuine chunked (no Content-Length) path,
   zero Content-Length, malformed UTF-8, and the 204-truly-empty contract.
3. **Live mounted M2 projection/history of the confirmed legacy root**: a canonical
   `canvas:<lowercase-uuid>` root (workspace `oak`) is created ONLY through the real
   producer path; the mounted progressive UI must show it, its history must be readable
   (raw protocol + mounted pane), SQL claim revisions/audit/receipts must be untouched by
   all ingest activity, archive hide/reactivate must propagate (managed record → hidden →
   denied history → reactivation), and the `maple` workspace must stay unauthorized.
4. **No data leaks (NON-VACUOUS)**: `session:synthetic-leak` is attached to the VISIBLE
   oak root and carries a real tool error; its row is positively asserted in `node_events`,
   its history is read over a real socket and mounted in the browser pane BEFORE redaction
   is checked. Synthetic transcript input/output markers must never appear in WS wire
   traffic, rendered DOM, raw history frames, or `node_events` data; history data must be
   bounded-safe JSON with closed kinds only (kind check scoped to this case's synthetic
   nodes — seeded M1/M2 kinds include values like `observer`).

Independent SQL verification uses the **planned ingest storage surface** (§6) with REAL
column names and safe predicates returning counts/booleans — never raw JSON in evidence.

## 2. Integration surface (for the main-dispatch/coverage worker; NOT this worker's files)

The dispatcher must, all IN MEMORY (no argv, no files, no reports — coordinator directive):

1. **Generate `producerToken` once per run**: `crypto.randomBytes(32).toString("hex")`
   (or equivalent) — ephemeral, synthetic, used for THIS run only.
2. **Server env**: pass the SAME value to the server process as `DF_INGEST_TOKEN`
   (`ServerConfig.scala` reads it; unset ⇒ every request 401s). `ServerProcess` currently
   builds its env from `pg.env` + fixed synthetic vars only — the integrator must add an
   in-memory env overlay (e.g. an optional `extraEnv` constructor/start option) and set
   `DF_INGEST_TOKEN` there. The token must NEVER be written to `pg.env` or any file.
3. **Dispatch**: add `"ingest"` to `CASES` in `e2e/harness/main.mjs` and call
   `runIngestCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken })`
   (import from `./ingest.mjs`); keep every existing M1/M2 case untouched.
4. **Coverage**: add `"ingest": [...]` to `e2e/coverage.json` with EXACTLY the 46 ids in
   `M3_INGEST_EVIDENCE_IDS` (exported by `e2e/harness/ingest.mjs`, execution order).
   No skips, no weakening; the inventory enforcement (`checkCoverage`) then fails the run
   on any missing/failed id.
5. **Case timeout**: the SUITE timeout stays at its default (300 s) — unchanged. The case
   is designed to fit: reporter delivery waits are 15–25 s bounds over loopback-ms delivery,
   M2 waits 12–20 s over live projection convergence; typical runtime is far below the bound.
6. **`plant` reuse**: `postIngest(server, producerToken, events, { path, chunked, auth, headers })`
   is exported for the later plant worker (same origin/token envelope, integer status,
   204-emptiness enforced).
7. `python3` must be on PATH at run time (suite prerequisite — `characterization/run.sh`
   checks it; NO install happens in this slot). The harness spawns
   `python3 -B e2e/harness/synthetic-reporter.py` with a from-scratch env.

## 3. Safety envelope (enforced in code, not just documented)

- **Origin**: `validatedRunOrigin` accepts EXACTLY `http://127.0.0.1:<port>` with
  1024 ≤ port ≤ 65535, cross-checked against `server.port`; anything else refuses to run.
  Endpoints are built ONLY from the validated origin — `DARKFOREST_INGEST_URL` and every
  other env endpoint is ignored by construction (the Python child env carries no
  `DARKFOREST_*`/proxy vars at all).
- **Redirects/proxies**: Node fetch uses `redirect: "manual"` and THROWS on any 3xx (the
  producer contract has no redirect; the real Reporter's `NoRedirect` parity). Node fetch
  never consults env proxies; the Python child env is built from scratch and the driver
  scrubs `os.environ` again before importing the project + sets `no_proxy=*`.
- **Token channels**: `producerToken` flows only (a) as a fetch `Authorization` header,
  (b) on the reporter child's **stdin pipe**, (c) as `DF_INGEST_TOKEN` in the server
  process env (dispatcher). Never in argv, never in a file, never in a recorded detail
  (`Recorder.record` details carry statuses/counts/ids only). The Python key is injected
  IN MEMORY: `Path.read_text` is patched for ONE fake path during `Reporter.__init__`
  only; ANY other read during construction raises (fail-closed proof no real key file is
  touched); the patch is removed immediately after construction.
- **PgHarness is READ-ONLY in this case**: no DDL/DML from the harness. Every fixture row
  in the M2 world (conversations/nodes/node_flat for the legacy root) comes into existence
  through the REAL producer path (reporter/`postIngest` events + the ingest storage
  bridge). This case therefore also doubles as the bridge contract check (§6).
- **Isolated temp SQLite**: queue files live under a `mkdtemp` dir (`df-ingest-reporter-*`)
  under the REAL system tmp root (`fs.realpathSync(os.tmpdir())` — symlinks resolved),
  created by THIS run; the Python child's `cwd`/`HOME`/`TMPDIR` are that run-owned dir.
  Cleanup is NARROW: only that exact mkdtemp dir is removed, and only after verifying
  dirname == resolved tmp root, the run prefix, and realpath equality (never a broad sweep).
  No worker daemon outlives the case: driver threads are daemons and the driver terminates
  via `os._exit`; the harness additionally SIGTERM→SIGKILL-guards every child
  (120 s main / 30 s wrong-key hard bounds).
- **Strict endpoint validation (both sides)**: Node validates `server.origin` against
  `^http://127\.0\.0\.1:(\d+)$` + ephemeral range + `server.port` agreement; the Python
  driver re-validates the stdin endpoint with `re.fullmatch`
  (`http://127\.0\.0\.1:(\d{2,5})/ingest`, port 1024..65535). No env endpoints, no proxies,
  no foreign hosts anywhere.
- **Bounded observable evidence**: every wait polls observable state (SQL predicates,
  HTTP statuses, DOM rows, child stdout phases, queue counts). The wrong-key probe proves
  real attempts by OBSERVING the real opener: a pure-delegation wrapper around
  `rep.opener.open` counts `HTTPError` 401 observations, and a bounded wait (15 s deadline,
  50 ms poll) requires >= 2 observed 401s (delivery's first attempt is immediate; the 401
  backoff starts at 1 s, so >= 2 occur within ~1.1 s). No time.sleep-based negative window.
- **No raw bodies / redaction**: no event payload, transcript text, token, or server log
  content is recorded; failure details carry bounded statuses/counts/ids/selector names
  only. UNEXPECTED exception strings are REDACTED on both sides before they can reach a
  report: the Python driver emits only `TypeName: <redacted>` (Bearer tokens, absolute
  paths, long hex runs stripped; config lines never echoed), and the Node harness redacts
  child stderr tails / error-phase strings identically. Our own PhaseError messages are
  synthetic by construction.
- **No real files for the fake key**: `FAKE_KEY_PATH` is never opened by the OS —
  `Path.read_text` is patched for exactly that one path during `Reporter.__init__`; ANY
  other read during construction raises (fail-closed proof). The patch is removed
  immediately after construction.

## 4. Fixed synthetic fixture (deterministic; byte-identical constants in both files)

| Constant | Value | Notes |
|---|---|---|
| forest | `main` | seeded baseline |
| `ROOT_UUID` | `3f2b7c9e-1a4d-4e8b-9c2f-6d8a1e3b5c7d` | canonical lowercase; oak legacy root |
| `MAPLE_UUID` | `7c1e9d3b-5a2f-4c8e-b6d4-9f1a3c5e7b92` | unauthorized workspace root |
| `ROOT_NODE` / `MAPLE_NODE` | `canvas:<uuid>` | canonical node ids |
| `T0` | `1700000000` | fixed synthetic epoch seconds; all clocks integer-valued (projection-stable); offsets per test below |
| digests | `"a"*64`, `"b"*64`, `"c"*64` | synthetic call keys |
| leak markers | `SYNTHETIC-ENRICH-INPUT-9f2c`, `SYNTHETIC-TRANSCRIPT-LEAK-8a1b`, `SYNTHETIC-TRANSCRIPT-OUTPUT-52e9` | must never reach wire/DOM/node_events |
| session nodes | `session:synthetic-ingest`, `-clock`, `-enrich`, `-cyc-*`, `-dup`, `-leak`, `session:synthetic-enrich-reporter`, `session:synthetic-ingest-a1`, `agent:synthetic-ingest-a2`, `session:synthetic-split`, `session:synthetic-conflict-reporter` | distinct per concern; none is an M2 tree member |
| seed anchors | `conv-oak-target` rev 7 (free), ana/ben/rae oak grants, no maple membership | `SyntheticSeed` baseline |

M2 fixture events (posted as ONE atomic batch through `postIngest`, never seeded by SQL):
`ing-m2-create-oak` (create, `{conversation: ROOT_UUID, workspace: "oak"}`, t=T0+1000),
`ing-m2-field-1` (metadata model/branch, T0+1001), `ing-m2-field-2` (activity +
`activity_summary`, T0+1002), `ing-m2-create-maple` (create maple, T0+900).
Archive/reactivate: `ing-m2-archive-1` (metadata archived=true, T0+1100),
`ing-m2-reactivate-1` (metadata archived=false, T0+1110).
Leak fixture (posted in `phaseM2Projection` AFTER the oak root is projected and visible,
so the assertions are non-vacuous): `ing-leak-attach` (`link` event attaching
`session:synthetic-leak` with `parent=ROOT_NODE`, T0+700) + `ing-leak-transcript` (tool
error + transcript with the leak markers, T0+701). Both carry a hard 204 assert (else
THROW before any leak check); the tool-error row must then positively exist in
`node_events`, and its history must be read (raw socket) + mounted (browser pane) before
redaction is checked (§5.4).

## 5. Required evidence matrix (46 ids; EXACTLY `M3_INGEST_EVIDENCE_IDS`)

Each row: **id — arrange/act — required observation**. All observations are recorded by
`Recorder.record`; an id that never runs is a hard coverage failure (no skips).

### 5.1 Reporter compatibility (7)

**Commit discipline (CRITICAL, applies to every row below):** the real `Reporter.emit`
 does NOT commit (only `delivery()`/`beats()` commit, via `with self.lock, self.db`).
 Every synthetic emit group is therefore executed by the driver under
 `with rep.lock, rep.db:` — the lock held (delivery cannot interleave; it takes the same
 lock) and the transaction COMMITTED — before any `db_count` on a separate connection,
 any close/restart, any `start()` of delivery, or any outcome check (INCLUDING injections
 made after delivery has started). The (before, after) queue counts taken INSIDE that
 block assert the enqueue happened NON-VACUOUSLY (`after - before == expected delta`:
 e.g. delta 1 from two same-id emits proves the queue-side merge). `Reporter.emit` takes
 keyword-only arguments after `source`; the driver passes `(args, kwargs)` tuples only.

| id | act | required |
|---|---|---|
| `ing-reporter-baseline-delivery` | driver phase `baseline`: 3 emits (activity/turn/usage on session/agent nodes) → real `delivery()` | child: queue 3→0 via 204, rejected 0. SQL: the 3 sha256 event ids present in `ingest_events` (count=3) |
| `ing-reporter-restart-persistence` | phase `restart`: 2 emits, `db.close()`, NEW Reporter same file | survived=2; post-restart drain via 204; SQL: both ids present |
| `ing-reporter-local-duplicate-merge` | phase `enrichment` stage 1: same id emitted twice pre-delivery (differing labels) | queue merges to 1 row (`merge_replay`, unmodified); SQL: count=1, stored `activity_summary`=first label, `tool_label` filled |
| `ing-reporter-server-enrichment` | phase `enrichment` stages 2–3: deliver E1 (transcript empty-input, first label), then redeliver same id with source + completed transcript + second label | SQL: count=1; `source_ref` present with call_key A; transcript input = the shared marker; `activity_summary` = FIRST label + `tool_label`=Bash |
| `ing-reporter-conflict-quarantine-400` | phase `conflict`: emit G1, then same id with differing non-label data (never started) | child-local: queue=1 (original kept), rejected=1 status 400 (`merge_replay` ValueError path mirrors server-400 quarantine) |
| `ing-reporter-server400-split-quarantine` | phase `split`: [ok, poison(step w/o source_ref), ok, ok] → real halving | child: queue 0, rejected=1 status 400. SQL: poison id absent; the 3 ok ids present |
| `ing-reporter-wrong-key-retry` | separate child, wrong synthetic key, 1 committed emit; real opener wrapped with a pure-delegation 401 counter; bounded wait >= 2 observed 401s | >= 2 real 401 attempts observed (no sleep-based window); queue=1, rejected=0 (retried, never quarantined); positive 401 proof = `ing-http-auth-wrong-401` |

### 5.2 HTTP producer matrix (28)

| id | act | required |
|---|---|---|
| `ing-http-preflight-token-wired` | 1-event valid batch + run token (first act of the matrix phase) | 204 (204-truly-empty enforced). Non-204 ⇒ record + THROW with the DF_INGEST_TOKEN wiring hint (fail fast before the matrix) |
| `ing-http-auth-missing-401` | POST no Authorization | 401 |
| `ing-http-auth-wrong-401` | POST wrong synthetic Bearer | 401 |
| `ing-http-auth-cookie-ignored-401` | synthetic `df_session` cookie, no Authorization | 401 (cookies never authenticate on /ingest) |
| `ing-http-duplicate-auth-header-401` | raw socket, TWO Authorization headers | 401 (never guess which to compare) |
| `ing-http-invalid-mix-atomic-400` | [valid, invalid state] batch; + duplicate-key wire-shape string probe | both 400; ALL THREE event ids absent from `ingest_events` (phase 1 precedes ALL application) |
| `ing-http-conflict-replay-400` | insert `ing-conflict-data` (reading); replay same id with `writing`; + same-batch conflicting duplicate | cross-batch 400 with stored `reading` preserved; same-batch 400 with 0 rows (atomic rollback) |
| `ing-http-conflict-source-400` | insert with source call_key A; replay with call_key B; insert t=T0+31, replay t=T0+32 | both 400; stored call_key A and stored t preserved (canonical integer-form predicate) |
| `ing-http-clock-tie-by-event-id` | batch [`ing-clock-tie-a` (thinking), `ing-clock-tie-z` (tool)] equal t=T0+100 — EXPLICIT a/z ids ('low' sorts HIGHER than 'high', so a/z removes all doubt) | 204; node record: activity clock t=T0+100 clock=`ing-clock-tie-z` AND value kind=text value=`tool` (winner asserted on VALUE and CLOCK; 'z' > 'a'); born=T0+100 |
| `ing-http-clock-late-older-born-min` | late event t=T0+50 (loses) | 204; born=min→T0+50; activity clock STILL `ing-clock-tie-z`/`tool` (no displacement) |
| `ing-http-clock-newer-wins` | event t=T0+200 | 204; activity clock t=T0+200 clock=`ing-clock-newer` value=`reading`; born stays T0+50 |
| `ing-http-first-seen-enrichment` | `ing-enrich-1` (transcript empty-input + first label) → 204; redelivery with source + completed transcript + second label → 204 | count=1; source filled; transcript input=marker; first label kept + tool_label filled; node record md5 STABLE (no double node effect) |
| `ing-http-cycle-inbatch-rollback` | ONE batch [X→Y, Y→X] | 400 ParentCycle; 0 node rows for X/Y (total atomic rollback) |
| `ing-http-cycle-crossbatch-both-directions` | dir1: X2→Y2 (204) then [Y2→X2, valid Z] (400); dir2: Y3→X3 (204) then X3→Y3 (400) | first claims preserved (parent predicate); Y2/X3 rows absent; Z event row absent (atomic); both directions |
| `ing-http-exact-duplicate-inert` | `ing-dup-1` twice | both 204; count=1; forest head after-dup == head after-first (duplicate advances nothing); node record md5 stable |
| `ing-http-batch-1-204` | 1-event batch | 204 |
| `ing-http-batch-500-204` | 500 distinct-event batch (~60 KB) | 204; stored prefix count=500 |
| `ing-http-batch-501-400` | 501-event batch; + 2-event control on mount 2 | 501→400 (oversizedBatch, bound re-checked at store); control→204; the 501 batch persisted nothing (count=2 = control only) |
| `ing-http-batch-empty-400` | `[]` on BOTH mounts | 400/400 (emptyBatch; Python silent no-op deliberately not reproduced) |
| `ing-http-size-1mib-204` | valid batch + trailing whitespace padded to EXACTLY 1048576 bytes, /ingest | 204 (trailing JSON whitespace parses — server spec §6 pin) |
| `ing-http-size-over-1mib-413` | 1048577 bytes, /ingest | 413 without reading the body (transport-reset race tolerated via `tryPost`; recorded either way) |
| `ing-http-size-mount2-1mib-204` | exactly 1 MiB, /dark-forest/ingest | 204 (mount parity) |
| `ing-http-size-mount2-over-413` | 1 MiB+1, /dark-forest/ingest | 413 (mount parity) |
| `ing-http-chunked-1mib-204` | genuine stream body (`duplex: "half"` — required by Fetch for stream bodies; no Content-Length), exactly 1 MiB | 204 |
| `ing-http-chunked-over-1mib-413` | stream body 1 MiB+1 | 413 |
| `ing-http-size-zero-cl-413` | empty string body (Content-Length 0) | 413 (Python `0 < size` parity) |
| `ing-http-malformed-utf8-400` | raw bytes with an invalid UTF-8 sequence inside a JSON string | 400 (strict CharsetDecoder REPORT before parsing); 0 rows |
| `ing-http-204-empty-body` | dedicated valid batch | 204 TRULY empty — enforced inside `postIngest` on EVERY 204: `Content-Length` header absent or exactly `0` (fetch DISCARDS 204 bodies, so the header check is the real proof) AND empty body |

### 5.3 Live mounted M2 projection + invariance (8)

| id | act | required |
|---|---|---|
| `ing-m2-legacy-root-projection` | post the 4-event M2 fixture batch (204); bounded SQL wait | `conversations`/`nodes`/`node_flat` all carry the SAME canonical id `canvas:<ROOT_UUID>` (workspace oak, owner NULL, rev 0, not chain_hidden); `ingest_events` has `ing-m2-create-oak`. Rows exist ONLY via the producer path |
| `ing-m2-legacy-root-visible-browser` | ana's isolated context; page opened BEFORE the fixture; bounded DOM wait (20 s) | the mounted progressive window renders the canonical root row (live convergence via the real projection path) |
| `ing-m2-legacy-root-history` | raw `m2.history` read + click row → mounted pane | raw rows ≥ 1, kinds ⊆ the closed 14-kind vocabulary, no leak markers in the page JSON; mounted `.history-row` count ≥ 1 (bounded) |
| `ing-m2-archive-hide` | `ing-m2-archive-1` (metadata archived=true) → 204; bounded waits | `ingest_managed` row (conversation_id = bare UUID, action archive, changed=T0+1100, event_id exact); hidden propagation (`conversations.hidden` OR `node_flat.chain_hidden`); fresh authorized window EXCLUDES the root; live DOM drops the row (bounded) |
| `ing-m2-archive-hidden-history-denied` | raw history read while hidden | empty page (denial carries no owner/revision) |
| `ing-m2-reactivate-visible` | `ing-m2-reactivate-1` (archived=false, later clock) → 204 | managed active record (changed=T0+1110, event_id exact); unhidden; live DOM re-shows the root; history rows back |
| `ing-m2-maple-root-ineligible` | maple fixture created by the same batch | window excludes `canvas:<MAPLE_UUID>`; direct history empty; SQL eligibility (Read grant on the flat workspace) denied |
| `ing-m2-claim-rev-unaffected` | captured baseline BEFORE any ingest; compared after ALL ingest incl. archive cycle | `conv-oak-target` rev 7 held; legacy root rev 0; audit count unchanged; receipt count unchanged (run telemetry never increments the claim revision; ingest writes neither) |

### 5.4 Leak assertions (3)

| id | act | required |
|---|---|---|
| `ing-leak-transcript-not-in-wire` | fixture made NON-VACUOUS first: `session:synthetic-leak` ATTACHED to the visible oak root (`link` event, parent=ROOT_NODE) + real tool error (both 204, else THROW); tool-error row POSITIVELY exists in `node_events`; history READ over a REAL socket (raw frame text checked); history MOUNTED in the browser pane (pane load travels the page's captured WS). Then: page-level WS capture init script (bounded 500 frames) | non-vacuity chain holds (row exists, raw rows >= 1, pane rows >= 1) AND no leak marker in page wire OR in the raw history frame |
| `ing-leak-transcript-not-in-dom` | `document.body.innerText` after the full M2 phase; the mounted leak history pane itself must be rendered | no leak marker AND pane rows >= 1 (non-vacuous for the attached node) |
| `ing-leak-history-safe-data` | independent SQL over `node_events` | 0 rows containing any marker (global scan — markers are unique synthetic strings); kind-vocabulary check SCOPED to this case's synthetic ingest nodes (seeded M1/M2 kinds include values like `observer` outside the producer 14-kind vocabulary) with SCOPED ROWS > 0 REQUIRED (non-vacuous); every `data` JSON-parseable (an invalid row fails the query loudly — fail-closed) |

## 6. Planned ingest storage surface consumed (storage worker owns implementation)

Real column names; values checked ONLY via safe predicates returning counts/booleans
(jsonb path predicates, `LIKE`, `md5(record)` for stability) — never raw JSON in evidence:

- `ingest_events(forest_id, event_id, node_id, source_time double precision, kind, payload text)`
  — `payload` = full canonical `ProducerJson` event JSON (sorted keys; integral doubles in
  integer form — predicates compare canonical text/values accordingly).
- `ingest_nodes(forest_id, node_id, parent_id, record text)` — `record` = canonical
  `ProducerJson.encodeNode` JSON (`{born, fields:{key:{clock,t,value}}}`); clock keys are
  event ids (coordination `z:`-prefixed per A §4.3 — not exercised by this case).
- `ingest_managed(forest_id, conversation_id, action, changed, event_id)` —
  `conversation_id` = UUID WITHOUT the `canvas:` prefix; `changed` double precision
  (integer-valued clocks compare exactly); `action ∈ {archive, active, delete}` semantics
  per A §4.4 (delete tombstone terminal — not produced by ingest here).
- **M2 bridge expectations** (assignment contract; this case fails loudly if absent):
  workspace `oak` maps directly (ana/ben/rae grants), `maple` unauthorized; the canonical
  `canvas:<uuid>` root shares its id across `conversations`/`nodes`/`node_flat`;
  `node_events` carries bounded safe per-event data (JSON, closed kinds, no transcript/
  raw-body content); managed archive/active propagates to visibility; touched keys drive
  journal/patch invalidation so the MOUNTED UI converges live (A §6; `DF_WINDOW_POLL_MS`
  fallback). The legacy root's `conversations` row is created by the ingest bridge from
  the `create` event — the V7 pre-reservation trigger only guards RESERVED uuids, and
  neither fixture uuid is reserved (no creation in this case).

## 7. Reporter child protocol (`synthetic-reporter.py`)

- **stdin** (one JSON line): `{"mode": "main"|"wrongkey", "endpoint": <validated run-owned
  origin + /ingest>, "key": <producerToken (main) | wrong synthetic literal (wrongkey — the
  real token is NEVER handed to the wrong-key child)>, "workDir": <run temp dir>}`. The
  driver re-validates the endpoint with `re.fullmatch` (strict run-owned loopback +
  /ingest, port 1024..65535) and never echoes the config line (it may carry the key).
- **stdout** (JSONL, one line per phase): `baseline` → `restart` → `enrichment` →
  `conflict` → `split` (main) or `wrongkey` (probe). Each line: `{"phase", "ok", ...bounded
  facts incl. synthetic sha256 event ids...}`. Errors: `{"phase", "ok": false, "error"}` +
  exit 1 — our own PhaseError messages pass through (synthetic by construction); UNEXPECTED
  exceptions are emitted as `TypeName: <redacted>` (Bearer tokens, absolute paths, long hex
  runs stripped, bounded 200 chars). NEVER event bodies, keys, transcripts, config lines,
  or real workspace paths.
- **Commit discipline**: see §5.1 — every emit group runs under `with rep.lock, rep.db:`
  with in-block before/after queue-delta assertions (non-vacuous enqueue) before any
  separate-connection count, close/restart, delivery start, or outcome check.
- **Wrong-key observation**: `rep.opener.open` is wrapped with a PURE-delegation counter
  (counts `HTTPError` 401s; requests/responses untouched, nothing logged); a bounded wait
  (15 s deadline, 50 ms poll) requires >= 2 observed 401s — observable proof of real
  attempts against the live endpoint, replacing any time-based negative window.
- **Exit**: `os._exit(code)` — daemon delivery/beats threads die with the process; no
  joins; no worker daemon survives the case. Hard SIGTERM→SIGKILL bounds: 120 s (main),
  30 s (wrong-key).
- **Env / imports**: spawned with `cwd`=workDir (run-owned; no real workspace paths in
  child state) and a from-scratch env (`PATH`, `PYTHONPATH=repoRoot`,
  `PYTHONIOENCODING`, `LC_ALL`, `HOME`/`TMPDIR`=workDir); the driver re-scrubs proxies/
  `DARKFOREST_*`/`XDG_STATE_HOME` before importing the project. Under SCRIPT execution
  `sys.path[0]` is the script's own dir, so the driver explicitly inserts the project
  root (derived from `__file__`, two levels up) before `import darkforest...`.
  `python3 -B`, `sys.dont_write_bytecode`.

## 8. Known risks / unrun (honest accounting — static-only slot)

1. **NOTHING was executed** in this slot (no Node/Python/Java/checks). The module is
   statically reviewed only; the first live run may surface harness bugs (fixes belong to
   the authorized run slot, preserving every assertion).
2. **Unimplemented dependencies** (expected; the case fails loudly, never silently):
   - the ingest storage writer (ingest_events/ingest_nodes/ingest_managed + M2 bridge +
     journal/patch invalidation) — §6;
   - `DF_INGEST_TOKEN` env wiring in the dispatcher (§2.2 — `ServerProcess` has no env
     overlay yet);
   - the dispatcher/coverage integration (§2.3–4).
3. **Bridge design decisions this case assumes** (flagged for the storage worker's schema
   review): canvas-node events create the `conversations`/Root rows with the SAME canonical
   id; `node_events` rows for ingested events carry bounded safe JSON (history ≥ 1 row for
   the root); managed archive flips visibility via `conversations.hidden` OR
   `nodes.hidden` + projection refresh (the assertion accepts EITHER path); live DOM
   convergence requires journal/notify or the bounded poll fallback.
4. **413 proofs are FAIL-CLOSED**: `tryPost` exists only so a transport reset cannot
   crash the case — every 413 evidence id REQUIRES an observed integer 413; a transport
   error or any other status records a FAILED observation (never a pass). Server responds
   without draining; on loopback the 1 MiB+1 body is normally absorbed by socket buffers
   (server spec §8.3 precedent at 1 MiB+6) and the 413 is received.
5. **Chunked path**: undici stream bodies require `duplex: "half"` (Fetch standard) and
   produce genuine no-Content-Length requests; the exact-1-MiB/over boundaries mirror C's
   `IngestHttpSpec` chunked tests (JDK-side analog). UNRUN — the duplex option and the
   no-Content-Length framing are unverified against the live server in this slot.
6. **Duplicate-Authorization raw probe** assumes http4s surfaces duplicate headers per
   C's auth gate (duplicate ⇒ 401 + `Connection: close`); `DF_INGEST_TOKEN` UNSET (always
   401) is NOT e2e-tested here (would require a server restart without the token — unit
   spec territory, C's `IngestHttpSpec`).
7. **Reporter wrong-key observation timing**: >= 2 observed 401s occur within ~1.1 s
   (immediate first attempt + 1 s backoff); the 15 s bounded wait has large headroom, but
   the observation depends on the real delivery loop actually attempting (a server that
   silently accepts would fail this probe — correct fail-closed behavior).
8. **Python version**: the driver uses stdlib only (json/os/re/sqlite3/sys/time/pathlib/
   urllib.error); no version pin exists in-repo beyond `characterization/run.sh`'s
   `command -v python3` check. No install was performed.
9. **Timing**: the case is designed to fit the UNCHANGED default suite timeout (300 s):
   reporter waits 15–25 s, M2 waits 12–20 s, all over loopback-ms operations; typical
   runtime is far below the bounds. The 500-event batch (~60 KB) and 1 MiB probes are
   bounded by `postIngest`'s 15 s per-request abort.
10. **Determinism**: all clocks/ids are fixed constants; the only run-varying value is the
    ephemeral `producerToken` (never recorded). Seed 21627 jitter is NOT used by this case
    (no correctness dependence on it).
11. **Leak-mount pagination assumption**: the leak child row is assumed to sit inside the
    loaded window page (fresh disposable DB per case; seed root births 50..300 << the
    fixture root birth T0+1000, so the fixture root sorts at the TOP of the birth-DESC
    window and its child follows immediately in DFS order). If B changes window slot
    placement/pagination, the bounded mount wait fails loudly (fail-closed, no weakening).
12. **Scoped node_events assumption**: the positive leak-row assert and the scoped
    kind-vocabulary check assume the bridge writes `node_events` rows keyed by the event
    kind (e.g. `tool error`) for ingested events on projected nodes, with `data` as
    bounded safe JSON. A different kind mapping fails loudly (bridge contract review).
13. **Redaction trade-off**: unexpected-exception detail is reduced to `TypeName: <redacted>`
    (paths/hex/Bearer stripped) — debuggability is intentionally traded for the no-secrets
    directive; our own PhaseError messages remain fully diagnostic.

## 9. Ownership / touched paths

- NEW (this worker): `e2e/harness/ingest.mjs`, `e2e/harness/synthetic-reporter.py`,
  `e2e/m3-ingest.md`.
- READ-ONLY imports (no modification): `e2e/harness/{browser,m2,pg,report,server}.mjs`
  conventions, `server/m3-ingest.md`, `tools/engine/m3-{ingest,creation}.md`,
  `darkforest/observers/reporter.py`, `darkforest/web/ingestion.py`,
  `darkforest/events/*`, `tests/web/test_replay.py`, migrations V1–V3, `SyntheticSeed`.
- NOT touched: `e2e/coverage.json`, `e2e/harness/main.mjs`, `e2e/run`, any M1/M2 case or
  fixture, observers/dashboard/services/plans, `build.sbt`, git state. No staging/commit.
