# DarkForest M3 contract — Plant wire + typed control + browser flow (FROZEN signatures)

**Owner: executor G (M3 wire/screen/browser). Status: PUBLISHED — the H server and the
e2e `plant` case build against this document.** `browser/contract.md` (M1, frozen) and
`browser/m2-contract.md` (M2, AMENDED) still govern their frames; M3 is strictly ADDITIVE:
separate ADTs, `m3.`-prefixed types, routed by `darkforest.wire.M3Codec.routesToM3` BEFORE
any M1/M2 decode. No M1/M2 frame, bound or fixture changes except the two pinned
corrections in §7 (node-id exception shapes; UTF-8 ACK bytes).

Store/algebra contract: `tools/engine/m3-creation.md` (B, PUBLISHED). The server maps
`darkforest.core.CreationStore` (`plant`, `status`) onto the `m3.*` family; this document
fixes the WIRE shape only.

---

## 1. Transport, negotiation and the ONE socket

- One WebSocket per tab, unchanged: `wss://<origin>/dark-forest/stream`. `ProtocolClient`
  stays the single socket owner; **no new sockets** for M3.
- **Capability negotiation (M1 `hello`, v=1):** the DarkForest browser client sends
  clientId with prefix **`m2:m3:`** (e.g. `m2:m3:client-<rand>`). It still starts with
  `m2:`, so the M2 capability rules are unchanged.
- Server reply order for a negotiated `m2:m3:` client (per connection):
  1. `welcome` — **UNCHANGED** (`layoutVersion` stays `workspace-v1`; no new fields);
  2. `m2.supported` — unchanged M2 rule (M2 store + watcher);
  3. **`m3.choices`** — sent **ONLY** for clients whose `hello` clientId starts with
     `m2:m3:` **AND** whose injected store implements `CreationStore`. Exactly ONE
     `m3.choices` per connection, immediately after the preceding frames. Content: the
     actor's authorized `(workspace, profile)` pairs from the store, sorted
     `(workspace, profile)` ASCENDING — synthetic baseline: `ana`/`ben` →
     `[oak/gardener, oak/scout]` (gardener BEFORE scout); `rae` → `[]`.
- **Negative rules (mandatory):** a raw `m2:` client (no `m3:` segment) and any M1 client
  NEVER receive any `m3.*` frame. A client that sends `m2:m3:` but whose store has no
  CreationStore simply never receives `m3.choices` — the client keeps the plant control
  hidden (bounded, never waits forever).
- Client routing: a frame belongs to the M3 family exactly when its TOP-LEVEL `type`
  starts with `m3.` (string/escape-aware scan, same discipline as `M2Codec.routesToM2`;
  an `m3.` substring inside any payload never misroutes). The M1/M2 codecs reject unknown
  types by design — route by prefix, never by trial decode.
- All M3 frames carry `v` (= `Protocol.Version` = **1**) and the `m3.`-prefixed `type`.
- M3 frames pass the same per-connection rate bucket as every other frame (no bypass).

## 2. Frozen ADTs (`darkforest.wire`, JVM+JS cross-built)

`wire/src/main/scala/darkforest/wire/M3Protocol.scala` + `M3Codec.scala`. Decode never
throws: every failure is a `WireError`. Closed key sets, duplicate keys rejected, no
supplied `actor`/`uuid` anywhere (the SERVER mints the reservation UUID and reads its
clock — a client-supplied `actor` or `uuid` key is an `UnexpectedKey` refusal).

**Strict preflight (M3-G-R1):** every M3 frame is parsed by
`darkforest.wire.ingest.StrictJson` BEFORE any ujson value exists. The pinned ujson
parser silently keeps the last of duplicate keys, cannot tell the integer literal `1`
from `1.0`, and accepts lone/unpaired surrogates, embedded NUL, raw control characters,
malformed number grammar and unbounded nesting. StrictJson refuses all of these —
duplicate object keys at ANY depth (an escaped alias key such as `"prof\u0069le"` decodes
to `profile` and is caught), surrogates/NUL/raw control chars, malformed numbers, nesting
deeper than `StrictJson.MaxDepth` (32) and trailing content — then the well-formed AST is
converted to ujson for the shared field decoders. The top-level `v` MUST be the integer
literal `1` (a `JFloat` such as `1.0`, any other value, or a missing key is refused).
StrictJson's visibility is `private[wire]` (the one NARROW grant); M1/M2 decoding is
untouched (they keep their existing `WireCodec` path).

