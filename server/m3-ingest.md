# DarkForest M3 — producer ingest boundary (PUBLISHED by executor C, M3 ingest)

> **Status: PUBLISHED (authored, NOT yet compiled/run — static-only slot).**
> Owner: M3 executor C (Pi-Base-Local High). Owned paths:
> `wire/src/{main,test}/scala/darkforest/wire/ingest/**`,
> `server/src/{main,test}/scala/darkforest/server/*Ingest*.scala`,
> `server/src/main/scala/darkforest/server/ServerApp.scala` (ingest section ONLY),
> `server/src/test/scala/darkforest/server/HttpRoutesSpec.scala`, this file.
> Builds/tests are NOT run in this slot (coordinator grants them later).
> Domain contract: `tools/engine/m3-ingest.md` (executor A — `darkforest.core.ingest`).
> Creation-store contract consumed here: `tools/engine/m3-creation.md` §5.
> Behavior source of truth (source-only reading, synthetic only):
> `darkforest/web/ingestion.py`, `darkforest/web/server.py` (`do_POST` ingest branch),
> `darkforest/events/{source,event_replay,failure_details,tool_details}.py`,
> `darkforest/observers/reporter.py` (the real producer), `tests/web/test_replay.py`.
> **No real data, logs, state files, credentials or service actions were used.**

This file publishes (1) the `darkforest.wire.ingest.ProducerJson` API — the JSON boundary from
HTTP bytes to validated core events and back to round-trippable JSON shared with the PostgreSQL
interpreter — and (2) the HTTP `POST /ingest` producer contract served by the server. It is the
integration contract for the PG ingest writer (landing separately) and for the later E2E task
that drives the real Python Reporter against this server.

---

## 1. Public API (`darkforest.wire.ingest`)

Cross-built JVM + JS (pure Scala runtime + the pinned `ujson` 3.3.1 API only — no Java
serialization, no reflection, no platform types). Reuses the shared core model
(`darkforest.core.ingest.*`) and `Validate.event` as the final semantic gate; the wire layer
owns wire-shape/charset/JSON-strictness errors and maps them to closed codes.

```scala
object ProducerJson:
  /** Decode a producer batch: a JSON ARRAY of 1..500 event objects.
   *  `Left(code)` is a CLOSED error code (never event content). */
  def decodeBatch(text: String): Either[String, List[IngestEvent]]

  /** Encode ONE event in the canonical producer/stored JSON shape (§3). */
  def encodeEvent(event: IngestEvent): String

  /** Decode ONE event object; same strictness as `decodeBatch` items. */
  def decodeEvent(text: String): Either[String, IngestEvent]

  /** Encode a canonical internal node record for storage (§4). */
  def encodeNode(node: darkforest.core.ingest.NodeRecord): String

  /** Decode a node record; storage decoding REJECTS malformed values (never masks). */
  def decodeNode(text: String): Either[String, darkforest.core.ingest.NodeRecord]

  /** Additive convenience: a JSON array of `encodeEvent` outputs (batch transport shape). */
  def encodeBatch(events: List[IngestEvent]): String
```

`Either[String, _]` left values are the closed code vocabulary of §3.4 — fixed constants (plus
`invalidEvent:<ClosedReason>` where `<ClosedReason>` is one of the 21 `InvalidReason` case names
from core). **No error code ever embeds producer-supplied text** (no ids, keys, enum members or
string values are echoed), so codes are safe for logs and for HTTP bodies.

Decoding never throws: every failure — syntax, shape, vocabulary, bounds — is a `Left` code.
Encoding of a well-formed model never throws; `encodeEvent`/`encodeNode`/`encodeBatch` refuse to
emit un-decodable JSON by throwing `IllegalArgumentException` with a content-free message if
handed a number the strict decoder would reject (non-finite, or integral beyond ±(2^53-1) —
unrepresentable in validated domain data, a loud caller bug, not a request path).

### 1.1 Parsing stack (why not plain `ujson.read`)

The pinned `ujson` parser is too lenient for the producer contract (it silently keeps the last of
duplicate object keys, cannot distinguish `1` from `1.0` literals, has no depth bound and does
not reject raw control characters / embedded NUL). The decode path therefore uses a strict
in-house scanner+parser (`StrictJson`, private to `darkforest.wire.ingest`) that enforces
RFC 8259 exactly plus the DarkForest strictness rules of §3.3, and emits a small internal AST
(`JNull/JBool/JInt/JFloat/JStr/JArr/JObj`) that distinguishes integer-form from float-form
literals (Python `type(x) is int` parity for `timeout_ms`/`exit_code`). The ENCODE path uses the
pinned ujson builders (`ujson.Obj/Arr/Str/Num/Bool`) and `.render()` — the same surface the
established `WireCodec`/`M2Codec` use (platform-tested since M1/M2). The raw-text duplicate-key
pre-scan precedent is `WireCodec.findDuplicateKey`; this parser subsumes and strengthens it.

