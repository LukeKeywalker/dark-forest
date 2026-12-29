# M9 native backend lane — interface contracts and cross-lane requirements
# (second pass; execution-gap semantics)

## C1. Identity contract (unchanged, tightened)

- Authoritative actor = individual `actor_id` from a server-verified JWT
  subject via injected `SubjectDirectory`.
- NEVER identity: session API key, internal credential, anonymous access,
  any caller header/query/body field.
- **Mixed presentation fails closed**: bearer JWT + `X-Session-API-Key`
  together ⇒ `MixedCredentials` ⇒ deny `deny.mixed_credentials`. Never
  adjudicated.
- **Duplicated pin headers fail closed**: repeated `X-DF-Claim-Rev` or
  `X-DF-Command-Id` ⇒ malformed ⇒ deny. Never pick one arbitrarily.
- Binding `generation` must be unchanged acceptance→effect, else
  `DENY_SESSION_ROTATED`.

## C2. Authority + canonical id contract

- Conversation ids are CANONICAL: `canvas:<uuid hex>`
  (`canonical_conversation_id`, strict UUID parse; non-UUID ⇒ deny).
- Same DF rows as the Scala lane (`conversations.owner_id`/`claim_rev`,
  `membership_grants`); owner required at current revision; pin must hold
  at acceptance AND final effect; hidden denies all; archived readable.
- Reads preserved (Read grant; READ_ONLY affordance; no owner/authorizer
  requirement).
- Injected `DFGuardBackend` mirrors the reference integration's
  `GuardStore`/`GuardTransaction` DB-API surface; optional `hold(execution)`
  capability holds the authority lock through a SYNCHRONOUS effect.

## C3. Execution-context contract (second pass — replaces owner-as-caller)

- Admission binds `DFExecution(subject, actor_id, generation, expires_at,
  conversation_id=canvas:<uuid>, operation, pinned_rev, command_id,
  admitted_at)` into the request context (yield-dependency; reset after).
- Effect gates (`require_execution`, `sdk_user_message_gate`,
  `revalidate(conversation_id, execution)`) require the bound execution:
  canonical id match, follow-on operation from the EXPLICIT `_EFFECT_OPS`
  map, unexpired token, live binding generation, current owner == execution
  actor, current rev == pinned rev.
- **A delayed/queued/retried/internal action WITHOUT the original context
  is refused** (`DENY_MISSING_EXECUTION`). The owner is NEVER fed from the
  DB as the caller; no service key/shared actor on any path.
- Authority lock through synchronous effect: SDK `_append_user_message`
  holds via backend `hold` when supported; otherwise the path is explicitly
  refused (`DENY_EFFECT_UNGUARDED`). Async control effects: admission +
  locked recheck, residual race DISCLOSED (README §"NOT guarded" 1).

## C4. Canvas operation authorizer

Trusted injected callback required IN ADDITION for protected mutations.
Absent/failing/ambiguous ⇒ `DENY_CANVAS_OPERATION`. Unchanged.

## C5. Vocabulary — RESOLVED

`control.run` (OperationKind.RUN) is ALLOWED per coordinator ruling. The
additive member stays documented in `df_ownership.OperationKind`; reference/
Scala vocabularies may sync at their convenience (no behavioral dependency
on the sync).

## C6. Required operator actions (precise blockers)

1. **Per-individual identity binding**: no sanctioned JWT-subject →
   `actor_id` directory exists. Checked (static reads): `scripts/`,
   `agent-dashboard/`, `requirements/`, genuine `auth.py`/`jwt_auth.py`/
   `auth_router.py`/`dependencies.py`. Until injected, protected paths deny
   `DENY_UNKNOWN_BINDING`/`DENY_AUTHORITY_UNAVAILABLE` by design.
2. **Trusted Canvas operation authorizer**: same status.
3. **canvas:<uuid> → DF conversation mapping**: no mapping table in either
   codebase; `DFGuardBackend.lock_conversation` must own it (K1 ruling).
4. **Backend `hold` capability**: required for strict effect atomicity;
   without it, SDK-append strict mode refuses (DENY_EFFECT_UNGUARDED) and
   async controls carry the disclosed race window.
5. **Source ownership for install**: genuine source is only the
   RECORD-verified installed copy; nothing was edited there; edit-block
   artifacts apply manually after review.
6. **Durable receipt/fence sink**: K1-blocked; fence process-local.

## C7. Out-of-lane confirmations

- Create/start_conversation root route NOT patched (M9 create contract
  owned outside this lane).
- Originals untouched; existing artifacts kept; redundant-copy relocation
  is the coordinator's.
- No assertions of real integration; nothing executed, installed, deployed.