```scala
enum M3ClientFrame:
  case Plant(commandId: String, workspace: String, profile: String)  // "m3.plant"
  case Status(commandId: String)                                     // "m3.status"

final case class M3Choice(workspace: String, profile: String)

enum M3ServerFrame:
  case Choices(choices: List[M3Choice])                                        // "m3.choices"
  case Result(commandId: String, phase: M3Phase, canvasId: String,
              workspace: String, profile: String,
              reason: Option[String], replayed: Boolean)                      // "m3.result"
  case Rejected(commandId: String, code: M3RejectionCode)                     // "m3.rejected"

enum M3Phase:            // wire keys pending/confirmed/failed/uncertain
  case Pending, Confirmed, Failed, Uncertain

enum M3RejectionCode:    // wire keys unavailable/commandIdReuse
  case Unavailable, CommandIdReuse
```

`M3Codec` exposes exactly: `routesToM3(text)`, `decodeClient`, `encodeClient`,
`decodeServer`, `encodeServer`. `M3Protocol.Limits`: `MaxCommandId = 128`,
`MaxWorkspace = 64`, `MaxProfile = 32`, `MaxReason = 200`, `MaxChoices = 16`.

## 3. Wire shapes (JSON examples; every key CLOSED — unknown/duplicate keys refused)

### Client → server

`m3.plant` — request one creation. NO `actor`, NO `uuid` (server-supplied; a client
field with either name is refused):

```json
{"v":1,"type":"m3.plant","commandId":"cmd-7-3f2b…","workspace":"oak","profile":"gardener"}
```

- `commandId`: non-empty string ≤ 128, no control characters (same vocabulary as M1
  `command`). Globally unique per `(forest, actor)` across ALL command families (claims,
  creations, refusals share the receipt key space — store contract §3).
- `workspace`: identifier `[A-Za-z0-9._:-]{1,64}`.
- `profile`: non-empty string ≤ 32, no control characters.

`m3.status` — lookup of the requester's own command (also the RECONNECT lookup; a
mutation is NEVER blindly retried):

```json
{"v":1,"type":"m3.status","commandId":"cmd-7-3f2b…"}
```

### Server → client

`m3.choices` — authorized pairs, ONE per connection (§1):

```json
{"v":1,"type":"m3.choices",
 "choices":[{"workspace":"oak","profile":"gardener"},{"workspace":"oak","profile":"scout"}]}
```

- Array ≤ 16 entries; each entry's keys are exactly `workspace`/`profile` with the §2
  bounds. `[]` = no authorized choices (rae). The server sorts; the client uses the
  server order as-is (never re-sorts, never extends).

`m3.result` — the answer to a `m3.plant` AND to a `m3.status`; carries the SAME
`commandId` the client sent. Every phase carries the canonical id:

```json
{"v":1,"type":"m3.result","commandId":"cmd-7-3f2b…","phase":"pending",
 "canvasId":"canvas:6f9c1b2e-3a4d-4e5f-8a7b-9c0d1e2f3a4b",
 "workspace":"oak","profile":"gardener","reason":null,"replayed":false}
```

- `phase` closed: `pending` | `confirmed` | `failed` | `uncertain` (store keys).
- `canvasId`: REQUIRED in every phase; exactly `canvas:` + a canonical lowercase UUID
  (36 chars, 8-4-4-4-12 hex) — `Creation.canonicalId`; decode refuses any other shape.
  Never a second id: reconciliation is by this UUID only (store contract §2.6).
- `workspace`/`profile`: echo of the reserved input (§2 bounds).
- `reason`: `null` or a non-empty string ≤ 200, no control characters (the KEY is always
  present; only the value may be null). Bounded, audited reasons only (e.g.
  `accessRevoked`); never payload text, never an owner identity.
- `replayed`: boolean, REQUIRED — `true` when the outcome came from a replayed receipt
  (identical input under the same command id; store contract §2.1/§2.3).

`m3.rejected` — the no-disclosure refusal. Closed set: exactly `commandId` + `code`.
NO workspace, profile, uuid, reason or any other field (no data leakage):