## 2. Boundaries and guarantees

- **HTTP bytes → validated core.** The server strict-decodes UTF-8 (REPORT), then
  `ProducerJson.decodeBatch`, then `IngestStore.accept` under the bounded blocking `dbPermits`.
  Nothing is persisted on any `Left` (core contract §1 atomicity).
- **Validation is core's.** After wire-shape parsing builds the typed `IngestEvent`,
  `Validate.event` runs as the final gate; a `Some(reason)` becomes `Left("invalidEvent:"+reason)`.
  The wire layer never trusts a parsed value to be semantically valid, and never re-implements
  core's semantic rules (charsets, digests, UUIDs, bounds, kind↔shape coupling) beyond what the
  JSON type system requires.
- **Closed kinds/vocabularies.** The 14 kinds and every closed sub-vocabulary (step kinds,
  coordination operation/phase, call scope, transcript finding `where`, run state/activity,
  failure codes, metadata fields, tool names/reasons via core) are mapped by EXPLICIT name-based
  tables in the wire layer; unknown members are unrepresentable and rejected at decode time
  (`unknownEnum`), mirroring core contract §7.5.
- **No Java serialization anywhere.** Storage/event JSON is plain ujson text; node records carry
  a tagged value union (§4.2) so every `FieldValue` case round-trips exactly.
- **No raw content in errors or logs.** Server responses carry only closed codes (§5.4); the
  ingest path logs nothing about events (no event/exception data logging on any branch).

## 3. Event JSON (producer/stored shape — Python parity)

### 3.1 Top-level event object

Exactly the Python stored shape (`ingestion.py::validate` key rule):

```json
{
  "id":    "<1..256 code points, any characters>",
  "node":  "<(canvas|session|agent):[A-Za-z0-9._:-]{1,180}>",
  "t":     <JSON number: integer or float literal; finite; > 0>,
  "kind":  "<one of the 14 kind strings>",
  "data":  <object — closed shape per kind, §3.2>,
  "source_ref": <object — §3.2 source>,   // OPTIONAL; explicit null REJECTED
  "transcript": <object — §3.2 transcript> // OPTIONAL; explicit null REJECTED; ToolError only
}
```

Key rule: `{id,node,t,kind,data}` required; `source_ref`/`transcript` optional; ANY other key
rejected (`unexpectedKey`). `t`, numeric data fields and `reset_at` accept integer OR float
literals; **booleans are never numbers** (core §7.1): `"t": true` → `badType`.

Kind strings (exact): `step`, `create`, `turn`, `outcome`, `activity`, `coordination`,
`wait timing`, `heartbeat`, `usage`, `tool error`, `tool diagnostic`, `link`, `metadata`,
`diagnostic`.

### 3.2 Per-kind `data` shapes (closed key sets; types below)

- **step**: keys ⊆ `{step, activity_summary, tool_label}`, `step` required; after label
  stripping the set must be exactly `{step}` (Python parity). `step` ∈
  `user message | agent response | tool action | tool result`. `source_ref` REQUIRED
  (core `StepShape`).
- **wait timing**: keys ⊆ `{call, related, start, timeout_ms}`, ⊇ `{call, related, start}`.
  `call`/`related` strings (64-hex digest checked by core); `start` boolean; `timeout_ms`
  **integer-form literal only** (Python `type is int` parity: `1.0` → `badType`), range and
  `start`-coupling checked by core.
- **coordination**: keys exactly `{operation, target, phase}`; `operation` ∈
  `wait | started | interacted`; `phase` ∈ `in_progress | completed | failed`; `target` string
  (charset/length core-checked, includes U+2013).
- **tool diagnostic**: keys ⊆ `{tool_event_id, tool_name, tool_reason, exit_code}`,
  ⊇ `{tool_event_id, tool_name}`. `tool_reason` string (membership core-checked); `exit_code`
  **integer-form literal only**, core range −255..255; literals beyond Int range are rejected
  `badNumber` (unrepresentable; Python rejects them via the range check — same 400 outcome).
- **diagnostic**: EITHER keys exactly `{failure_reason}` (one of the two bare strings, core
  checked, node prefix core checked) OR exactly `{failure_code, failure_reason, outcome_id}`
  ± `{reset_at}`. `failure_code` ∈ the 25 snake_case REASONS keys (`five_hour_limit`, …,
  `unknown` — explicit wire table in the wire layer; `failure_reason` must equal the code's
  exact text, core checked); `reset_at` numeric, core bounds `0 < x < 253402300800`.
