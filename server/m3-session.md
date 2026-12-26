# DarkForest M3 — server WS session integration (executor H)

> **Status: M3-H-R6 — STATIC COMPLETE, FROZEN (no build/standalone execution/syntax/tests;
> separate build grant required). R1+R2 verified GREEN in the R2 build slot (8 suites, 225
> tests, 0 failures); R5 fixed the R4 test defects (head(forestId), findFirstIn) + handed off
> K's compile errors; R6 corrects the confirmed post-probe revocation race (§11).**
> Owner paths (this slot ONLY): `server/src/main/scala/darkforest/server/WsSession.scala`
> (edited), NEW `server/src/main/scala/darkforest/server/M3Session.scala`,
> NEW `server/src/test/scala/darkforest/server/M3TestForest.scala`,
> NEW `server/src/test/scala/darkforest/server/M3TestSupport.scala`,
> NEW `server/src/test/scala/darkforest/server/M3WsSessionSpec.scala`, this file.
> ONE narrow addition outside the owned set, documented in §5: the
> `dropQueued(M3Session.QueuedTag)` line inside `M2Session.accessRevokedPurge` (R1 upgrades
> its routing semantics inside `WsSession` + its comment; M2 logic stays byte-unchanged).
> Wire contract: `browser/m3-contract.md` (G, FROZEN — signatures untouched).
> Store contract: `tools/engine/m3-creation.md` (B). Worker contract: `server/m3-outbox.md`
> (D — worker tests are D's scope; NOT duplicated here). Ingest boundary: `server/m3-ingest.md`
> (C — untouched). Builds against the ACTUAL `darkforest.wire.M3Codec`/`M3Protocol`, the ACTUAL
> `darkforest.core.CreationStore` signatures, and the REAL `darkforest.memory.MemoryStore`.

---

## 1. Scope and wiring map

`m3.plant` / `m3.status` / `m3.choices` are wired onto the **progressive stack + CreationStore
ONLY**, over the ONE existing socket (`/dark-forest/stream`). No new socket, no M1/M2 frame,
bound or ordering change.

| Concern | Implementation |
|---|---|
| hello prefix | `WsSession.sendHello`: `m3Requested = clientId.startsWith("m2:m3:")` — the `m2:m3:` prefix ALSO starts with `m2:`, so the progressive branch owns it. Raw `m2:` and M1 clients never construct an M3Session. |
| capability gate | `m2:m3:` + `deps.store` matches `darkforest.core.CreationStore` ⇒ an `M3Session` rides the SAME once-only, `!closed`-gated registration transition as `M2Session`; otherwise `None` (no `m3.choices`, ever — the browser keeps the plant control hidden, bounded). |
| frame order | `welcome` (UNCHANGED) → `m2.supported` (UNCHANGED) → exactly ONE `m3.choices` (only for a REGISTERED negotiated session: `m2.startPoller *> m3.traverse_(_.emitChoices)`; the emission is GATED — §4). |
| routing | `WsSession.processText`: `M3Codec.routesToM3(text)` is checked **BEFORE** `M2Codec.routesToM2` and the M1 baseline decoder. Strict M3 preflight (StrictJson) runs before any ujson value exists. |
| unnegotiated/spoofed | `processM3Text`: decode failure ⇒ `badRequestM3` refuse + close 1002; `!helloed` or `st.m3.isEmpty` (raw `m2:`, M1, or `m2:m3:` without a CreationStore) ⇒ protocol-violation refuse + close — the frame NEVER reaches the store. No auth bypass in any branch. Missing-session upgrades are refused `Unauthenticated` at the server boundary (tested, §7). |
| negotiation state | Explicit `M3Negotiation` enum (`NotNegotiated` / `ChoicesSent`) inside `M3Session`; the once-only `m3.choices` transition is atomic on that Ref. |
| rate/size/queues | M3 frames pass the SAME per-connection `TokenBucket` (60 burst/20 per s — tested to the SPECIFIC cut, §7), the SAME 64 KiB client bound, and the SAME depth-bounded `OutboundBuffer` (tagged — §4). No new channel, no bypass. |

## 2. Store mapping (NO server-side effect/grant assumptions)

`M3Session` maps the frozen wire onto `darkforest.core.CreationStore` and NOTHING else —
authorization, replay, refusal receipts and the shared `(forest, actor, commandId)` key space
are ALL the store's job:

- `m3.plant` → `CreationStore.plant(Plant(sessionForest, sessionActor, CommandId(frameCmd),
  WorkspaceId(frameWs), frameProfile), java.util.UUID.randomUUID().toString,
  System.currentTimeMillis())` — the ACTUAL 3-arg signature. The server mints the reservation
  UUID and reads its own clock; a client-supplied `actor`/`uuid` key is an `M3Codec` strict
  refusal by construction (and a negative test pins it).
- Outcome mapping (browser/m3-contract.md §8): `view = Some` ⇒ `m3.result` (phase from the
  view, `replayed` from the outcome, canonical `canvas:<uuid>` from `view.conversationId`);
  `view = None` ⇒ `m3.rejected {unavailable}`; `CommandIdReuse` ⇒
  `m3.rejected {commandIdReuse}`; any OTHER store exception ⇒ logged (exception CLASS only)
  + internal-error close (never a phase/uuid/reason invention).
- `m3.status` → `CreationStore.status(sessionActor, sessionForest, CommandId(frameCmd))`.
  **R1 shape fix**: `withLiveStore` wraps the store's `Option[CreationView]`, so the attempt
  result nests — `Right(Some(Some(view)))` = a view ⇒ `m3.result`; `Right(Some(None))`
  (unknown/foreign/lost access — indistinguishable) ⇒ `m3.rejected {unavailable}`;
  `Right(None)` (session died after the permit) ⇒ **NO output**. This is also the RECONNECT
  lookup path; a mutation is never blindly retried.
- `m3.choices` → `CreationStore.plantChoices(sessionActor, sessionForest)`: re-sorted
  `(workspace, profile)` ascending defensively (the store order is already deterministic) and
  bounded to `M3Protocol.Limits.MaxChoices` (16).
- **Reason whitelist**: `view.reason` passes ONLY through the closed code set
  (`accessRevoked`, `bindingInvalid`, `unreachable`, `handshakeFailed`, `unknownWorkspace`,
  `unknownProfile`, `uuidMismatch`, `refused`, `lookupUnresolved` — `server/m3-outbox.md` §2
  + the store-side cancellation). Any other value degrades to `null` (the KEY stays present);
  arbitrary store text, owner identities or payload fragments are NEVER forwarded.

**POST-STORE ACCESS RE-READ (R1)** — a disclosure-bearing reply RE-READS current access AFTER
the blocking store call and BEFORE emission, so a revocation landing between the store's
authorization check and the reply can NEVER emit a stale result:

- `plant`: after `Some(view)`, `plantChoices(actor, forestId)` must STILL contain the view's
  `(workspace, profile)` (the Read+Plant axis plants are authorized against). Still
  authorized ⇒ the ORIGINAL reservation result is sent; access lost ⇒ closed `unavailable`
  rejection + scoped-state purge (§4).
- `status`: the store re-checks access per call (`Creation.statusAllowed` = current Read in
  the creation workspace), so the SECOND `status` read IS the re-check: `Some` ⇒ emit the
  FRESH view; `None` ⇒ access lost between the reads ⇒ closed `unavailable` + purge.
- Both re-reads run through the SAME lazy-gated `withLiveStore` path (permit + post-permit
  expiry recheck), so the re-read itself can never spend a dead session's database.

## 3. Lifecycle: lazy expiry/closed gate (M1 fix included)

**Pre-existing bug fixed (coordinator assignment).** The M1 path ran
`checkSessionExpiry *> handleCommand` — `*>` SEQUENCES, it does not short-circuit: an expired
session terminated but the claim/history effect STILL ran. The M1 `command`/`lookupReceipt`
paths and M3 now share ONE lazy gate, `WsSession.sessionLiveGate: IO[Boolean]`:

1. `closed` state first (inert if terminate already ran — terminate is once-only);
2. expiry check (cheap local clock) — an expired session terminates (Normal 1000) exactly like
   the historical path, and the gate returns `false` so the caller SKIPS the effect;
3. every store call re-checks the gate AFTER holding its `dbPermits` permit
   (`submitCommand`, `handleReceiptLookup`, `handleHistory`, `M3Session.withLiveStore`, and
   both post-store re-reads): a termination/expiry racing the permit **never spends the
   author's database** and never emits on a dead session (`Right(None) => IO.unit`).

`WsSession.withLiveSession` call shapes verified against the ACTUAL M1 signatures:
`submit` → `IO[Option[CommandOutcome]]` (`Right(None)`/`Right(Some(outcome))`),
`receipt`/`history` → nested `IO[Option[Option[_]]]` handled explicitly. M2 guards are
UNTOUCHED (M2Session keeps its own `checkSession`/`revalidateGate`); M1/M2 delivery ordering is
unchanged (the gate is a Ref read + clock read on the sequential receive pipe). Regression
coverage: `M3WsSessionSpec` expiry test — the client waits on the **ACTUAL issued expiry
instant** (`IssuedSession.expiresAt`, the very value the gate compares against — bounded busy
wait, NO arbitrary sleep constant) with a slow M2 poll/revalidation interval so the lazy gate
is the ONLY expiry checker; asserts close 1000 AND zero `submitCalls` / `plantCalls`.

## 4. Revocation/termination: no scoped M3 leak (R1 design)

`accessRevokedPurge` ADOPTS the updated scope — it does NOT terminate the connection — so a
queued-drop alone misses an IN-FLIGHT creation reply that lands after the purge, and removing
the Plant grant alone does NOT trigger M2 `lostRead`. The design has three parts:

**(a) Revoked flag + serialized purge-vs-emission (small gate, NO DB under it).** Every
disclosure-bearing M3 emission (`m3.choices`, `m3.result`) goes through `emitScoped`, which
takes a ONE-permit gate (`cats.effect.std.Semaphore[IO](1)`) and checks the per-connection
`revoked` flag before offering to the buffer. The purge hook `M3Session.onScopeRevoked` takes
the SAME gate and does `revoked.set(true) *> dropScopedQueued`. Consequence: an emission that
took the gate first is queued and then DROPPED by the purge; a later emission sees the flag and
emits NOTHING — **no stale re-add is possible**. The gate sections are pure Ref/buffer steps —
no database, no blocking call, no lock-ordering hazard.

**(b) Routing.** `M2Session.accessRevokedPurge` calls `dropQueued(M3Session.QueuedTag)` (the
narrow M2 line, §5). `WsSession.dropQueued` now ROUTES the reserved tag to `purgeM3Scoped`:
with an M3 session ⇒ `m3.onScopeRevoked` (flag + drop under the gate); without ⇒ the plain
inert tag drop. M1/M2 slot handling is byte-unchanged. The tag is unforgeable by construction
(`WireCodec.Validate.bounded` refuses control characters; the subId starts with NUL), so no
M1/M2 slot can collide with it. Termination keeps its direct `dropM3Queued` before the forced
close frame (the socket is dying; the flag is moot).

**(c) Never re-opened.** Once `revoked` is set — by the M2 purge path (Read/workspace loss) or
by a failed post-store re-read (any creation-access loss) — scoped M3 content is NEVER emitted
on that connection again. The M1/M2 surface of the SAME socket is untouched.

**Plant-grant-only loss (R1 inspection + R2 prompt hook).** M2 revalidation tracks
`lostWorkspace || lostRead` only — a Plant-only loss triggers NO M2 purge (correctly:
unrelated M2 connections/scope are unchanged). R1 made M3 self-heal at the NEXT m3 frame
(store re-authorizes every plant/status; the post-store probe fails on Plant loss). R2 adds
the PROMPT path: `M2Session.doScopeCheck`'s SUCCESS branch fires a new M3-aware hook
(`onScopeChange`, `None` on non-negotiated stacks) whenever a VERIFIED scope change moved the
workspaces/grants reference; `WsSession.m3RecheckOnScopeChange` routes it to
`M3Session.recheckAccess`, which re-reads `plantChoices` and purges (flag + queued drop) as
soon as ANY announced pair is no longer authorized — no idle window with a stale announced
choice set. The hook runs one bounded, lazy-gated, FAIL-CLOSED probe under `authGate` by
design: no `dbPermits -> authGate` lock order exists on any path, and neither `terminate` nor
the M3 purge gate takes `authGate`, so there is NO deadlock against termination (both gate
sections are pure Ref/buffer steps — no DB, no blocking).

**ACTIVE TERMINATION ON ANNOUNCED-CHOICE LOSS (M3-H-R3 — residual auth fix).** Silent
suppression alone leaves an IDLE browser displaying stale choices/outcomes/UUIDs: the user
requirement is that a revoked client PURGES (folds immediately, re-authorizes, and re-derives —
`[]` while the grant is lost). So when `recheckAccess` detects the loss of ANY announced choice
(Plant-only loss with Read still valid — the case invisible to M2's purge), it runs
`onScopeRevoked *> onM3Revoked`: scoped purge (flag + queued drop) FIRST, then the EXPLICIT
termination callback (`WsSession` passes `terminate(CloseCodes.Normal)` — negotiated M3 ONLY).
Ordering/safety: the terminate runs AFTER the purge gate is released (no semaphore cycle);
terminate is a pure Ref/close transition (hub unregister, forced close frame, M2 shutdown —
which takes NO `authGate` and NO `dbPermits`), so there is NO recursion into the M2 scope gate
and no blocking DB under either gate. The hook fires ONLY on the VERIFIED-scope SUCCESS branch:
a Read/workspace loss takes M2's `lostRead`/`lostWorkspace` purge branch instead (reset slots
and delivery UNCHANGED; the connection stays open by M2 design; the M3 flag is set through the
reserved-tag routing and the entry guard refuses subsequent m3 frames — NO additional close).
A FAILING recheck probe FAILS CLOSED the same way (purge + terminate; sanitized class
logging). A reader's empty choice set is NOT a revocation: `announced.exists(...)` over `[]`
is false — no purge, no close, NO close loop. Unrelated M2 connections are untouched
(per-connection hook). ZERO-slot edge (re-evaluated R3): the hook and the reserved-tag drop
are both slot-independent — the purge/terminate path fires with zero M2 slots (tested).
NOTE the asymmetry (deliberate): the ACTIVE terminate rides ONLY the idle detection path
(`recheckAccess`). An in-flight request that fails its post-store probe on a revoked scope is
answered with the EXPLICIT closed `unavailable` refusal (the client folds on it) and the
socket STAYS OPEN — that is the Read-revocation semantics the straddle test pins (M2 reset
delivered, fresh requests entry-guarded, no close). Closing there would change the
Read-revocation path, which is frozen.

**REVOKED-SOCKET ENTRY GUARD (R2).** Once the flag is set, a NEW `m3.plant`/`m3.status` NEVER
reaches the store: the closed `unavailable` rejection is the only answer — a plant can NEVER
reserve a mutation whose result would then be silently suppressed, NOT EVEN AFTER a grant is
restored on the same socket (the flag is once-only; a regrant never re-opens the connection).
The browser forgets the stale plant control on reconnect (fresh negotiation re-derives
choices). The access purge sets the flag even with ZERO active M2 slots (the reserved-tag
drop is top-level in `accessRevokedPurge`, slot-independent).

**FAIL-CLOSED PROBES (R2).** Every post-store authorization probe (`stillAuthorizedPlant`,
`stillAuthorizedStatus`, `recheckAccess`) treats a failing store call as access LOST (closed
`unavailable` / purge) and logs the sanitized exception CLASS only — never payload, ids or
arbitrary text.

**Purge effects**: queued scoped frames dropped (buffer), revoked flag set (in-flight/future
suppressed), post-revoke plants/statuses answered by the STORE (closed `unavailable`
rejections — the server adds no grant logic). M3 frames reserve NO M2 credit-ledger entry
(small control-class frames; the depth-bounded buffer is their bound); the M2 command reserve
and every M2 bound are untouched. Buffer-full ⇒ documented stall cut (`outboundFull`,
PolicyViolation) — unsettled creations recover via `m3.status` on reconnect, never a blind
replant.

## 5. Narrow edit outside the owned set (documented, required for explicit safety)

`server/src/main/scala/darkforest/server/M2Session.scala`, `accessRevokedPurge`, ONE line
`dropQueued(M3Session.QueuedTag) *>` (+ its comment, R1-updated to describe the routing).
Justification: revocation happens INSIDE `M2Session` with no callback into `WsSession`, and the
existing `dropQueued: SlotTag => IO[Unit]` closure is the only generation-safe hook available.
The line drops ONLY the unforgeable M3 tag (routed); slot drops, credit release, resets, gauge
decrements and the M2 ordering inside the uncancelable purge block are byte-unchanged. All R1
routing/flag/gate logic lives in `WsSession` + `M3Session`.

## 6. Verified invariants (static analysis of the ACTUAL tree — no execution yet)

- **Real store, no shadow (R1)**: the test fixture `M3TestForest` is a THIN wrapper — every
  ForestStore/ForestReadStore/CreationStore behavior delegates to the REAL
  `darkforest.memory.MemoryStore` (fully tested by F/B: `MemoryCreationSpec` etc.). The
  wrapper adds ONLY: call counters (plant/status/submit), the two-axis revoke hook (real
  `revokeGrant` Read+Plant + the harness READS axis `M2TestForest.revokeRead`), a bounded
  plant-REPLY hold seam (signal + latch) for the straddling-revoke test, and `lastPlantUuid`
  (the server-minted reservation uuid, for exact leak assertions). The server's `ForestReads`
  seam (welcome scope, revalidation, M1 snapshot) is served by a harness `M2TestForest` — the
  same role M2 specs give it; `ServerDeps(store = wrapper, reads = wrapper.reads, ...)`.
  Actual DB e2e is a separate slot.
- **M2Invalidation / journal watcher conservatively refresh create+ingest**: the REAL store's
  `confirmCreation` journals op `"create"` + advances head + wakes, inside one lock hold —
  outside `M2Invalidation.canSkip`'s safe set (activity same-rev / well-formed off-screen
  claim/release) ⇒ refresh. The early-observer settle test asserts the confirmed root arrives
  as a live patch end-to-end through the REAL store's journal.