```json
{"v":1,"type":"m3.rejected","commandId":"cmd-7-3f2b…","code":"unavailable"}
```

- `code` closed: `unavailable` (authorization refusal / access lost / replay after
  revocation — indistinguishable to the client) | `commandIdReuse` (the command id was
  used with different input or by another command family; store contract §3).

## 4. Browser flow semantics (client, mandatory)

State machine per tab. ALL pure transitions live in
`wire/src/main/scala/darkforest/wire/m3/M3Session.scala` (cross-built, transition-guard
tested on JVM + JS — `M3SessionSpec.scala`); `browser/src/main/scala/darkforest/browser/M3Plant.scala`
is the thin socket/timer driver over it (the M2Projection/M2Stream split): it owns the
socket, the ONE bounded poll timer and render publishing, and never sends while the
session is closed:

1. **One pending per tab (bounded).** Submit is disabled unless: choices non-empty, a
   valid `(workspace, profile)` selection is active, and no plant command is pending.
   A second submission can never start while one is in flight.
2. **Submit:** the client mints a unique `commandId` (never reused, never replayed),
   sends `m3.plant`, enters `pending`, and the author immediately sees the pending row
   (canonical `canvas:<uuid>` from the first `m3.result`).
3. **Bounded polling while pending ONLY:** `m3.status` for the pending command at a
   fixed 2000 ms cadence. The timer runs ONLY while a plant command is pending and is
   cleared on settle, rejection, purge, disconnect-by-user and dispose. No polling when
   idle; no polling for settled commands.
4. **Outcome application:** an `m3.result`/`m3.rejected` is applied AT MOST ONCE per
   command id — a delayed duplicate for an already-settled (or foreign) command is
   ignored without state change (same discipline as M1 receipts). `pending` results keep
   the command pending; terminal phases (`confirmed`/`failed`/`uncertain`) settle it.
5. **Reconnect:** on reconnect the client looks the outstanding plant command up with
   `m3.status` — a mutation is NEVER resent (`m3.plant` is sent exactly once per
   logical creation, ever). A lookup that answers `unavailable` (access lost) settles
   the pending row as unavailable — no retry.
6. **Access loss purge:** an `m2.reset` `accessRevoked` (or any purge path) clears the
   plant state entirely — pending command, canonical id, reason, selection AND the
   displayed plant notice (M3-G-R4: coherent with `sessionLost` — the M2 purge path then
   overwrites with its "revoked" notice and the M1-path `Reset` leaves the status area
   empty; a stale "Plant confirmed" announcement never survives a folded, revoked form).
   Nothing replants automatically. The control reappears only when a fresh `m3.choices`
   re-authorizes it.
7. **failed / uncertain:** terminal, shown with the bounded `reason` and an explicit
   review notice ("keep it uncertain for explicit review"). NO automatic retry, NO
   second UUID, no claimability (store contract: failed/uncertain never produce a
   conversation row).
8. **ID exposure:** the pending canonical id is author-only (server-enforced; the
   client shows it only for its OWN command ids). A confirmed creation becomes public
   through the ordinary confirmed projection (window/journal) — the plant panel adds
   no public visibility of its own.
9. **HMR / restart:** the outstanding plant command id and the last draft selection
   persist in the versioned UI state (`UiState`, additive optional fields — old shapes
   still load). The pending command is persisted BOUND to the actor that submitted it
   (`plantActor`); a remount restores the pending row and its lookup path (step 5); a
   server restart settles the same way (lookup answers from durable receipts). Stale
   saved state for an unknown command id settles as `unavailable` and never replants.

**Session lifecycle (M3-G-R1).** A `welcome` RE-BINDS the session actor:
  - a pending command bound to a DIFFERENT actor — or to an UNKNOWN actor (legacy saved
    state without `plantActor`) — is PURGED (no prior command id leaks across a re-auth);
    only an EXACT actor match resumes;
  - stale choices and sensitive outcomes (canonical id, reason) NEVER survive a session:
    every `sessionLost` (socket loss / refusal / reconnecting) and every `welcome` clears
    the display (INCLUDING the canonical id), the choices and the negotiation flags;
  - `sessionLost` STOPS polling (the derived `polling` flag), FOLDS the form and clears
    the plant notice; ONLY the pending command + drafts bound to the ORIGINAL actor
    survive until the next welcome re-binds (or purges) them;
  - the immediate status lookup fires EXACTLY ONCE per session, from the FIRST fresh
    `m3.choices` (the server's proof of M3 support — a server without a CreationStore
    never receives an `m3.*` frame); `welcome` + `choices` can never double it, and a
    `m3.choices` is only accepted once the actor is known;
  - the driver NEVER sends an M3 frame on a closed / non-OPEN socket (outbound frames and
    the poll tick are both gated on the open session).