- **Fields kinds** (`create, turn, outcome, activity, heartbeat, usage, tool error, link,
  metadata`): keys ⊆ the 22 producer data fields
  (`parent, conversation, archived, state, activity, contact, progress, input, output, used,
  capacity, read_seconds, tokens_per_second, profile, assignment, model, workspace, branch,
  worktree, revision, git_observed_at, summary`) PLUS `activity_summary`/`tool_label` labels
  ONLY on `activity`, `turn`, `tool error` (labels on any other kind → `unexpectedKey`;
  Python strips labels only for step/activity/turn/tool error — parity).
  Types: `parent`/`conversation`/`profile`/`assignment`/metadata strings; `archived` boolean;
  `state` ∈ `running|waiting|finished|failed|idle|paused`; `activity` ∈
  `thinking|tool|writing|reading|web search|waiting|idle`; the 8 numeric fields
  (`input, output, used, capacity, progress, contact, read_seconds, tokens_per_second`)
  numeric (finite ≥ 0 core-checked).
- **source_ref** — Canvas branch (taken iff the `conversation_id` KEY is present, Python
  parity): keys ⊆ `{conversation_id, event_id, input_event_id, output_event_id, call_key}`,
  ⊇ `{conversation_id, event_id}`; all string values; core checks canonical lowercase UUID,
  `canvas:`+cid node coupling, source-id charset, 64-hex digests. Call branch: keys exactly
  `{scope, call_key}` or `{scope, call_key, helper_key}`; `scope` ∈ `tool|helper`; node must
  NOT be `canvas:` (core checked); digests core-checked.
- **transcript**: keys exactly `{call_key, tool, input, output, findings, is_command}`;
  `call_key` digest; `tool` ≤ 100 cp; `input`/`output` ≤ 1800 cp; `is_command` boolean;
  `findings` array ≤ 32 of exactly-2-string pairs `[label, where]`, `label` `[a-z_]{1,32}`,
  `where` ∈ `input|output` (bounded evidence limits core-checked; kind/node gating core-checked).

### 3.3 Strict parsing rules (decode side)

1. RFC 8259 exactly: whitespace only space/tab/CR/LF; no leading zeros; no `+`/hex/`Infinity`/
   `NaN` literals; whole input consumed (trailing content → `malformed`); raw control
   characters (< 0x20) inside strings → `malformed`; **malformed decimal/exponent grammar**
   (`1.`, `1.e2`, `1.5e`, `1.5e+`, `.5`, `+1`, `1.2.3`, ...) → `malformed` — a part that
   starts MUST be completed (digits mandatory after `.`/sign), never silently accepted
   (`1.` is NOT `1.0`).
2. **Duplicate object keys** → `duplicateKey` at ANY depth (stricter than Python last-wins and
   than RFC "SHOULD be unique"; a producer that repeats a key is buggy — fail closed; matches
   the established `WireCodec` precedent).
3. **Bounded depth**: nesting > 32 → `depthExceeded` (Python parity: `RecursionError` → 400).
   Real shapes nest ≤ 5. **Per-container item cap**: a container with more than 65536 items →
   `tooManyItems`. Sibling iteration is a `while` loop (NO per-item recursion), so wide/deep
   containers can never stack-overflow; the cap keeps per-container parse work bounded even
   for adversarial 1 MiB bodies (~524288 tokens max — the cap fires only on adversarial input).
4. **Numeric safety**: integer literals with magnitude > 2^53−1 → `unsafeNumber` (Double cannot
   round-trip them; Python ints are unbounded but every producer clock/field here is far inside
   the safe range — core contract §7.4; fail-closed keeps the JSON value-exact). Float literals
   parsing to non-finite (e.g. `1e999`) → `badNumber` (Python `math.isfinite` parity). **Whole
   float literals with |value| ≥ 2^53** (decimal OR exponent form — e.g. `9007199254740992.0`,
   `9.007199254740992e15`, `1e20`) → `unsafeNumber`: the integer-form of the same value is
   already rejected by the digit bound, so the float-form of it must be rejected too —
   otherwise the store would receive an unsafe clock/field (503 retry loops). Whole floats
   BELOW the bound (`9007199254740990.0`, `1700000000.0`) are fine.
5. **String hygiene**: embedded NUL (raw or `\u0000` escape) → `badString`; lone/unpaired
   surrogates (raw or via `\uD800`-style escapes) → `badString`; valid astral pairs round-trip.