- **UTF-8 credit accounting**: the server measures ACTUAL encoded bytes
  (`M2Session` credit reservation and `WsSession.emit` use
  `text.getBytes(StandardCharsets.UTF_8).length`); the m3-contract §7.2 correction is the
  BROWSER `ProtocolClient` ACK accounting (G's slot) — no server change needed; M3 frames
  carry no ACK ledger.
- **Frozen signatures untouched**: `M3Protocol`/`M3Codec` ADTs, limits and routing matched
  against; `WireCodec` helpers and `Validate.bounded` control-char refusal relied on for the
  tag argument; `CreationStore` trait signatures verified (incl. `statusAllowed` = current
  Read, `plantAllowed` = Read+Plant + registration + profile grants).

## 7. Test plan and evidence (AUTHORED — pending build grant; no retries/skips)

`server/src/test/scala/darkforest/server/M3WsSessionSpec.scala` — real Ember app on a loopback
random port (`M3TestSupport.withM3Server` over the real-store wrapper; the no-CreationStore
negative reuses `M2TestSupport.withM2Server` directly). Tri-family JDK WebSocket client
(family-separated queues; bounded waits everywhere; byte-accurate M2 ACKs).

| Test | Covers |
|---|---|
| negotiation order + exactly-once choices (ana `[oak/gardener, oak/scout]`, rae `[]`) | §1 order, store-sourced choices, once-only |
| raw `m2:` / M1 clients never receive `m3.*`; their `m3.*` ⇒ refuse+1002, zero store calls | negative routing, no bypass |
| `m2:m3:` without CreationStore ⇒ no choices; `m3.*` refused | capability gate |
| **missing session**: cookie-less upgrade ⇒ `Refuse(Unauthenticated)` + close, ZERO store calls | no session ⇒ no actor ⇒ no effect |
| plant pending + canonical `canvas:<uuid>`; pending unclaimable (M1 claim ⇒ Unavailable); author sees pending; foreign (ben) + reader (rae) status ⇒ `unavailable` | store mapping, author-only pending, hidden status |
| **false authorization** with POSITIVE CONTROL (ana's authorized plant succeeds): rae plant ⇒ unavailable; ana on ungranted maple ⇒ unavailable | authorization denials are closed rejections |
| identical-input replay (`replayed=true`); different input ⇒ `commandIdReuse`; ungranted workspace/profile ⇒ `unavailable`; reserved refusal replays unavailable; CLAIM-reserved command id ⇒ `commandIdReuse` (cross-family) | shared key space, replay discipline |
| manual settle (REAL store takeWork/settle): EARLY observer baseline lacks the pending id + receives the confirmed-root patch; LATE observer sees it in the window; author status ⇒ confirmed | conservative create refresh, observer early/late |
| terminal reasons: `unreachable`/`lookupUnresolved` pass; arbitrary text degrades to `null` | whitelist-only reasons |
| reconnect status lookup (durable receipt); unknown command ⇒ `unavailable` | polling/reconnect, no blind replant |
| expiry (slow M2 ticks isolate the lazy gate; wait on the ACTUAL `IssuedSession.expiresAt`): M1 command / receipt lookup / M3 plant ⇒ close 1000 + ZERO store spend | §3 lazy gate regression (M1 fix + M3) |
| **straddling revocation**: the plant REPLY is held in flight (signal + latch, NO sleeps) across a live two-axis revoke; release ⇒ M2 `accessRevoked` reset arrives, the held reply becomes a CLOSED `unavailable` rejection, the reserved `canvas:<uuid>` NEVER appears in ANY received frame, a fresh post-revoke plant is denied unavailable, and no scoped data ever arrives again | §4 (a)+(c): flag+gate serialization, zero stale UUID data, closed rejections |
| **Plant-only grant loss** (R3, ZERO M2 slots): `revokePlantOnly` (store + reads axes lose Plant, Read stays — M2 purge stays silent); OBSERVABLE close Normal(1000) within bound; NO `m3.*` frame and NO canvas id after the revocation (idle purge); `plantCalls`/`statusCalls` FLAT (no store spend on the revoke/close path); REGRAIN both axes ⇒ FRESH auth plants successfully (positive control); a fresh READER connection gets `[]` and is NEVER closed (no close loop) | §4 active termination + prompt hook + zero-slot independence |
| reserved-tag buffer mechanism: dropping the tag removes ONLY queued M3 items (M1 order preserved) | §4 (b) drop mechanism |
| malformed/spoofed frames: `actor` key, `uuid` key, duplicate keys, `v:1.0`, 129-char commandId, pre-hello ⇒ strict refuse+close, zero store calls | M3Codec strictness at the socket boundary |
| **rate bucket**: known-good control frame served FIRST, then a 120-frame burst ⇒ the SPECIFIC `rateLimited` refusal and/or a SPECIFIC `PolicyViolation` (1008) close — never "any error passes"; a send failure while the socket is open FAILS | no rate bypass |

**Evidence plan (post-grant)**: targeted `server/testOnly darkforest.server.M3WsSessionSpec`
plus the existing `WsProtocolSpec` / `M2ProtocolSpec` / `M2InvalidationSpec` regression runs
(no M1/M2 behavior change claimed without them); per-round private evidence dirs under
`target/verification/` per the established protocol; sbt pin per `project/build.properties`.
D's outbox tests and F/B store suites are NOT re-run or duplicated here.

## 8. Integration risks and open items (for the coordinator)

1. **STATIC ONLY — nothing compiled or run.** The wrapper imports `darkforest.memory.MemoryStore`
   — the server project needs F's `memory % "test->compile"` (test scope) before this compiles;
   build.sbt is F's to edit, untouched here. First-build risk: minor signature drift in
   concurrently-edited M2 files (the shared checkout moved during authoring; edits were
   re-anchored to current bytes).
2. **Shared-checkout concurrency**: `M2Session.scala` and `WsSession.scala` are edited by other
   slots; the narrow line (§5) and its comment may need re-anchoring if `accessRevokedPurge`
   is restructured before the build grant.
3. **Harness READS axis**: the wrapper's `ForestReads` seam is a harness `M2TestForest`
   (welcome scope/revalidation) — the REAL store serves every ForestStore/CreationStore
   behavior. The revoke hook keeps both axes in sync; the straddle test revokes both.
4. **Rate-bucket test timing**: the burst assumes sub-second server processing (in-memory
   store); the assertion accepts the SPECIFIC refusal OR the SPECIFIC close — no catch-all.
5. **Browser-side §7 corrections** (node-id exception shapes, UTF-8 ACK bytes) are G's slot;
   the server side was verified as already correct (§6).
6. **Build grant needed** for the whole plan above; until then this slot delivers static
   implementation + authored tests + this record. No blockers beyond that: the CreationStore
   trait, M3Codec/M3Protocol ADTs, MemoryStore and all M1/M2 helpers exist in-tree as specified.

## 9. M3 grant semantics & still-open limitations (M3-H-R3)

**Grant semantics (production-verified).** `grantsFor` reads the LIVE server grants:
`JdbcForestReads.GrantsSql` selects `DISTINCT permission` from `membership_grants` with NO
permission filter, and `GrantVocabulary.canonical` maps Read/Claim/Plant — so the M2 scope
check the prompt hook rides on DOES include Plant: Plant-only revocation is DETECTED for real
(not only on the synthetic harness axis; the harness `M2TestForest.grantsFor`/`revokePlantOnly`
mirror the same live vocabulary). `workspacesFor` filters `permission = 'Read'` — a Plant-only
loss leaves the workspace list unchanged; the GRANTS axis drives the scope change.
Per-call authorization is re-checked IN THE STORE (`Creation.plantAllowed` / `statusAllowed`
re-read current access per call — the server never trusts the pre-check):
- **plant** = current Read + Plant in the workspace AND registered workspace/profile AND a
  live profile grant; the choice pair `(workspace, profile)` is exactly the (Read+Plant) axis.
- **status** = current Read only (plant status is readable without Plant).
- **choice set** (`plantChoices`) = the (Read+Plant) axis pairs, sorted ascending, bounded.

**Loss taxonomy & response.**
- **Plant-only loss** (Read stays): M2 purge silent (unrelated M2 untouched) ⇒ the negotiated
  M3 hook detects the announced-pair loss ⇒ scoped purge + ACTIVE Normal terminate ⇒ the idle
  browser folds immediately, reconnects, re-authorizes, gets `[]` while revoked (fresh auth
  restores the full set on regrant — positive-tested).
- **Read/workspace loss**: M2's `lostRead`/`lostWorkspace` purge branch — reset slots and
  delivery UNCHANGED (M2 design: adopt the new scope, stay open); the M3 flag is set through
  the reserved-tag routing; subsequent m3 frames hit the entry guard (closed `unavailable`,
  no store spend) — NO additional close (no behavior change to the Read-revocation path).
- **In-flight request on a revoked socket**: answered with the EXPLICIT closed `unavailable`
  rejection (the client is active — it folds on the refusal); the socket stays open (M2
  Read-revocation semantics, straddle-pinned). The ACTIVE terminate applies ONLY to the idle
  detection path (`recheckAccess`), where no in-flight request exists to carry an explicit
  refusal — that is exactly the stale-UI case the reviewer flagged.
- **Reader with `[]`**: never a revocation — no close loop.

**Still-open limitations (explicit).**
1. An in-flight plant STATUS/result on a socket whose Read grant was lost via the M2 purge
   branch is SILENTLY SUPPRESSED on that connection (the flag gates scoped emission); the
   client receives the M2 Reset and the entry-guard refusal on later requests, but that one
   in-flight request gets no M3 answer — the browser reconnects to re-derive (documented, not
   fixed: closing the connection there would change the Read-revocation semantics).
2. Choice refresh requires a reconnect: a browser holding a stale choice set from BEFORE a
   Plant-only loss cannot learn the set shrank without the terminate-and-reauth path (by design
   since R3 — but a client that ignores the close keeps its stale UI until it reconnects).
3. The prompt hook rides the M2 revalidation cadence (`revalidateMs`, default 150ms) — detection
   is prompt but not instantaneous; the epoch fast-path (`currentSignal`) only accelerates it
   when a journal append also occurred.
4. Harness-only seams (counters, hold, `revokePlantOnly`, the reads-axis grant hook) exist ONLY
   in test code; production behavior rides the live store + live `grantsFor` (above).
5. The M1/M2 paths are UNTOUCHED by M3 (frozen); the only M2-session edits are the reserved-tag
   drop routing, the additive `onScopeChange` hook (default no-op), and the M1 session-expiry
   fix inside `WsSession` (lazy gate + post-permit recheck) — all documented above.

## 10. R4 integration review — reader permissions, refusal receipts, revocation robustness (STATIC)

User-directed reactivation: review the integrated behavior of (a) reader permissions, (b)
unauthorized-creation refusal receipts (I's harness scenarios `plant-reader-no-choices-denied`
and `plant-unauthorized-refusal-receipt` in `e2e/harness/plant.mjs`), and (c) the outstanding
access-revocation integration (R1–R3). Static only — no executions. Ownership: H server session
files/tests/doc only; G browser, I harness, J laws untouched.

### 10.1 Session mapping verified against the actual store + harness (no production change)

- **Reader choices**: `plantChoices` derives from (Read+Plant) memberships ∩ config — rae
  (Read only) gets `[]`; `emitChoices` announces `[]`, records `Some([])` (R3 hook: an empty
  announced set can never be a "loss" ⇒ healthy idle reader, NO close loop). Verified.
- **Reader plant**: NOT revoked ⇒ reaches the store ⇒ `plantAllowed` fails ⇒ the store reserves
  a PRIVATE refusal receipt (audit row, EMPTY conversation sentinel — no uuid minted, no
  creation row, no job, no journal/head) ⇒ `PlantOutcome.Unavailable` ⇒ session maps
  `view = None` to the CLOSED `m3.rejected {unavailable}` (exact wire keys `{v,type,commandId,
  code}` — no phase/uuid/reason/ws/profile echo). The refusal NEVER sets the revoked flag or
  purges: a denied reader stays healthy (per-command denial, not lockout). Verified.
- **Author-bound status**: `status` filters `c.actor == actor` + re-checks Read — a foreign
  command id (rae querying ana's) is `None` ⇒ `unavailable`, indistinguishable from unknown.
  Verified. NO disclosed pending data reaches a reader (status is the only view path; plant is
  refused; pending is never public/journaled).
- **Refusal replay/mismatch**: identical input under a refused id ⇒ `unavailableReplayed` ⇒
  the SAME closed `unavailable` (replayed is deliberately NOT disclosed on rejections — closed
  vocabulary); different input (ws or profile) under the same refused id ⇒ `CommandIdReuse`
  (the refusal key is checked BEFORE any authorization). A later grant NEVER silently turns a
  refusal into a plant (the refusal binds the exact input forever). Verified against
  `MemoryStore.plant` + `Plant.matches` (ws+profile equality).
- **Allocation leak**: the server mints a canonical uuid per plant ATTEMPT; the refusal path
  discards it (audit sentinel is empty; no table ever sees it). Zero creations/jobs/effects for
  a refusal; head/journal untouched. Verified (session-observable surface = audit + head; PG
  row counts are I's harness assertions over the REAL store).
- **Revocation loophole**: a revoked socket NEVER reaches the store for a new plant/status
  (entry guard — no refusal receipt is even reserved there; `plantCalls`/`statusCalls` flat,
  R2 test). A refused id replayed on a fresh socket after regrant still refuses (durable).
  Announced-choice loss ⇒ purge + ACTIVE Normal terminate (R3); failing probe ⇒ fail-closed
  purge (+ terminate on the idle path); Read revocation resets slots/delivery UNCHANGED (M2
  purge branch; the R3 hook never fires there — success-branch only). Verified.
- **Handshake ordering**: `welcome → m2.supported → m3.choices` emitted in the hello handler
  BEFORE registration completes; the receive loop is `frames.evalMap(handleFrame)` (strictly
  sequential) ⇒ NO `m3.result`/`m3.rejected` can precede `m3.choices` (I's harness enforces
  this order). Verified.

### 10.2 Robustness confirmation (R3 mechanisms, re-audited)

- Announced-Plant-loss path: `recheckAccess` flag-false branch probes `plantChoices`; any
  announced pair missing ⇒ `onScopeRevoked *> onM3Revoked` (purge THEN terminate; terminate
  runs after the gate releases; pure Ref/close; no authGate/DB/semaphore cycle; no recursion
  into the M2 scope gate). Probe failure ⇒ same fail-closed path. Reader `[]` ⇒ no action.
- In-flight probe failure: explicit closed refusal + purge, socket STAYS OPEN (M2
  Read-revocation semantics, straddle-pinned) — the deliberate asymmetry documented in §4/§9.
- Regrant after plant-only loss: hook fires, flag already true ⇒ early return ⇒ no terminate
  loop; the browser reconnects and re-derives (R3 test positive control).

### 10.3 Test additions (codifying the review; production code UNCHANGED)

- `M3WsSessionSpec` new test "R4: refusal receipts are durable + author-bound; reader denial
  leaves ZERO footprint; no revocation loophole": audit-surface refusal durability (exactly one
  `refused` row, empty sentinel, zero `planted` rows for the refused id, head unmoved, no
  canvas id on the wire), author-bound foreign-status denial, maple-refusal-after-grant
  durability, and the rae pair (refused id STILL refuses after a full regrant; a FRESH command
  plants; a reader's [] + grant arrival never close-loops her idle connection).
- Existing test (d2): different input under a REFUSED id ⇒ `commandIdReuse` (refusal key beats
  authorization).
- `M3TestForest` config: synthetic defaults PLUS an oak `gardener` PROFILE grant for rae —
  INERT for every earlier test (rae has no Plant MEMBERSHIP ⇒ choices stay `[]`, denials stay
  authorization-driven; ana/ben unchanged). It only enables the "fully-granted reader's refused
  command still refuses / fresh command plants" pair (mirrors `MemoryCreationSpec`'s cfgWithRae
  pattern).

### 10.4 Integration notes for G (browser) and I (harness) — via coordinator

- **G**: `m3.rejected` carries EXACTLY `{v,type,commandId,code}` — never echo ws/profile on
  denial (the harness no-leak regex is unforgiving: use NEUTRAL command ids). A reader's
  `m3.choices` is `[]` ⇒ hide the plant region VISUALLY (the harness asserts computed display/
  visibility/box, not just the `hidden` attribute). A refusal replay is INDISTINGUISHABLE from
  a fresh refusal (closed vocabulary — do not surface a "replayed" state on rejections).
- **I**: the session maps every store outcome faithfully; the PG row-count assertions
  (`creation_refusals`/`creations`/jobs/effects) ride the REAL store — the server adds no rows
  of its own. A revoked socket never reaches the store (entry guard) ⇒ no refusal receipt is
  reserved on a revoked connection; if a harness phase revokes BEFORE a refused plant, expect
  `unavailable` with a FLAT refusal count (by design, not a defect).
- **Store recommendations (via coordinator, NOT H action)**: none required — the refusal
  semantics (private receipt, empty sentinel, exact-input binding, cross-family key space) are
  complete and correctly scoped for the server's needs.

### 10.5 Freeze

M3-H-R4 is FROZEN: no executions, no tests, no experiments, no syntax checks until the explicit
server build grant. Ownership unchanged (H: `WsSession.scala`, `M3Session.scala`, narrow `M2Session.scala`
edits, `M2TestForest.scala` hook, `M3TestForest.scala`, `M3TestSupport.scala`, `M3WsSessionSpec.scala`,
`server/m3-session.md`). M1/M2 unrelated paths frozen; J laws disjoint; G/I untouched.

## 11. R6 — post-probe revocation on a still-open socket: once-only close on the next verified check (STATIC)

**Confirmed race.** After a post-store plant/status probe LOST access or FAILED on a
still-open connection, the closed `unavailable` rejection alone does NOT clear the choices in
the actual G UI; and setting `revoked` disabled `recheckAccess` permanently (its early return
on `true`) — so an idle browser could keep displaying stale choices/outcomes/UUIDs forever.

**Correction (smallest robust implementation).**
- **Provenance flags** (M3Session): `m2Purged` (M2 lostRead/lostWorkspace purge fired) and
  `m3PendingClose` (M3 post-probe suppression on a still-open socket). All marks run through
  the SAME purge gate: pure Ref steps — NO DB, NO authGate under the gate.
- **`onM2Purge`** (WsSession `purgeM3Scoped` routing): gate purge + `m2Purged=true` +
  `m3PendingClose=false` — **M2 purge takes precedence** (Read-revocation reset slots/delivery
  stay frozen; no M3 close on an M2-purged socket).
- **`onM3ProbeLost`** (in-flight plant probe false/failed, status re-check None/failed): gate
  purge + mark `m3PendingClose=true` — ONLY when M2 has not purged. The socket stays open
  (straddle-pinned) and the closed rejection is delivered.
- **`onScopeVerified(scopeChanged)`** (replaces the R2 `IO[Unit]` hook; `M2Session.onScopeChange`
  is now `Option[Boolean => IO[Unit]]`, fired on EVERY verified check that did NOT purge for
  lostRead/lostWorkspace — changed OR unchanged grants): M2-purged ⇒ inert; marked ⇒ terminate
  NOW (once-only, Normal — purge already ran, so a pure close transition, NO DB) — **scope
  change or not**; unmarked + changed ⇒ `recheckAccess` (existing idle detection kept);
  unmarked + UNCHANGED ⇒ inert with ZERO database work (ordinary idle readers, healthy sockets
  and non-negotiated traffic untouched).
- **recheckAccess** unchanged (its `revoked`-true early return is now a safety net; the idle
  loss path keeps `onScopeRevoked *> onM3Revoked`).

**Tests (deterministic, real sessions).**
- *R6 straddle Plant-only loss* (slow cadence `windowPollMs=3000, revalidateMs=3000`): hold a
  plant reply ⇒ `revokePlantOnly` ⇒ release ⇒ probe failure beats EVERY check cadence (~ms vs
  ≥3s — deterministic): closed rejection, socket stays OPEN, a fresh plant is entry-guarded
  WITHOUT the store (`plantCalls` flat), then the NEXT verified check terminates ONCE (1000).
- *R6 injected FAILING probe, UNCHANGED grants* (default cadence): `failPlantChoices` seam ⇒
  fail-closed rejection + mark; grants never change ⇒ the close rides the next UNCHANGED
  verified check (≤150ms interval path) — proving the close does NOT wait for a grant change;
  fresh plant entry-guarded, `plantCalls` flat.
- R3 idle plant-only test, the Read straddle test, the R4 reader/refusal test and all raw
  no-leak checks are UNCHANGED (no weakening; no retries).

**Confidence / limits.** Confidence: the marks are gate-serialized pure Ref steps; terminate is
idempotent; M2 precedence is enforced at every interleaving (purge cancels the mark; a mark
before purge is cancelled by it). Limits: (1) the close latency on the UNCHANGED path is the
M2 revalidation interval (default 150ms) — prompt, not instantaneous; (2) an in-flight request
marked for close still receives its explicit closed rejection first (by design — the rejection
is delivered, then the close); (3) a M2-purged socket that later suffers Plant-only loss stays
open by M2 semantics (frozen) — the entry guard keeps it from mutating; (4) static only —
compilation/execution pending the build grant.

**Freeze.** No build/standalone execution/syntax checks/tests until the explicit build grant.
Ownership unchanged (H: session main/test/doc files listed in §1). J owns PG/sbt laws; server/**
excluded from J. K owns `PrivateCanvasAdapterSpec` (R5 compile errors handed off; K corrected).