10. **Drafts/focus:** the form is a real Laminar control built by the exhaustive
    `ToolbarControl.Plant` translation — no hardcoded HTML. Choices arrive once per
    connection; option controls are cached per choices-set so patches never re-create
    them, never take focus and never drop the user's selection draft. Scroll, camera,
    folds and the M2 viewport are untouched by plant state.

## 5. Typed control + DOM selectors (additive; M1 §7 / M2 §10 tables frozen)

The plant form is the translation of the typed `ToolbarControl.Plant` control
(`darkforest.screen`). The `workspace-v1` layout does NOT declare it (M1 frozen
contract: honest M1 slice), so the form is hosted on the additive M3 strip next to the
M2 camera controls — the SAME exhaustive `toolbarControl(ToolbarControl.Plant)`
translation renders it wherever a layout declares Plant. Hidden (`hidden` attribute)
until authorized: no `m3.choices`, or `[]` (rae), or after a purge.

**Defect note (M3-G-R3; style-only fix — e2e rerun PENDING, no verification claimed
here):** the independent e2e (21:55:37Z, 21/22) caught that an unauthorized actor
(rae, `[]` choices) still SAW the empty Plant UI: the `hidden` attribute was set
(`hiddenAttr:true`) yet the box rendered (155×86, display flex). Cause: the UA
`[hidden] { display:none }` is origin-subordinate to author styles, so `.control.plant
{ display:flex }` / `.plant .plant-options { display:flex }` overrode it (the `[hidden]`
CSS fallback had been removed in R1). Resolution in `browser/web/style.css` (additive;
M1/M2 rules, M1/M2 hidden-fold elements and the authorized layout untouched): a strong
SCOPED override — the plant control itself and every hidden descendant (incl.
`.plant-options`) get `display:none !important` while `[hidden]` is present, which also
keeps winning at future responsive breakpoints. The semantics of this section are
UNCHANGED: hidden until authorized, reappearing on a fresh `m3.choices`.

| Selector | Meaning |
|---|---|
| `[data-region="plant"]` | the plant form container (the typed `ToolbarControl.Plant` translation) |
| `[data-m3-workspace]` | container attribute: the currently selected workspace (empty when none) |
| `[data-m3-profile]` | container attribute: the currently selected profile (empty when none) |
| `[data-m3-workspace-option="<ws>"]` | workspace option control (button, `aria-pressed`); values are the server's authorized workspaces ONLY |
| `[data-m3-profile-option="<profile>"]` | profile option control for the selected workspace |
| `[data-action="plant-submit"]` | submit button; `disabled` until allowed (§4.1) |
| `[data-m3-state]` | panel state: `idle` \| `pending` \| `confirmed` \| `failed` \| `uncertain` \| `rejected` |
| `[data-m3-conversation-id]` | canonical `canvas:<uuid>` text (empty until the first result for the current command) |
| `[data-m3-reason]` | bounded reason text (terminal failed/uncertain only; empty otherwise) |
| `[data-m3-replayed]` | `"true"`/`"false"` — the last settled result's replay flag |
| `[data-m3-poll]` | `"true"` while the bounded status-poll timer is active (pending only) |
| `[data-notice="plant"]` | plant announcement in the status area (role=status): submitted / confirmed / failed / uncertain / rejected / restored |

Accessibility: option controls are real buttons (`aria-pressed`, focus-visible); the
status panel is `role="status"`; the submit button carries an accessible label. No
canvas involvement — the plant flow never touches the WebGL surface.

## 6. Bounds table (strict decode, both sides)