6. **Malformed UTF-8** is rejected server-side BEFORE this API (strict `CharsetDecoder` REPORT;
   Python `json.loads(bytes)` parity → 400). `ProducerJson` itself takes `String` and is
   platform-pure; a JVM caller that strict-decodes first gets full coverage.
7. Batch bounds: array required (`notAnArray`); 0 items → `emptyBatch`; > 500 → `oversizedBatch`
   (`RunIngest.MinBatchSize/MaxBatchSize`; core §7.2 — Python's silent `ingest([])` no-op is
   deliberately NOT reproduced at the producer boundary).
8. Closed vocabularies: unknown `kind`/`step`/`operation`/`phase`/`scope`/`where`/`state`/
   `activity`/`failure_code` member → `unknownEnum` (member string never echoed).

### 3.4 Closed error-code vocabulary (`Left[String]`)

`malformed`, `depthExceeded`, `duplicateKey`, `tooManyItems`, `notAnObject`, `notAnArray`,
`missingKey`, `unexpectedKey`, `badType`, `badNumber`, `unsafeNumber`, `badString`,
`unknownEnum`, `invalidNodeRef`, `emptyBatch`, `oversizedBatch`, and the parameterized
`invalidEvent:<InvalidReason case name>` (21 closed core reasons). Nothing else — 16 fixed
codes; clock hygiene reuses `badNumber`/`badString`/`badType`/`missingKey`/`unexpectedKey`.

### 3.5 Canonical encoding (encode side)

- Every JSON object is emitted with its keys **sorted by code point** (single deterministic
  rule; ASCII keys, so platform string order agrees). Top-level event key order is therefore
  `data, id, kind, node, source_ref?, t, transcript?`; `data` keys sorted (Python
  `json.dumps(..., sort_keys=True)` parity for the data object); node-record `fields` keys
  sorted (§4.1).
- Optional parts are emitted **only when present** (`source_ref`, `transcript`, labels,
  `timeout_ms`, `tool_reason`, `exit_code`, `helper_key`, `reset_at`, per-field metadata) —
  never as null. Findings array order is preserved (list order is significant).
- Numbers: `Double` via the pinned ujson renderer (`Value.render` → `StringRenderer` →
  `BaseCharRenderer.visitFloat64`, verified in the ujson 3.3.1 bytecode): an **integral-valued
  double renders in integer form** (`visitInt32`/`Long.toString` — `5000.0` → `5000`,
  `1700000000.0` → `1700000000`) on BOTH JVM and Scala.js (same cross-compiled source,
  deterministic); a **fractional double renders via ujson's `DoubleToDecimalChar`** — the
  shortest round-trippable decimal, a deterministic algorithm identical on both platforms.
  Encoding is therefore **byte-identical across platforms** for the same model value, and
  value-level round-trip holds everywhere: integral forms decode back via `JInt`/`asDouble`
  to the identical Double, fractional forms via the shortest-repr parse. Fractional clocks
  (`t`, field-clock `t`, `born`, `reset_at`) round-trip exactly (pinned by tests incl.
  1700000000.5, 0.5, 10.25, 1/3-class values). `timeout_ms`/`exit_code` (integral forms)
  decode through the integer-only paths (`asLong`/`asBoundedInt`) — never through float.
- Wire-safety guard: the encode path refuses to emit numbers the strict decoder would reject
  — non-finite (`NaN`/±Infinity; ujson would emit bare unquoted tokens) and integral values
  beyond ±(2^53-1) (integer-form digits `asDouble` rejects as `unsafeNumber`) throw
  `IllegalArgumentException` with a content-free message. `Validate.event` already bounds
  `timeout_ms ≤ 2^53-1` and `exit_code ∈ [-255, 255]`, so the guard only fires for
  producer-constructed models core would reject anyway.
- `encodeEvent` emits the Python stored shape faithfully for ANY wire-representable model
  value; semantic validity is the caller's job (`Validate.event`), so encode/decode are not
  required to be inverse on events core would reject (e.g. labels on a `create` event encode
  but do not decode — such events cannot exist after validation).

## 4. Node-record JSON (internal storage shape — shared with PG)

`darkforest.core.ingest.NodeRecord` is the reducer's node-row output and the PG interpreter's
persistence unit. The wire layer gives it an exact, closed JSON encoding — **no Java
serialization, no positional Python list encoding** (the Python `[t, key, value]` lists stay a
Python-internal detail; the Scala storage format is explicit JSON).

### 4.1 Shape

```json
{
  "born": <finite number > 0>,
  "fields": {
    "<fieldKey>": {
      "clock": "<clockKey>",          // 1..258 code points (event id, or "z:" + event id)
      "t": <finite number > 0>,
      "value": <tagged value, §4.2>
    }
  }
}
```

