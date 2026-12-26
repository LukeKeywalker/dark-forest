# N-workstream: isolated Agent Canvas ownership-enforcement REFERENCE integration

Scope IDs: `[M5-CANVAS-REF-20261224-0905]` (N1 read-only interface reference),
N2 (isolated unit-test slot), N3 (static contract fixes). Binding decision:
`[M5-CANVAS-OWNER-20261224-0901]` — Canvas-side ownership enforcement is
**REQUIRED and BLOCKED**; not waived, not optional.

**Status (N4): EXCLUSIVE offline synthetic test slot. Static N3 fixes plus
the N4 never-evict replay-fence correction are in place; the suite was run
in this slot (see §7). This is an ISOLATED REFERENCE implementation — not
"implementation-ready", not deployed, and it claims nothing about actual
Canvas behavior. Real integration remains REQUIRED/BLOCKED.**

## 1. What this package is / is NOT

- **IS:** an isolated reference guard/boundary module (stdlib Python 3.10+)
  adjudicating every direct Agent Canvas read/write/control path against the
  SAME authoritative Dark Forest claim row (`conversations.owner_id` /
  `claim_rev`, `membership_grants`, checkout migrations V1/V2). Injectable
  transaction API + PostgreSQL locking-SQL adapter (DB-API surface; NO driver
  imported; **no PostgreSQL integration executed here** — SQL shape verified
  via fake DB-API in the suite only).
- **IS NOT:** a Canvas integration. Zero imports from, zero contacts with,
  any Canvas/Agent Server runtime, installed package or service.

## 2. Honest reference-review scope disclosure (carried from N1/N2)

N1 reviewed the four authorized files of the installed Agent Server 1.69.0
package (`auth.py`, `conversation_router.py`, `event_router.py`,
`conversation_service.py`) for declarations/dispatch seams only, PLUS one
incidental grep of `api.py` (router-include wiring) and a dist-info version
listing — all disclosed at the time. **No package source code is quoted
anywhere in this package.** N2 and N3 performed NO access outside this
checkout (no metadata, no greps, no installed-server imports/review/
contacts, no service/PG/sys/logs/live access).

## 3. Genuine-source audit (determinations, unchanged)

1. The checkout contains **NO genuine Agent Canvas server source, direct
   server, UI or submodule** — only Dark Forest host clients and Scala
   adapters. References vs code: the checkout references Canvas; it does not
   contain Canvas code.
2. Genuine source exists only in the read-only deployment workspace outside
   this checkout; it was not modified.
3. **No approved per-individual Canvas identity binding exists**; no trusted
   normal-Canvas operation authorizer exists. Both are injected-and-denied
   here until a deployment supplies them (no fabricated policy).
4. **No actual Canvas UI/transport path has been executed or verified.**

## 4. Reviewed-interface seam map (references only; no package code quoted)

Pinned: Agent Server 1.69.0. (Line numbers as of the N1 review.)

| Seam | Location |
|---|---|
| `Principal` (kind/subject/expires_at) | auth.py:25 |
| `authenticate(...)` — session keys / JWT / internal | auth.py:56 |
| `primary_session_api_key` — SHARED bearer (not identity) | auth.py:97 |
| Conversation routers (prefix `/conversations`) | conversation_router.py:104–105 |
| archive / unarchive | conversation_router.py:302/317 |
| start | conversation_router.py:383 |
| unload / pause / interrupt | conversation_router.py:433/452/467 |
| delete | conversation_router.py:486 |
| run | conversation_router.py:507 |
| start/stop/resume goal | conversation_router.py:538/569/595 |
| mcp / secrets / confirmation / analyzer | conversation_router.py:620/645/668/685 |
| switch profile / LLM | conversation_router.py:707/735 |
| update_conversation | conversation_router.py:963 |
| ask_agent / condense | conversation_router.py:990/1011 |
| fork / start_child | conversation_router.py:1038/1089 |
| event read/write routers | event_router.py:67/70 |
| send_message (direct write + run trigger) | event_router.py:276 |
| run_gateway_message (transport run) | event_router.py:356 |
| respond_to_confirmation (execution control) | event_router.py:447 |
| react_to_message | event_router.py:489 |
| answer_ask_user (execution control) | event_router.py:535 |
| `ConversationService` | conversation_service.py:619 |
| `_conversation_lifecycle` (asyncio lock, NOT a DB lock) | conversation_service.py:1188 |
| pause / interrupt / resume | conversation_service.py:2044/2056/2073 |
| delete | conversation_service.py:2107 |
| update / set_archived | conversation_service.py:2200/2264 |