| quantity | bound |
|---|---|
| `commandId` | 1 … 128, no control chars |
| `workspace` | identifier `[A-Za-z0-9._:-]{1,64}` |
| `profile` | 1 … 32, no control chars |
| `reason` | null or 1 … 200, no control chars |
| `choices` entries | ≤ 16 |
| `canvasId` | `canvas:` + canonical lowercase UUID (36-char 8-4-4-4-12), exact |
| pending plants per tab | exactly ≤ 1 |
| status-poll cadence | 2000 ms, pending only |
| inbound message size | M1 cap (64 KiB client / 1 MiB inbound), unchanged |

## 7. Pinned M1/M2 corrections carried by this slot (additive, no weakening)

1. **Node-id exception shapes (M2 peer):** `darkforest.wire.Validate.nodeId` keeps the
   GENERAL bound exactly (`[A-Za-z0-9._:-]{1,180}` total — `"x"*181` stays refused) and
   ADDS the exceptional valid shapes Python producers emit: ids whose prefix is exactly
   `session:`, `agent:` or `canvas:` accept an identifier suffix of up to 180 MORE
   characters (suffix charset unchanged; empty suffix refused; any OTHER prefix —
   `run:`, `conv:` — keeps the general bound). No general relaxation.
2. **ACK bytes are ACTUAL UTF-8 bytes:** `ProtocolClient` measures consumed M2 frames
   with the real UTF-8 byte length (never `text.length`) — non-ASCII history payloads
   (`m2.historyPage` rows with multi-byte text) now credit exactly the bytes the server
   ledger charged. Pure-logic wire tests are unchanged; the correction is the socket
   accounting only.

## 8. Server integration notes (H)

- `m3.plant` → `CreationStore.plant(Plant(forest, actor, commandId, ws, profile),
  serverUuid, now)`: view present → `m3.result` (phase from the view, `replayed` from
  the outcome); `view = None` → `m3.rejected {unavailable}`; `CommandIdReuse` →
  `m3.rejected {commandIdReuse}`. The server mints the canonical UUID
  (`Creation.canonicalId` input) — the client never supplies it.
- `m3.status` → `CreationStore.status(actor, forest, commandId)`: view → `m3.result`;
  `None` (never leaks) → `m3.rejected {unavailable}`.
- `m3.choices` → `CreationStore.plantChoices(actor, forest)` (already deterministic
  ascending order). Sent once per connection to `m2:m3:`-negotiated clients only.
- Rate limit, origin guard, session auth and the command-key discipline are unchanged
  M1/M2 infrastructure; M3 adds no new channel.

## 9. Module boundaries

- `wire/src/main/scala/darkforest/wire/`: `M3Protocol.scala` (ADTs + limits),
  `M3Codec.scala` (StrictJson preflight + strict codec + `routesToM3`),
  `m3/M3Session.scala` (PURE session state machine: choices, one-pending, bounded
  settled-id guard, session lifecycle, single lookup); `Protocol.scala` `Validate.nodeId`
  exception shapes (§7.1); `ingest/StrictJson.scala` visibility `private[wire]` (the one
  NARROW grant — its parser/grammar is unchanged). M1 `Protocol.scala`/`WireCodec.scala`
  frames and the whole M2 family untouched. Tests: `wire/src/test/.../M3CodecSpec.scala`,
  `NodeIdExceptionSpec.scala`, `m3/M3SessionSpec.scala` — shared tree, wireJVM + wireJS.
- `core/src/main/scala/screen/`: `ScreenExtensions.scala` (NEW — the NAMED typed
  extension `M3PlantToolbar = Toolbar(List(ToolbarControl.Plant))` + closed
  `toolbarExtension(layoutName)`); the base `ToolbarControl` DSL and `workspace-v1`
  itself are UNCHANGED (honest M1 slice — no M1 fixture changes).
- `browser/src/main/scala/darkforest/browser/`: `M3Plant.scala` (THIN socket/timer driver
  over `M3Session`: send gate, ONE bounded poll timer, publish-after-timer-sync,
  session-loss/purge/dispose), additive `ProtocolClient` (m3 routing + UTF-8 ACK bytes +
  `sendM3`), `ForestApp` (typed plant control on the ADDITIVE M3 strip + panel),
  `UiState` (additive plant fields incl. `plantActor`), `Main` (clientId `m2:m3:`).
- `browser/web/style.css`: plant form + `.m3-controls` strip styling only; M3-G-R3
  adds the scoped `[hidden]` `display:none !important` override (plant control + all
  hidden descendants; see the §5 defect note — M1/M2 CSS untouched).