Top-level keys exactly `{born, fields}`. `fields` keys are the closed 24-name FieldKey
vocabulary (Python props names): `parent, conversation, archived, state, activity, contact,
progress, input, output, used, capacity, read_seconds, tokens_per_second, profile, assignment,
model, workspace, branch, worktree, revision, git_observed_at, summary, _failed, _turn`.
Unknown field key → `unexpectedKey`. An empty `fields` object is valid (a node touched only by
a field-less event still has a birth).

### 4.2 Tagged value union (every `FieldValue` case round-trips exactly)

```json
{"kind": "node",   "value": "<NodeId matching (canvas|session|agent): shape>"}  // FieldValue.NodeRef
{"kind": "text",   "value": "<string>"}                                         // FieldValue.Text
{"kind": "flag",   "value": <boolean>}                                          // FieldValue.Flag
{"kind": "amount", "value": <finite number >= 0>}                               // FieldValue.Amount
```

Keys exactly `{kind, value}`; `kind` closed (`unknownEnum` otherwise). Astral characters in
`clock`/`text`/NodeRef values round-trip exactly (surrogate pairs preserved; lengths measured
in code points via core `Validate.codePointLength`). Markers round-trip with their real value
kinds: `_failed` may carry a COPIED STATE CLOCK (Text) or `Flag(true)` (outcome candidate);
`_turn` carries `Flag(true)`; coordination `activity` may carry the internal Text values
`subagent wait`/`thinking`/`tool` — so the decoder does NOT re-validate Text against the
producer enums (semantic validation is the reducer's job; storage round-trips what the reducer
produced).

### 4.3 Storage decoding rejects, never masks (`decodeNode`)

Rejected with closed codes: missing/extra top-level keys; non-object shapes; `born`/clock `t`
non-finite or ≤ 0 (`badNumber`); `clock` empty or > 258 code points (`badString`); clock object
missing/wrong keys (`missingKey`/`unexpectedKey`/`badType`); unknown tagged `kind`
(`unknownEnum`); `amount` negative (`badNumber`); NodeRef value failing the node shape
(`invalidNodeRef`); duplicate field keys (`duplicateKey`); depth/NUL/surrogate hygiene per §3.3;
per-container item cap per §3.3.

**Field/value-kind matching is enforced** (the reducer's write contract — a stored value of the
wrong kind is REJECTED with `badType`, never masked or coerced):

| field keys | required value kind |
|---|---|
| `parent` | `node` (NodeRef) |
| `input, output, used, capacity, progress, contact, read_seconds, tokens_per_second` | `amount` |
| `conversation, state, activity, profile, assignment, model, workspace, branch, worktree, revision, git_observed_at, summary` | `text` |
| `archived`, `_turn` | `flag` |
| `_failed` | `text` with value exactly `failed` (the copied failed-state clock) OR `flag` |