Findings: F1 no per-route principal wiring inside the four files; F2 only the
JWT path yields an individual subject; F3 service-side locking is per-process
asyncio, not a DB lock; F4 direct surfaces span HTTP routes, gateway/transport
runs and confirmation/ask-user controls.

## 5. N3 contract corrections (release-significant)

1. **Owner REQUIRED for protected mutations (docs §2b: normal permissions AND
   current individual owner).** There is **no valid owner at revision 0**: a
   never-claimed row denies protected writes until an ordinary explicit claim
   (K1 claim algebra) — **no retroactive claim** by this module. Previously
   released rows likewise deny without a fresh claim. Authorized READ views
   are preserved (Read grant; non-owners get READ_ONLY).
2. **Normal Canvas operation-specific authorization** via a trusted injected
   checked callback (`CanvasOperationAuthorizer`), required IN ADDITION to DF
   grants/ownership, checked at **acceptance AND final effect**. Absent or
   failing ⇒ deny (`DENY_CANVAS_OPERATION`). DF `Manage` is explicitly NOT
   equated with the Canvas permission. No real policy is fabricated; the
   test authorizer is labeled synthetic/test-only.
3. **Re-authentication after the membership-lock wait:** identity/session is
   resolved under the row lock, then resolved AGAIN immediately after the
   (potentially waiting) membership lock and before execution — same session
   id, subject, actor and generation, still unexpired; any change ⇒ deny.
4. **Strict expiry/identity validation:** `math.isfinite` enforced (NaN/+inf
   no longer pass); whitespace-only subject/session/actor bindings denied;
   malformed resolver output denied; revoked/missing bindings denied.
5. **PG adapter fail-closed:** autocommit-off is enforced AND verified
   (unverified mode ⇒ raise); failed BEGIN/timeout setup ⇒ raise; borrowed
   connection closed on ANY setup failure; nothing swallowed. Malformed row
   shapes/flags and row-id mismatch are rejected. Commit failures after the
   effect are contained by the guard as **outcome-unknown quarantine**
   (never raw-escaped, never blind-resent); rollback failures are contained
   and never mask a primary denial. No unfenced effect exists; no durable
   external receipt is claimed.
6. **Boundary state machine:** queue slots are reserved as `accepting` and
   transition to `queued` only after full validation (concurrent dispatch of
   a partially-accepted command is denied, never acts on it). In-flight
   marking is under the queue lock. **Settle + queue removal + tombstone are
   atomic under one lock** — settled records are no longer retained forever.
7. **Replay protection is explicitly PROCESS-LOCAL** (queue + tombstone
   fence): the fence **NEVER evicts** — settled AND quarantined
   (unknown-outcome) command ids both stay non-replayable for the process
   lifetime, because an evicted success would allow a double-apply replay
   (N3 silently evicted non-quarantined successes via LRU; N4 corrected).
   Capacity is bounded and **fail-closed**: the advisor reserves fence
   capacity for in-flight work at acceptance (every accepted command can
   always be tombstoned when it settles) and refuses further accepts when
   the fence is full or exhausted. **Tradeoff until a durable receipt sink
   exists:** bounded capacity trades availability (new accepts denied when
   full) for the guarantee that no command id can ever become replayable.
   Process-local fences imply **no durable receipt and no external
   delivery**; the real durable sink remains BLOCKED.
8. **Authorized views never substitute for normal Canvas permissions.**
   Read access follows Dark Forest grants (authorized views preserved;
   non-owners get READ_ONLY). Direct protected mutations require the
   injected **normal Canvas operation authorizer IN ADDITION** to DF
   grants/ownership — native Canvas authorization is an extra requirement,
   not something a view affordance can stand in for. Ambiguous authorizer
   outcomes (anything other than exactly `True`) fail closed.