Text CONTENT is not re-validated against producer enums here (semantic validation is the
reducer's job; storage round-trips what the reducer produced) — only the tagged KIND pairing
above. `decodeNode(encodeNode(n)) == n` for every reducer-producible record (pinned by tests,
incl. the exact canonical `{born, fields:{...}}` shape and the empty-fields record).

## 5. HTTP `POST /ingest` producer contract (server)

Served at BOTH `/ingest` and `/dark-forest/ingest` (mount parity with the Python dashboard;
`isKnownPath` 405 discipline unchanged). Query strings ignored (path-only routing, Python
parity). The boundary is `darkforest.server.ServerIngest` (owned file); `ServerApp`'s ingest
section delegates to it.

### 5.1 Order of gates (strict)

1. **Auth FIRST** — producer credential is the `Authorization: Bearer <token>` header ONLY
   (separation from browser cookies: cookies are never consulted on this path).
   - `DF_INGEST_TOKEN` unset ⇒ **always 401** (nothing to authenticate against), regardless of
     headers or body.
   - More than one `Authorization` header (duplicate) ⇒ 401 (never guess which to compare).
   - Comparison is constant-time over the full `"Bearer " + token` string
     (`MessageDigest.isEqual`, UTF-8 bytes) — exact prefix, Python parity.
   - The request body is consumed BOUNDED (at most 1048576 bytes — a hostile oversized body is
     never fully accumulated) before the 401/501 response, and the response closes the
     connection (`Connection: close`; any remainder is unread and cannot be safely reused).
2. **Size bound** — `1..1048576` bytes inclusive:
   - `Content-Length` present: exactly one header required (duplicate/conflicting ⇒ 400 WITHOUT
     reading the body); unparseable ⇒ 400; `0` ⇒ **413** (Python parity: `0 < size` fails →
     OverflowError → 413); `> 1048576` ⇒ **413** — the verdict is immediate and storage-free,
     but a PLAUSIBLE small overflow (declared ≤ 1048576 + 65536) is first DRAINED (bounded
     bytes via `take`/`compile.drain` — never accumulated or parsed — and a bounded 2 s) so the
     producer RELIABLY SEES the 413 (the reporter quarantines on it; an early close mid-upload
     RSTs the sender and the verdict is lost — decision record: §8.3). Implausible declared
     sizes are NEVER trusted: immediate 413 + close. The declared length MUST match the
     delivered stream: an early end ⇒ 400 (truncated JSON would fail the parse gate anyway;
     the explicit mismatch check fails closed). These unread-body rejections close the
     connection (`Connection: close`).
   - No `Content-Length` (chunked): bounded fs2 byte read (`take(1048576 + 1)`, chunk-level
     assembly — no per-byte boxing); more than `1048576` ⇒ 413; zero bytes received ⇒ 413
     (Python `size = 0` parity).
3. **Strict UTF-8 decode** (JVM `CharsetDecoder` with REPORT) — malformed input ⇒ 400.
4. **Parse** — `ProducerJson.decodeBatch`; any `Left` code ⇒ 400.
5. **Accept** — `deps.store` matched as `darkforest.core.ingest.IngestStore`; `accept(forestId,
   batch)` runs under `deps.dbPermits` (bounded blocking pool) via `IO.blocking` — the store's
   own atomicity applies; the server persists nothing itself.

**Transport safety net**: any thrown body-read/pipeline error in the size-to-accept phase maps
to the generic retryable 503 — never a detail-leaking 5xx, never a silent drop. Malformed
input maps to 400. Nothing about the request (headers, body, token, throwable) is ever logged.

### 5.2 Status/body mapping

| Condition | Status | Body | Reporter consequence (reporter.py) |
|---|---|---|---|
| No token configured / wrong / duplicate Authorization header | 401 (+ `Connection: close`) | `{"error":"unauthorized"}` | retry with backoff (transient) |
| Duplicate/conflicting Content-Length, unparseable CL (body unread, `Connection: close`), declared length ≠ delivered stream, malformed UTF-8, any `decodeBatch` Left, any `IngestError` except `UnavailableScope` (invalid / conflicting replay / conflicting source / parent cycle / batch bounds) | 400 | `{"error":"batchRejected"}` | quarantine (permanent; batch halved, single row rejected) |
| Content-Length 0 or > 1048576 (plausible overflow ≤ 1 MiB + 64 KiB drained first, §8.3); chunked stream > 1048576 or empty (`Connection: close`) | 413 | `{"error":"bodyTooLarge"}` | quarantine (permanent) |
| `IngestStore.accept` returns `Left(IngestError.UnavailableScope)` OR throws (DB down, pool exhaustion, any operational failure); thrown transport/pipeline error in the body phase | 503 | `{"error":"ingestUnavailable"}` | retry with backoff (transient) |
| `accept` returns `Right(_)` | **204, empty body, no entity** | — | row(s) deleted from queue (delivered) |
| Store is NOT an `IngestStore` (test stacks only — `TestForest`) with valid auth | 501 (+ `Connection: close`) | `{"error":"ingestNotInM1"}` | n/a (fallback only; production PgStore implements IngestStore) |

Operational failures are **generic and retryable by design**: the reporter quarantines ONLY on
400/413, so every server-side operational fault MUST surface as 503 (never 400/413) to avoid
dropping deliverable events. **No event/exception data is logged or echoed on any branch** —
the 503 body is a fixed string; the caught throwable is discarded (never logged). Responses
that leave the body unread or partially read (401/501/413/CL-gate/mismatch) carry
`Connection: close`; fully-consumed paths (400-after-read, 503, 204) keep the connection.

### 5.3 Store integration (PG writer lands separately)

- The boundary consumes `deps.store: darkforest.core.ingest.IngestStore`
  (`accept(forestId, batch)`, single-key read hooks). `forestId = ForestId(config.forestId)`
  (M3 forest `main`). A stack whose store is not an `IngestStore` keeps the honest M1 501
  fallback — this is the ONLY place 501 may remain, and only for such test stacks.
- The PG writer (separate task) implements `IngestStore` against the V7 schema and MUST honor
  `tools/engine/m3-creation.md` §5: lock order, pre-reservation collision rejection (early
  observer events merge into a PENDING creation without creating the claimable
  `conversations` row), canonical `canvas:<uuid>` lookup, and "run telemetry never increments
  the claim revision". Event rows may be stored via `encodeEvent`/`decodeEvent` JSON or via
  columns + `data` JSON (the codec is the shared round-trippable representation); node rows via
  `encodeNode`/`decodeNode` (§4).
- The boundary itself never touches claim state, the journal, or Canvas; persistence is wholly
  the store's `accept` transaction.

### 5.4 Errors and logs

Closed codes only (§3.4 + §5.2 fixed bodies). No producer-supplied substring (id, key, enum
member, string value, header value, token) appears in any response body or log record on this
path. The server logs nothing about ingest requests (success or failure).

## 6. Tests authored (static-only slot — NOT run; build slot must run them)

- `wire/src/test/scala/darkforest/wire/ingest/ProducerJsonSpec.scala`:
  all 14 kinds encode/decode round-trip (with/without source/transcript/labels); fractional
  clock round-trips (1700000000.125, 0.5, 10.25, 1/3-class values); astral ids in event ids,
  clock keys and text values; marker round-trips incl. copied state clock; every FieldValue
  kind; batch bounds (0/1/500/501); duplicate keys at every level; depth bound; **container
  item cap (65536 items OK; 65537/300000 → `tooManyItems` — wide flat arrays never
  stack-overflow)**; **decimal/exponent grammar battery (`1.`, `1.e2`, `1.5e`, `1.5e+`, `.5`,
  `+1`, `01.5`, `1.2.3`, `--1`, `1--2` rejected; `0`, `-0`, `1e-5`, `0e0`, `1.5e10`, … accepted)**;
  integer-form strictness (`timeout_ms: 1.0`, `exit_code: 1.5` rejected; int accepted);
  unsafe integers (2^53, 2^53+2) **and whole float literals at/beyond 2^53 (decimal AND
  exponent forms: `9007199254740992.0`, `9.007199254740992e15`, `1e20`; below-bound whole
  floats accepted)**; non-finite (`1e999`); booleans-never-numbers; NUL raw+escaped; lone
  surrogates raw+escaped; control chars; malformed escapes; trailing content; unicode
  whitespace rejected; unknown enum members; closed key sets per kind; Validate integration
  (StepShape, WaitTimingShape, CoordinationShape, ParentShape, ConversationShape,
  ArchivedShape, MetadataLength, IdLength, NodeShape, TimeRange, LabelKind, LabelLength with
  the 240/241 astral boundary, transcript/source/diagnostic rules); decodeNode rejection matrix;
  **field/value-kind matching matrix (parent↔node, numerics↔amount, texts↔text, markers↔flag,
  `_failed`↔Text("failed")|flag — mismatches `badType`)**; **legacy run-state wire strings all
  round-trip**; **signed `exit_code` (-1, -255) and non-ASCII failure strings (U+2019) preserved**;
  canonical key-order assertions incl. the exact compact string of a minimal event **and the
  exact `{born, fields:{…}}` node shape incl. the empty-fields record**; error codes
  content-free (marker strings never echoed); no Java-serialization markers in any encoded
  output; encode-side numeric guard throws (non-finite; whole beyond ±2^53-1);
  `decodeBatch(encodeBatch(xs)) == xs`.
- `server/src/test/scala/darkforest/server/IngestTestStore.scala` (test-only harness):
  `IngestCapableForest` — a `ForestStore with ForestReads with IngestStore` wrapper delegating
  the M1/M2 surface to `TestForest` and recording `accept` calls; injectable next-result/throw
  for conflict/operational paths; dedicated bounded boot helper mirroring `ServerTestSupport`;
  `sendPublisher` (raw `BodyPublisher` send — `ofInputStream` frames WITHOUT Content-Length,
  the genuine chunked path).
- `server/src/test/scala/darkforest/server/IngestHttpSpec.scala` (real Ember, synthetic only):
  auth matrix (no token ⇒ 401 always; missing/wrong/duplicate Authorization ⇒ 401; cookies
  never authenticate); both mounts; size gates (CL 0 ⇒ 413; CL > 1 MiB ⇒ 413 single-shot with
  the REAL full oversized upload — bounded drain, no retry; **CL exactly 1 MiB + 1 ⇒ 413**;
  empty ⇒ 413;
  **exactly 1 MiB with trailing JSON whitespace ⇒ 204**; **no-CL chunked: exactly 1 MiB ⇒
  204, 1 MiB + 1 ⇒ 413**); malformed UTF-8/JSON ⇒ 400; **oversized container (65537 items) ⇒
  400 (`tooManyItems`, no stack overflow)**; 0/501-event batches ⇒ 400; invalid event ⇒ 400;
  conflicting-replay injection ⇒ 400; `UnavailableScope`/throw ⇒ 503 generic; **true accept ⇒
  204 empty + the recorded accept callback carries the exact parsed batch** (ids/kinds/values
  asserted, forestId `main`); 501 fallback preserved for non-IngestStore stacks.
- `HttpRoutesSpec.scala`: existing gates untouched (401/501 fallback still asserted for
  `TestForest`); comment updated to point at the M3 boundary.

Build slot must run at least:
`sbt "wireJVM/testOnly darkforest.wire.ingest.*"`, `sbt "wireJS/testOnly darkforest.wire.ingest.*"`,
`sbt "server/testOnly darkforest.server.IngestHttpSpec darkforest.server.HttpRoutesSpec"`,
plus the unfiltered root gate before any green claim. Nothing here is verified yet.

## 7. Integration points / handoff

- **Executor A** (`tools/engine/m3-ingest.md`): model + `Validate.event` + `RunIngest` reused
  as-is; no core edits made by this task.
- **PG ingest writer** (separate): implement `IngestStore` per §5.3; consume §3/§4 JSON for
  event/node persistence; the HTTP boundary is complete without it (501 fallback until then).
- **E2E task** (separate): drive the REAL `darkforest/observers/reporter.py` against this
  server — reporter sends `Authorization: Bearer`, JSON array ≤ 100 events, expects 204;
  400/413 quarantine semantics and 401/503 retry semantics of §5.2 are the E2E observation
  points; the reporter's local `merge_replay` quarantine mirrors server 400s.
- **Browser/server gates**: unchanged (`isKnownPath`, 405 discipline, origin guard for browser
  routes; ingest has NO origin/content-type gate — Python parity).

## 8. Known limits / risks (honest)

1. **Number rendering is byte-identical JVM vs JS** (ujson 3.3.1 bytecode-verified: integral
   doubles → integer form via `visitInt32`/`Long.toString`; fractional → `DoubleToDecimalChar`
   shortest round-trip; same cross-compiled source on Scala.js). The JVM spec pins exact
   strings; the JS pin is the `wireJS` spec run in the build slot.
2. **Chunked path is synthesized** (`BodyPublishers.ofInputStream` frames WITHOUT
   Content-Length): exactly 1 MiB ⇒ 204 and 1 MiB + 1 ⇒ 413 are tested through the genuine
   no-CL stream gate. Still code-reviewed only: **duplicate Content-Length** (⇒ 400; the
   multiplicity check mirrors the tested duplicate-Authorization gate) and **declared ≠
   delivered length** (⇒ 400; the JDK test client cannot lie about a fixed body's Content-Length
   — a raw-socket E2E case can close this later).
3. **413-with-large-body — DRAIN DECISION (M3-D-R2)**: the verdict (`413`, no storage) is
   immediate, but closing mid-upload RSTs the sender and the producer LOSES the verdict it
   needs to quarantine — the real producer must reliably see 413. Therefore a PLAUSIBLE small
   overflow (declared ≤ 1 MiB + 64 KiB) is drained first: `take(declared)` + `compile.drain`
   (bounded bytes — never accumulated, never parsed) with a bounded 2 s time budget; a stalled
   sender gets the same 413. Implausible declared sizes are NEVER trusted (immediate 413 +
   close): a hostile multi-GiB declared body still sees a connection reset after the 413 —
   acceptable, bounded, documented. The auth path is UNCHANGED (bounded 1 MiB drain, then
   close). Known residual limits: (a) a sender that stalls beyond 2 s mid-overflow gets 413 +
   close (possible RST — not a legitimate producer); (b) the chunked no-CL path reads up to
   1 MiB + 1 to detect the bound (bounded by construction; the over-limit test body completes
   before the close, so no RST); (c) an M3-D-R1 test-side five-attempt retry that masked the
   artifact was REMOVED — the single-shot test now exercises the real product behaviour.
4. **`decodeBatch` enforces 1..500 itself**; `RunIngest` re-checks (defense in depth) — a
   future change to either bound must update both plus this spec.
5. **Encode-side throws**: `encodeEvent`/`encodeNode`/`encodeBatch` throw
   `IllegalArgumentException` (content-free) for model numbers the wire cannot represent
   (non-finite; whole beyond ±2^53-1). Decode rejects the same values — the guard exists so
   encode never emits un-decodable JSON. One documented edge: `timeout_ms = 2^53−1` (the ONLY
   Long inside the validated range whose Double rounding reaches 2^53) throws on encode; the
   rounded integer-form is also rejected by decode — there is no silent path either way.
6. Static-only slot: **nothing compiled or run**; the build slot owns verification.