9. **Participant honesty:** the participant is a fenced, cooperative,
   synchronous callback inside the locked transaction; it must not perform
   network I/O or block on external/session locks there (**no network inside
   the transaction**). Arbitrary external/uncooperative effects are never
   claimed atomic; unknown outcomes are quarantined.
10. **Truthful labeling:** this package is an isolated reference, not an
   implementation-ready integration.

## 6. Implementation (paths)

```
integrations/agent-canvas/
├── __init__.py            # package surface (loads as `agent_canvas` via bootstrap)
├── bootstrap.py           # hyphen-dir importlib loader (no symlinks, no install)
├── canvas_contract.py     # operations, codes, target, handoff, facts, authorizer, seams
├── identity.py            # server-verified resolver (strict finite expiry, whitespace/malformed deny)
├── ownership_guard.py     # ONE locked transaction; owner-required; re-auth; canvas authorizer
├── pg_store.py            # fail-closed explicit-tx PG locking SQL (bounded, close-in-finally)
├── mutation_boundary.py   # advisor + boundary; accepting->queued state machine; process-local fences
└── tests/
    ├── __init__.py
    └── test_canvas_ownership.py   # 85 synthetic cases (WRITTEN, NOT RUN until N4 slot)
```

## 7. Test slot (N4) — command and coverage

```
cd integrations/agent-canvas && env -i PATH=/usr/bin:/bin timeout 120 \
    /usr/bin/python3 -B -m unittest discover -s tests -v
```

Coverage: identity denials incl. spoof/NaN/inf/whitespace/malformed
controls; reads + read-only affordance + disclosure control; ownership/fence/
release/ABA/revocation/rotation/identity-switch/revoked-binding + blocking-
through-whole-effect concurrency proofs; **owner-required incl. never-claimed
rev0**; **Canvas authorizer absent/failing/ambiguous/final-check and
view-cannot-substitute**; **re-auth after membership wait**; queue/replay/
**full-capacity settled AND unknown replay denial (never-evict)**,
**fence exhaustion fail-closed + in-flight reservation**,
**cancel/rotation non-replayability**, aliasing/**accepting-state dispatch
denial**; lock serialization; malformed commands/rows/ambiguous/outage;
**PG fail-closed setup/commit/rollback/row-shape** via fake DB-API.

N2 evidence (`target/verification/m5-N2-20261224T081332Z/`, 0700) preserved
unchanged. N4 evidence lives in a fresh private 0700 slug
(`target/verification/m5-N4-*/`) with sanitized narrow reporting.

## 8. Blockers to REAL Canvas direct enforcement (required, not waived)

1. **No genuine Agent Canvas source in the workspace**; installed package
   read-only and untouched. Required: isolated genuine source under
   sanctioned control + approved install point into the §4 seams.
2. **No sanctioned per-individual identity binding** and **no trusted
   normal-Canvas operation authorizer**: both deny by default until a
   deployment injects them (no fabricated policy).
3. **Router auth wiring unverified** (F1): authorized review needed beyond
   the four files.
4. **No UI/transport path executed**: read-only UI, WS/transport sends and
   the gateway run path need real end-to-end verification.
5. **No PostgreSQL integration executed here**: fake-DB-API shape only; real
   PG locking must be proven in the real-infrastructure slot.
6. **Durable receipt/fence sink** remains BLOCKED (K1 owns schema); the
   process-local fences here imply nothing durable.

## 9. Skipped / uncertain (disclosed)

- Nothing in the suite was skipped or dropped; N2/N3 coverage retained and
  extended; the pre-decision expectation "never-claimed rev0 rows accept
  normal-policy writes" was explicitly CORRECTED to owner-required, and the
  N3 "settled ids evictable via LRU" expectation was CORRECTED to
  never-evict (N4).
- Uncertain by construction: real PG lock semantics, real router auth
  attachment, real Canvas UI/transport behavior, real authorizer policy —
  all blocked per §8.
