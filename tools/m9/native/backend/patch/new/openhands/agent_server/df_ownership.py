"""Dark Forest ownership enforcement for direct Agent Canvas surfaces (M9).

Provenance
----------
Patch artifact for ``openhands-agent-server==1.69.0`` (installed genuine
source, RECORD sha256-verified; see ``TRACES.md`` §1). This module is NEW;
it does not modify any existing genuine file by itself. Router wiring lives
in ``event_router.patch`` / ``conversation_router.patch``.

Contract (mirrors ``integrations/agent-canvas/canvas_contract.py`` and the
Scala M5 guard lane; identical decision codes so both lanes agree):

* The authoritative actor is an INDIVIDUAL principal, resolved ONLY from a
  server-verified JWT subject via the injected :class:`SubjectBinding`.
  A shared session API key, the process internal credential, anonymous
  access, or ANY caller-supplied header/query/body field is NEVER a user
  identity for a protected mutation (deny ``DENY_NON_INDIVIDUAL``).
* Every protected mutation and control is adjudicated against the SAME
  authoritative Dark Forest claim row (``conversations.owner_id`` /
  ``claim_rev``, ``membership_grants``) through the injected
  :class:`DFGuardBackend` — the same rows, the same revision algebra the
  Scala guard uses. Expected revision must be PINNED by the caller and must
  still match at acceptance AND at final effect; any change is
  ``DENY_STALE_REVISION``.
* Missing authority (backend, binding, row) fails closed:
  ``DENY_AUTHORITY_UNAVAILABLE``. No policy is fabricated and nothing is
  inferred from directory names, deployment shape, or request headers.
* Queued / delayed / retried / internal actions (gateway transport runs,
  goal-loop deliveries, saved-message re-runs, ACP internal re-runs) are
  RE-VALIDATED at their execution moment through :func:`revalidate` with
  the CURRENT row AND the ORIGINAL bound :class:`DFExecution` (JWT actor,
  expiry, generation, canonical ``canvas:<uuid>`` id, operation, pinned
  rev). A delayed action WITHOUT its original execution context is refused
  (DENY_MISSING_EXECUTION); the owner is NEVER fed from the database as
  the caller, and no service key or shared actor stands in for the
  individual.
* Authorized READ views are preserved: a Read grant admits reads and
  yields a READ_ONLY affordance; ownership and the Canvas operation
  authorizer are NOT required for reads and are never required to be.
* A trusted injected :class:`CanvasOperationAuthorizer` is required IN
  ADDITION for protected mutations (DF ``Manage`` is not the Canvas
  permission). Absent, failing, or ambiguous (anything but exactly True)
  => deny ``DENY_CANVAS_OPERATION``.

The backend protocol deliberately mirrors the reference integration's
``GuardStore``/``GuardTransaction`` DB-API surface (``integrations/
agent-canvas/ownership_guard.py``) so the same PostgreSQL locking adapter
can serve both the Scala lane and this native lane. No driver is imported
here; the operator injects the transaction provider.

Honest limitations (carried, not waived):
* Router wiring covers the direct HTTP mutation/control surfaces listed in
  ``README.md``; internal schedulers must call :func:`revalidate` — the
  pending wiring checklist names the exact seams.
* This module enforces; it cannot make a non-transactional in-process
  effect atomic. Atomicity comes from the injected backend transaction.
* No per-individual binding exists in this deployment yet; every path
  denies until an operator injects one (fail closed, by design).
"""

from __future__ import annotations

import contextvars
import math
from contextlib import contextmanager
from dataclasses import dataclass
from enum import Enum
from typing import Mapping, Optional, Protocol
from uuid import UUID

from openhands.sdk.errors import Unauthenticated
from fastapi import Request

# --------------------------------------------------------------------------
# Vocabulary — decision codes and operation kinds are string-identical to
# integrations/agent-canvas/canvas_contract.py so both lanes share one
# audit vocabulary.
# --------------------------------------------------------------------------


class OperationKind(Enum):
    READ_VIEW = "read.view"
    READ_HISTORY = "read.history"
    READ_MODEL_ROUTER = "read.model_router"

    SEND_MESSAGE = "write.send_message"
    INTERRUPT = "control.interrupt"
    RESUME = "control.resume"
    PAUSE = "control.pause"
    START = "control.start"
    START_GOAL = "control.start_goal"
    # ADDITIVE to the mirror vocabulary (integrations/agent-canvas/
    # canvas_contract.py): background execution start on an existing
    # conversation. Reported to the coordinator for cross-lane sync.
    RUN = "control.run"
    STOP_GOAL = "control.stop_goal"
    RESUME_GOAL = "control.resume_goal"
    RESPOND_CONFIRMATION = "control.respond_confirmation"
    ANSWER_ASK_USER = "control.answer_ask_user"
    REACT_MESSAGE = "control.react_message"
    CONDENSE = "control.condense"
    FORK = "mutation.fork"
    START_CHILD = "mutation.start_child"
    DELETE = "mutation.delete"
    ARCHIVE = "mutation.archive"
    UNARCHIVE = "mutation.unarchive"
    UPDATE_CONFIG = "mutation.update_config"
    UPDATE_SECRETS = "mutation.update_secrets"
    ADD_MCP_SERVERS = "mutation.add_mcp_servers"
    SWITCH_PROFILE = "mutation.switch_profile"
    SWITCH_LLM = "mutation.switch_llm"
    TRANSPORT_RUN = "control.transport_run"
    QUEUED_RETRY = "queue.revalidate"
    UNKNOWN = "unknown"


READ_OPS = frozenset(
    {
        OperationKind.READ_VIEW,
        OperationKind.READ_HISTORY,
        OperationKind.READ_MODEL_ROUTER,
    }
)
PROTECTED_OPS = frozenset(
    op for op in OperationKind if op not in READ_OPS and op is not OperationKind.UNKNOWN
)

GRANT_READ = "Read"
GRANT_CLAIM = "Claim"
GRANT_PLANT = "Plant"
GRANT_MANAGE = "Manage"

REQUIRED_GRANTS: dict = {op: frozenset({GRANT_READ}) for op in READ_OPS}
for _op in PROTECTED_OPS:
    REQUIRED_GRANTS[_op] = frozenset({GRANT_READ, GRANT_MANAGE})


class DecisionCode(Enum):
    ALLOW = "allow"
    ALLOW_READ_ONLY = "allow.read_only"
    DENY_UNAUTHENTICATED = "deny.unauthenticated"
    DENY_NON_INDIVIDUAL = "deny.non_individual"
    DENY_UNKNOWN_BINDING = "deny.unknown_binding"
    DENY_SESSION_REVOKED = "deny.session_revoked"
    DENY_SESSION_ROTATED = "deny.session_rotated"
    DENY_NO_GRANT = "deny.no_grant"
    DENY_CANVAS_OPERATION = "deny.canvas_operation"
    DENY_NOT_OWNER = "deny.not_owner"
    DENY_STALE_REVISION = "deny.stale_revision"
    DENY_LIFECYCLE = "deny.lifecycle"
    DENY_TARGET_UNRESOLVED = "deny.target_unresolved"
    DENY_UNKNOWN_OPERATION = "deny.unknown_operation"
    DENY_OPERATION_CONFLICT = "deny.operation_conflict"
    DENY_MALFORMED_COMMAND = "deny.malformed_command"
    DENY_DUPLICATE_COMMAND = "deny.duplicate_command"
    DENY_AUTHORITY_UNAVAILABLE = "deny.authority_unavailable"
    DENY_REMOTE_UNSAFE = "deny.remote_unsafe"
    # Execution-gap additions (M9 native backend lane, second pass):
    DENY_MIXED_CREDENTIAL = "deny.mixed_credentials"
    DENY_MISSING_EXECUTION = "deny.missing_execution"
    DENY_EXECUTION_MISMATCH = "deny.execution_mismatch"
    DENY_EFFECT_UNGUARDED = "deny.effect_unguarded"


class RemoteOutcomeUnknown(Exception):
    """Effect outcome could not be established; quarantined, never resent."""


# --------------------------------------------------------------------------
# Injected authority surfaces (all deny-by-default until provisioned).
# --------------------------------------------------------------------------


@dataclass(frozen=True, slots=True)
class DFAuthorityRow:
    """The authoritative Dark Forest claim row for one Canvas conversation.

    ``conversation_id`` is the Dark Forest conversation id the Canvas
    conversation maps to. ``owner_id`` is None when never claimed or
    released. ``claim_rev`` is the nonnegative revision kept through
    release. ``hidden``/``archived`` feed DENY_LIFECYCLE.
    """

    conversation_id: str
    forest_id: str
    workspace_id: str
    owner_id: Optional[str]
    claim_rev: int
    hidden: bool = False
    archived: bool = False


@dataclass(frozen=True, slots=True)
class SubjectBinding:
    """Server-verified JWT subject -> Dark Forest actor id.

    ``generation`` changes on identity rotation/revocation; a binding whose
    generation changed between acceptance and final effect denies with
    DENY_SESSION_ROTATED.
    """

    actor_id: str
    generation: int


class DFGuardBackend(Protocol):
    """Injected transaction/authority provider (DB-API surface, no driver).

    Mirrors the reference integration's GuardStore contract. Implementations
    must run ``lock_conversation``/``lock_membership`` under a real database
    lock inside ONE explicit transaction; autocommit must be verifiably
    off; setup failure must raise, never return a half-configured
    transaction.
    """

    def transaction(self) -> "DFGuardTransaction": ...


class DFGuardTransaction(Protocol):
    def begin(self) -> None: ...
    def lock_conversation(self, conversation_id: str) -> Optional[DFAuthorityRow]: ...
    def lock_membership(self, forest_id: str, actor_id: str, workspace_id: str) -> set: ...
    def execute(self, sql: str, params: tuple) -> None: ...
    def commit(self) -> None: ...
    def rollback(self) -> None: ...


class SubjectDirectory(Protocol):
    """Injected per-individual identity binding. Absent => deny everything."""

    def lookup(self, jwt_subject: str) -> Optional[SubjectBinding]: ...


class CanvasOperationAuthorizer(Protocol):
    """Trusted injected NORMAL Canvas operation authorization (local,
    synchronous, no network inside the guard transaction). Exactly True
    means authorized; anything else denies."""

    def check(self, facts: dict) -> bool: ...


class PrincipalKind(Enum):
    JWT = "jwt"
    SESSION_API_KEY = "session_api_key"
    INTERNAL = "internal"
    ANONYMOUS = "anonymous"


@dataclass(frozen=True, slots=True)
class DFCallerPrincipal:
    """Who a request authenticated as, per genuine ``auth.authenticate``.

    Only JWT yields an individual subject. ``subject``/``expires_at`` come
    from the VERIFIED token only; nothing else in the module reads them.
    """

    kind: PrincipalKind
    subject: Optional[str] = None
    expires_at: Optional[float] = None


@dataclass(frozen=True, slots=True)
class GuardDecision:
    code: DecisionCode
    detail: str = ""
    read_only: bool = False

    @property
    def allowed(self) -> bool:
        return self.code in (DecisionCode.ALLOW, DecisionCode.ALLOW_READ_ONLY)


@dataclass(slots=True)
class GuardedHandoff:
    """Acceptance-time state carried to final effect. Never trusted raw."""

    operation: OperationKind
    conversation_id: str
    actor_id: str
    binding_generation: int
    pinned_rev: int
    grants: frozenset
    accepted_at: float
    subject: str
    expires_at: float
    _settled: bool = False
    _quarantined: bool = False


# --------------------------------------------------------------------------
# Execution context: the ORIGINAL authenticated action, propagated from the
# admitted request to the final effect. Delayed/queued/retried/internal
# actions without one are REFUSED; the owner is never fed from the DB as
# the caller.
# --------------------------------------------------------------------------


@dataclass(frozen=True, slots=True)
class DFExecution:
    """One admitted individual action, bound end-to-end.

    ``conversation_id`` is CANONICAL: ``canvas:<lowercase hyphenated UUID>``. ``subject`` is
    the verified JWT subject, ``actor_id``/``generation`` the resolved
    binding at acceptance, ``expires_at`` the verified token expiry, and
    ``pinned_rev``/``command_id`` the caller's pin. Every effect gate
    re-checks ALL of these against the CURRENT claim row; nothing here may
    be re-sourced from the database or from request headers.
    """

    subject: str
    actor_id: str
    generation: int
    expires_at: float
    conversation_id: str
    operation: str
    pinned_rev: int
    command_id: Optional[str]
    admitted_at: float


_EXECUTION: contextvars.ContextVar[Optional[DFExecution]] = contextvars.ContextVar(
    "df_ownership_execution", default=None
)

_ENFORCEMENT_ENABLED = False

# Admitted operation -> the effect operations its bound execution may
# drive. Explicit and minimal: a goal-loop nudge is a SEND_MESSAGE effect
# of an admitted START_GOAL/RESUME_GOAL/RUN/TRANSPORT_RUN action; an
# ask-user answer's message is a SEND_MESSAGE effect of ANSWER_ASK_USER.
# Anything else (including a bare SEND_MESSAGE execution driving a
# control) is DENY_EXECUTION_MISMATCH.
_EFFECT_OPS: dict = {
    "control.start": frozenset({"write.send_message"}),
    "control.start_goal": frozenset({"write.send_message"}),
    "control.run": frozenset({"write.send_message"}),
    "control.transport_run": frozenset({"write.send_message"}),
    "control.stop_goal": frozenset(),
    "control.resume_goal": frozenset({"write.send_message"}),
    "write.send_message": frozenset({"write.send_message"}),
    "control.respond_confirmation": frozenset(),
    "control.answer_ask_user": frozenset({"write.send_message"}),
    "control.react_message": frozenset(),
    "control.interrupt": frozenset({"control.interrupt"}),
    "control.resume": frozenset({"control.resume"}),
    "control.pause": frozenset({"control.pause"}),
}


def set_enforcement_enabled(enabled: bool) -> None:
    """Operator/startup switch. When False the SDK-side gates are inert so
    the SDK stays usable standalone; agent-server wiring turns it on via
    the ``_add_api_routes`` patch. Guard decisions at the HTTP seams run
    regardless (they are admission, not SDK behavior)."""
    global _ENFORCEMENT_ENABLED
    _ENFORCEMENT_ENABLED = bool(enabled)


def enforcement_enabled() -> bool:
    return _ENFORCEMENT_ENABLED


def canonical_conversation_id(raw) -> Optional[str]:
    """Use exactly Creation.canonicalId, not the SDK's 32-digit alias."""
    if isinstance(raw, UUID):
        return f"canvas:{raw}"
    if not isinstance(raw, str):
        return None
    text = raw.removeprefix("canvas:")
    try:
        return f"canvas:{text}" if text == str(UUID(text)) else None
    except (ValueError, AttributeError):
        return None


def bind_execution(execution: DFExecution):
    """Bind for the current context; returns the contextvars token."""
    return _EXECUTION.set(execution)


def current_execution() -> Optional[DFExecution]:
    return _EXECUTION.get()


def reset_execution(token) -> None:
    _EXECUTION.reset(token)


class MixedCredentials(Exception):
    """A request presented BOTH a bearer JWT and a session API key.

    Fail closed: mixed credential presentations are never adjudicated —
    the individual identity must be unambiguous.
    """


class DuplicatePinHeaders(Exception):
    """Duplicated X-DF-Claim-Rev / X-DF-Command-Id headers. Fail closed."""


# --------------------------------------------------------------------------
# Strict validation helpers (shared fail-closed rules).
# --------------------------------------------------------------------------

def _valid_wall_clock(value: Optional[float]) -> bool:
    return isinstance(value, float) and math.isfinite(value)


def _valid_binding(binding: Optional[SubjectBinding]) -> Optional[SubjectBinding]:
    if binding is None:
        return None
    actor = binding.actor_id
    if not isinstance(actor, str) or not actor.strip():
        return None
    gen = binding.generation
    if not isinstance(gen, int) or isinstance(gen, bool) or gen < 0:
        return None
    return binding


def _valid_row(row: Optional[DFAuthorityRow]) -> Optional[DFAuthorityRow]:
    if row is None:
        return None
    for field in (row.conversation_id, row.forest_id, row.workspace_id):
        if not isinstance(field, str) or not field.strip():
            return None
    if not isinstance(row.claim_rev, int) or isinstance(row.claim_rev, bool):
        return None
    if row.claim_rev < 0:
        return None
    if row.owner_id is not None and (not isinstance(row.owner_id, str) or not row.owner_id.strip()):
        return None
    if not isinstance(row.hidden, bool) or not isinstance(row.archived, bool):
        return None
    return row


def _valid_principal(principal: Optional[DFCallerPrincipal]) -> Optional[DFCallerPrincipal]:
    if principal is None:
        return None
    if principal.kind is PrincipalKind.JWT:
        subject = principal.subject
        if not isinstance(subject, str) or not subject.strip():
            return None
        if not _valid_wall_clock(principal.expires_at):
            return None
    elif principal.kind in (
        PrincipalKind.SESSION_API_KEY,
        PrincipalKind.INTERNAL,
        PrincipalKind.ANONYMOUS,
    ):
        pass  # recognized but never an individual identity
    else:
        return None
    return principal


# --------------------------------------------------------------------------
# The guard.
# --------------------------------------------------------------------------


class DFOwnershipGuard:
    """One adjudicator for every direct Canvas read/mutation/control path.

    Construction REQUIRES the injected backend, subject directory, and
    Canvas operation authorizer. Missing any of them is not a soft default:
    every protected call denies with DENY_AUTHORITY_UNAVAILABLE (reads with
    DENY_AUTHORITY_UNAVAILABLE as well — a missing authority denies, it does
    not silently degrade to permissive).
    """

    def __init__(
        self,
        backend: Optional[DFGuardBackend],
        directory: Optional[SubjectDirectory],
        canvas_authorizer: Optional[CanvasOperationAuthorizer],
        *,
        wall_clock=None,
    ) -> None:
        self._backend = backend
        self._directory = directory
        self._canvas_authorizer = canvas_authorizer
        self._wall_clock = wall_clock or _wall_clock
        # Process-local replay fence: never evicts (same rule as the
        # reference integration). Command ids are supplied by callers that
        # have them; None simply skips the fence check.
        self._seen_commands: set = set()

    # -- identity ---------------------------------------------------------

    def resolve_individual(
        self, principal: Optional[DFCallerPrincipal]
    ) -> tuple[Optional[SubjectBinding], DecisionCode]:
        """Resolve the authoritative actor. JWT-only, strictly validated."""
        principal = _valid_principal(principal)
        if principal is None:
            return None, DecisionCode.DENY_UNAUTHENTICATED
        if principal.kind is not PrincipalKind.JWT:
            # Session keys, internal credential, anonymous: shared or
            # ambient, never an individual. No header ever substitutes.
            return None, DecisionCode.DENY_NON_INDIVIDUAL
        if not _valid_wall_clock(principal.expires_at):
            return None, DecisionCode.DENY_SESSION_REVOKED
        if principal.expires_at <= self._wall_clock():
            return None, DecisionCode.DENY_SESSION_REVOKED
        if self._directory is None:
            return None, DecisionCode.DENY_AUTHORITY_UNAVAILABLE
        binding = _valid_binding(self._directory.lookup(principal.subject))
        if binding is None:
            return None, DecisionCode.DENY_UNKNOWN_BINDING
        return binding, DecisionCode.ALLOW

    # -- decisions ----------------------------------------------------------

    def authorize_read(
        self,
        principal: Optional[DFCallerPrincipal],
        conversation_id: str,
        operation: OperationKind = OperationKind.READ_VIEW,
    ) -> GuardDecision:
        """Authorized views preserved. Read grant only; never owner-gated."""
        if operation not in READ_OPS:
            return GuardDecision(DecisionCode.DENY_OPERATION_CONFLICT)
        binding, code = self.resolve_individual(principal)
        if binding is None:
            # Reads are individual too: a shared credential does not read a
            # conversation's content. Fail closed on missing authority.
            return GuardDecision(code)
        if self._backend is None:
            return GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        try:
            with self._read_tx() as tx:
                tx.begin()
                row = _valid_row(tx.lock_conversation(conversation_id))
                if row is None:
                    return GuardDecision(DecisionCode.DENY_TARGET_UNRESOLVED)
                if row.hidden:
                    # Hidden rows are not visible to anyone, owner included.
                    return GuardDecision(DecisionCode.DENY_LIFECYCLE)
                grants = tx.lock_membership(row.forest_id, binding.actor_id, row.workspace_id)
        except RemoteOutcomeUnknown as exc:
            return GuardDecision(DecisionCode.DENY_REMOTE_UNSAFE, str(exc))
        if GRANT_READ not in grants:
            return GuardDecision(DecisionCode.DENY_NO_GRANT)
        affordance = "READ_ONLY" if row.owner_id != binding.actor_id else "READ"
        return GuardDecision(DecisionCode.ALLOW_READ_ONLY, affordance, read_only=True)

    def accept_mutation(
        self,
        principal: Optional[DFCallerPrincipal],
        conversation_id: str,
        operation: OperationKind,
        *,
        pinned_rev: Optional[int],
        command_id: Optional[str] = None,
    ) -> tuple[Optional[GuardedHandoff], GuardDecision]:
        """Acceptance under the row lock: actor, grants, owner, revision.

        ``pinned_rev`` is the revision the caller believes it holds. None is
        refused (no pin, no acceptance): every mutation path pins.
        """
        if operation in READ_OPS:
            return None, GuardDecision(DecisionCode.DENY_OPERATION_CONFLICT)
        if operation not in PROTECTED_OPS:
            return None, GuardDecision(DecisionCode.DENY_UNKNOWN_OPERATION)
        if pinned_rev is None or not isinstance(pinned_rev, int) or isinstance(pinned_rev, bool) or pinned_rev < 0:
            return None, GuardDecision(DecisionCode.DENY_MALFORMED_COMMAND)
        if command_id is not None:
            if command_id in self._seen_commands:
                return None, GuardDecision(DecisionCode.DENY_DUPLICATE_COMMAND)

        binding, code = self.resolve_individual(principal)
        if binding is None:
            return None, GuardDecision(code)
        if self._backend is None:
            return None, GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

        tx = self._new_tx()
        handoff = None
        decision = None
        try:
            tx.begin()
            row = _valid_row(tx.lock_conversation(conversation_id))
            if row is None:
                decision = GuardDecision(DecisionCode.DENY_TARGET_UNRESOLVED)
            elif row.conversation_id != conversation_id:
                # row-id mismatch: never adjudicate one row as another.
                decision = GuardDecision(DecisionCode.DENY_MALFORMED_COMMAND)
            elif row.hidden or row.archived:
                decision = GuardDecision(DecisionCode.DENY_LIFECYCLE)
            else:
                grants = tx.lock_membership(
                    row.forest_id, binding.actor_id, row.workspace_id
                )
                required = REQUIRED_GRANTS[operation]
                if not required <= frozenset(grants):
                    decision = GuardDecision(DecisionCode.DENY_NO_GRANT)
                # Owner required at acceptance, at the CURRENT revision. Rev
                # 0 (never claimed) or a released row denies; no retroactive
                # claim.
                elif row.owner_id is None or row.owner_id != binding.actor_id:
                    decision = GuardDecision(DecisionCode.DENY_NOT_OWNER)
                elif row.claim_rev != pinned_rev:
                    decision = GuardDecision(DecisionCode.DENY_STALE_REVISION)
                else:
                    # Canvas operation authorizer IN ADDITION to DF authority.
                    verdict = self._canvas_check(
                        {
                            "operation": operation.value,
                            "actor_id": binding.actor_id,
                            "conversation_id": conversation_id,
                            "forest_id": row.forest_id,
                            "workspace_id": row.workspace_id,
                            "claim_rev": row.claim_rev,
                        }
                    )
                    if verdict is not True:
                        decision = GuardDecision(
                            DecisionCode.DENY_CANVAS_OPERATION
                        )
                    else:
                        handoff = GuardedHandoff(
                            operation=operation,
                            conversation_id=conversation_id,
                            actor_id=binding.actor_id,
                            binding_generation=binding.generation,
                            pinned_rev=pinned_rev,
                            grants=frozenset(grants),
                            accepted_at=self._wall_clock(), subject=principal.subject,
                            expires_at=principal.expires_at,
                        )
                        decision = GuardDecision(DecisionCode.ALLOW)
            if decision.allowed:
                tx.commit()
            else:
                # Denial inside the borrowed transaction: contain it; the
                # transaction is rolled back, never left open.
                tx.rollback()
        except RemoteOutcomeUnknown as exc:
            _safe_rollback(tx)
            return None, GuardDecision(DecisionCode.DENY_REMOTE_UNSAFE, str(exc))
        except Exception:
            _safe_rollback(tx)
            return None, GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        if not decision.allowed:
            return None, decision
        if command_id is not None:
            self._seen_commands.add(command_id)
        return handoff, decision

    def finalize(self, handoff: Optional[GuardedHandoff]) -> GuardDecision:
        """Execution-time recheck with the SAME actor, grants, owner and
        revision; called immediately before the effect takes hold. Identity
        rotation, revocation, ownership change or revision change between
        acceptance and here denies; the effect must not run.
        """
        if handoff is None or handoff._settled or handoff._quarantined:
            return GuardDecision(DecisionCode.DENY_MALFORMED_COMMAND)
        if self._backend is None:
            return GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        tx = self._new_tx()
        try:
            tx.begin()
            row = _valid_row(tx.lock_conversation(handoff.conversation_id))
            if row is None:
                decision = GuardDecision(DecisionCode.DENY_TARGET_UNRESOLVED)
            elif row.conversation_id != handoff.conversation_id or row.hidden or row.archived:
                decision = GuardDecision(DecisionCode.DENY_LIFECYCLE)
            elif handoff.expires_at <= self._wall_clock():
                decision = GuardDecision(DecisionCode.DENY_SESSION_REVOKED)
            else:
                # Re-resolve the actor's binding: if the directory can no
                # longer bind this actor at the same generation, the session
                # was rotated/revoked.
                fresh = self._rebind_actor(handoff.actor_id, handoff.binding_generation)
                if fresh is None:
                    decision = GuardDecision(DecisionCode.DENY_SESSION_ROTATED)
                elif fresh.actor_id != handoff.actor_id or self._directory.lookup(handoff.subject) != fresh:
                    decision = GuardDecision(DecisionCode.DENY_SESSION_ROTATED)
                else:
                    grants = tx.lock_membership(row.forest_id, handoff.actor_id, row.workspace_id)
                    required = REQUIRED_GRANTS[handoff.operation]
                    if not required <= frozenset(grants):
                        decision = GuardDecision(DecisionCode.DENY_NO_GRANT)
                    elif row.owner_id != handoff.actor_id:
                        decision = GuardDecision(DecisionCode.DENY_NOT_OWNER)
                    elif row.claim_rev != handoff.pinned_rev:
                        decision = GuardDecision(DecisionCode.DENY_STALE_REVISION)
                    elif not self._native_allowed(row, handoff.actor_id, handoff.operation.value):
                        decision = GuardDecision(DecisionCode.DENY_CANVAS_OPERATION)
                    else:
                        decision = GuardDecision(DecisionCode.ALLOW)
            if decision.allowed:
                tx.commit()
            else:
                tx.rollback()
        except RemoteOutcomeUnknown as exc:
            _safe_rollback(tx)
            return GuardDecision(DecisionCode.DENY_REMOTE_UNSAFE, str(exc))
        except Exception:
            _safe_rollback(tx)
            return GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        handoff._settled = decision.allowed
        return decision

    def settle(self, handoff: Optional[GuardedHandoff]) -> None:
        """Mark a handoff settled (effect applied under a passed finalize)."""
        if handoff is not None and not handoff._quarantined:
            handoff._settled = True

    def quarantine(self, handoff: Optional[GuardedHandoff]) -> GuardDecision:
        """Unknown outcome: fenced, never blind-resent, never evicted."""
        if handoff is None:
            return GuardDecision(DecisionCode.DENY_MALFORMED_COMMAND)
        handoff._quarantined = True
        return GuardDecision(DecisionCode.DENY_REMOTE_UNSAFE)

    # -- queued / delayed / retried / internal actions ----------------------

    def revalidate(
        self, conversation_id: str, execution: Optional[DFExecution]
    ) -> GuardDecision:
        """Execution-moment revalidation for delayed/queued/retried actions.

        An execution context is REQUIRED: the authoritative caller is the
        original JWT-bound individual carried by the admitted request. The
        owner is NEVER fed from the database as the caller. A delayed action
        without its original execution context is refused
        (DENY_MISSING_EXECUTION); a context whose actor is no longer the
        current owner, whose revision moved, whose binding rotated or whose
        token expired is refused likewise.
        """
        if execution is None:
            return GuardDecision(DecisionCode.DENY_MISSING_EXECUTION)
        if self._backend is None:
            return GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        if not _valid_wall_clock(execution.expires_at):
            return GuardDecision(DecisionCode.DENY_SESSION_REVOKED)
        if execution.expires_at <= self._wall_clock():
            return GuardDecision(DecisionCode.DENY_SESSION_REVOKED)
        if execution.conversation_id != conversation_id:
            return GuardDecision(DecisionCode.DENY_EXECUTION_MISMATCH)
        if not isinstance(execution.pinned_rev, int) or isinstance(
            execution.pinned_rev, bool
        ) or execution.pinned_rev < 0:
            return GuardDecision(DecisionCode.DENY_MALFORMED_COMMAND)
        tx = self._new_tx()
        try:
            tx.begin()
            row = _valid_row(tx.lock_conversation(conversation_id))
            if row is None:
                decision = GuardDecision(DecisionCode.DENY_TARGET_UNRESOLVED)
            elif row.conversation_id != conversation_id or row.hidden or row.archived:
                decision = GuardDecision(DecisionCode.DENY_LIFECYCLE)
            elif execution.operation not in {op.value for op in PROTECTED_OPS}:
                decision = GuardDecision(DecisionCode.DENY_UNKNOWN_OPERATION)
            else:
                fresh = self._rebind_actor(execution.actor_id, execution.generation)
                if fresh is None or fresh.actor_id != execution.actor_id or self._directory.lookup(execution.subject) != fresh:
                    decision = GuardDecision(DecisionCode.DENY_SESSION_ROTATED)
                elif row.owner_id != execution.actor_id:
                    decision = GuardDecision(DecisionCode.DENY_NOT_OWNER)
                elif row.claim_rev != execution.pinned_rev:
                    decision = GuardDecision(DecisionCode.DENY_STALE_REVISION)
                elif not REQUIRED_GRANTS[OperationKind(execution.operation)] <= tx.lock_membership(
                        row.forest_id, execution.actor_id, row.workspace_id):
                    decision = GuardDecision(DecisionCode.DENY_NO_GRANT)
                elif execution.expires_at <= self._wall_clock():
                    decision = GuardDecision(DecisionCode.DENY_SESSION_REVOKED)
                elif not self._native_allowed(row, execution.actor_id, execution.operation):
                    decision = GuardDecision(DecisionCode.DENY_CANVAS_OPERATION)
                else:
                    decision = GuardDecision(DecisionCode.ALLOW)
            if decision.allowed:
                tx.commit()
            else:
                tx.rollback()
        except RemoteOutcomeUnknown as exc:
            _safe_rollback(tx)
            return GuardDecision(DecisionCode.DENY_REMOTE_UNSAFE, str(exc))
        except Exception:
            _safe_rollback(tx)
            return GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        return decision

    # -- execution gates (final effect boundary) ----------------------------

    def require_execution(
        self,
        conversation_id: str,
        operation: OperationKind,
        *,
        strict_hold: bool = True,
    ) -> tuple[Optional[object], GuardDecision]:
        """Effect-boundary gate for patched service/SDK seams.

        Returns ``(hold, decision)``. ``hold`` is a context manager that
        keeps the authority lock through the SYNCHRONOUS effect when the
        injected backend supports holding; when it does not and
        ``strict_hold`` is set, the path is explicitly refused
        (DENY_EFFECT_UNGUARDED) instead of running unguarded. Inert (allow)
        only while enforcement is disabled, so a standalone SDK without the
        agent-server wiring is unaffected.

        Checks, in order: enforcement flag, bound execution present,
        canonical conversation match, operation match, token expiry,
        binding generation, current owner, pinned revision.
        """
        if not _ENFORCEMENT_ENABLED:
            return None, GuardDecision(DecisionCode.ALLOW)
        execution = _EXECUTION.get()
        if execution is None:
            return None, GuardDecision(DecisionCode.DENY_MISSING_EXECUTION)
        if execution.conversation_id != conversation_id:
            return None, GuardDecision(DecisionCode.DENY_EXECUTION_MISMATCH)
        allowed_effects = _EFFECT_OPS.get(execution.operation, frozenset())
        if operation.value not in allowed_effects:
            return None, GuardDecision(DecisionCode.DENY_EXECUTION_MISMATCH)
        if not _valid_wall_clock(execution.expires_at) or execution.expires_at <= self._wall_clock():
            return None, GuardDecision(DecisionCode.DENY_SESSION_REVOKED)
        if self._backend is None:
            return None, GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        recheck = self.revalidate(conversation_id, execution)
        if not recheck.allowed:
            return None, recheck
        hold = self.hold_or_refuse(execution, strict_hold=strict_hold)
        if hold is None and strict_hold:
            return None, GuardDecision(DecisionCode.DENY_EFFECT_UNGUARDED)
        return hold, GuardDecision(DecisionCode.ALLOW)

    def hold_or_refuse(
        self, execution: DFExecution, *, strict_hold: bool = True
    ) -> Optional[object]:
        """Authority lock held through the synchronous effect, or None.

        None means the injected backend cannot hold: with ``strict_hold``
        the caller must refuse the path (DENY_EFFECT_UNGUARDED); never run
        an effect that the authority lock cannot cover.
        """
        holder = getattr(self._backend, "hold", None) if self._backend else None
        if holder is None:
            return None
        return holder(execution)

    # -- internals ----------------------------------------------------------

    def _rebind_actor(self, actor_id: str, generation: int) -> Optional[SubjectBinding]:
        directory = self._directory
        if directory is None:
            return None
        finder = getattr(directory, "lookup_actor", None)
        if finder is None:
            # Directory cannot answer actor->binding; fail closed.
            return None
        binding = _valid_binding(finder(actor_id))
        if binding is None or binding.generation != generation:
            return None
        return binding

    def _native_allowed(self, row, actor, operation):
        return self._canvas_check(dict(operation=operation, actor_id=actor,
            conversation_id=row.conversation_id, forest_id=row.forest_id,
            workspace_id=row.workspace_id, claim_rev=row.claim_rev)) is True

    def _canvas_check(self, facts: dict) -> object:
        if self._canvas_authorizer is None:
            return False
        try:
            return self._canvas_authorizer.check(facts)
        except Exception:
            return False

    def _new_tx(self):
        if self._backend is None:
            raise RemoteOutcomeUnknown("no guard backend injected")
        tx = self._backend.transaction()
        # Fail closed on unverified autocommit: the backend contract requires
        # it to raise on unverifiable mode; nothing here softens that.
        return tx

    class _ReadTx:
        def __init__(self, guard: "DFOwnershipGuard") -> None:
            self._guard = guard
            self._tx = None

        def __enter__(self):
            self._tx = self._guard._new_tx()
            return self._tx

        def __exit__(self, exc_type, exc, tb):
            self._tx.rollback()
            return False

    def _read_tx(self):
        return DFOwnershipGuard._ReadTx(self)


def _wall_clock() -> float:
    """Epoch seconds (JWT expiry is epoch-based; one clock, injectable)."""
    import time

    return time.time()


def _safe_rollback(tx) -> None:
    try:
        tx.rollback()
    except Exception:
        pass


# --------------------------------------------------------------------------
# FastAPI wiring helpers (used by the router patches). These are dependencies
# or callables the patched routers invoke; they never trust request headers
# for identity — only the injected authenticator's JWT principal.
# --------------------------------------------------------------------------


_GUARD_STATE_KEY = "df_ownership_guard"

_SHARED_GUARD: Optional["DFOwnershipGuard"] = None


def set_shared_guard(guard: "DFOwnershipGuard") -> None:
    """Module-level guard handle for seams without app access (SDK gate)."""
    global _SHARED_GUARD
    _SHARED_GUARD = guard


def get_shared_guard() -> Optional["DFOwnershipGuard"]:
    """Accessor for patched service seams; None until configured."""
    return _SHARED_GUARD


def sdk_user_message_gate(conversation_id) -> tuple[Optional[object], GuardDecision]:
    """Final-boundary gate for the SDK user-message append.

    Inert while enforcement is disabled. Otherwise: an execution bound to
    this canonical conversation id and the SEND_MESSAGE operation is
    REQUIRED; the authority lock is held through the synchronous effect or
    the path is refused (DENY_EFFECT_UNGUARDED). Returns ``(hold, decision)``
    where ``hold`` is None only when the decision is not ALLOW.
    """
    if not _ENFORCEMENT_ENABLED:
        return None, GuardDecision(DecisionCode.ALLOW)
    guard = _SHARED_GUARD
    if guard is None:
        return None, GuardDecision(DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
    canonical = canonical_conversation_id(conversation_id)
    if canonical is None:
        return None, GuardDecision(DecisionCode.DENY_MALFORMED_COMMAND)
    return guard.require_execution(
        canonical, OperationKind.SEND_MESSAGE, strict_hold=True
    )


def configure_guard(app, guard: DFOwnershipGuard) -> None:
    """Operator wiring point: inject the guard into the FastAPI app state."""
    app.state.df_ownership_guard = guard
    set_shared_guard(guard)


def get_guard(app) -> DFOwnershipGuard:
    guard = getattr(app.state, _GUARD_STATE_KEY, None)
    if guard is None:
        raise RemoteOutcomeUnknown("Dark Forest ownership guard not configured")
    return guard


def principal_from_auth(authenticate_result) -> DFCallerPrincipal:
    """Translate a genuine ``auth.Principal`` into a DFCallerPrincipal.

    ``authenticate_result`` must come from ``auth.authenticate`` with the
    request's VERIFIED bearer token. ``kind`` maps 1:1; a non-JWT kind keeps
    its kind and drops nothing else — the guard itself denies non-individual
    kinds for protected operations.
    """
    kind = authenticate_result.kind
    mapping = {
        "jwt": PrincipalKind.JWT,
        "session_api_key": PrincipalKind.SESSION_API_KEY,
        "internal": PrincipalKind.INTERNAL,
        "anonymous": PrincipalKind.ANONYMOUS,
    }
    mapped = mapping.get(str(kind))
    if mapped is None:
        return DFCallerPrincipal(kind=PrincipalKind.ANONYMOUS)
    return DFCallerPrincipal(
        kind=mapped,
        subject=authenticate_result.subject,
        expires_at=authenticate_result.expires_at,
    )


def df_pins_from_headers(headers) -> tuple[Optional[int], Optional[str], bool]:
    """Extract the caller's revision pin and optional command id.

    Headers ``X-DF-Claim-Rev`` (integer revision the caller believes it
    holds) and ``X-DF-Command-Id`` (idempotency/replay fence key). These are
    NEVER identity: identity comes only from the verified JWT subject.

    Returns ``(rev, command_id, malformed)``. ``malformed`` is True on
    DUPLICATED pin headers (fail closed — never pick one arbitrarily) or on
    a non-integer/blank revision value; a MISSING pin yields
    ``(None, None, False)`` and the guard's own pin validation then denies
    DENY_MALFORMED_COMMAND. No default revision is invented.
    """

    def _values(name: str) -> list:
        getter = getattr(headers, "getlist", None)
        if callable(getter):
            try:
                values = getter(name)
            except Exception:
                values = []
            if values:
                return list(values)
        try:
            single = headers.get(name)
        except AttributeError:
            return []
        return [single] if single is not None else []

    rev_values = _values("x-df-claim-rev")
    cmd_values = _values("x-df-command-id")
    malformed = len(rev_values) > 1 or len(cmd_values) > 1
    rev = None
    if not malformed and rev_values:
        try:
            rev = int(str(rev_values[0]).strip())
        except (TypeError, ValueError):
            malformed = True
    command = None
    if not malformed and cmd_values:
        candidate = str(cmd_values[0]).strip()
        if candidate:
            command = candidate
        else:
            malformed = True
    return rev, command, malformed


_SESSION_KEY_HEADER = "x-session-api-key"


def df_caller_principal(request, config) -> Optional[DFCallerPrincipal]:
    """Resolve the caller principal from the VERIFIED bearer credential only.

    Runs genuine ``auth.authenticate`` with the request's bearer token. The
    subject is whatever the verified JWT carries; nothing else in the
    request (headers, query, body, cookies) is ever read as identity.

    Mixed presentation fails closed: a request carrying BOTH a bearer JWT
    and a session API key header raises :class:`MixedCredentials` and is
    never adjudicated.
    """
    from openhands.agent_server.auth import authenticate

    if len(request.headers.getlist("authorization")) > 1:
        raise MixedCredentials("ambiguous authorization")
    header = None
    try:
        header = request.headers.get("authorization", "")
    except AttributeError:
        header = None
    bearer = None
    if isinstance(header, str) and header[:7].lower() == "bearer ":
        candidate = header[7:].strip()
        bearer = candidate or None

    session_key_presented = False
    try:
        session_key_presented = request.headers.get(_SESSION_KEY_HEADER) is not None
    except AttributeError:
        session_key_presented = False
    if bearer is not None and session_key_presented:
        raise MixedCredentials(
            "bearer JWT and session API key presented together"
        )

    result = authenticate(config, bearer_token=bearer)
    if result is None:
        return None
    return principal_from_auth(result)


def df_guard_dependency(request: Request):
    """FastAPI dependency: the guard injected via :func:`configure_guard`."""
    try:
        return get_guard(request.app)
    except RemoteOutcomeUnknown:
        # Fail closed: no configured authority is an outage, not a pass.
        raise Unauthenticated("DF ownership guard unavailable")


def df_control(operation: OperationKind):
    """Route-dependency factory enforcing DF ownership before the handler.

    Usage on any route whose path carries ``{conversation_id}``::

        @router.post("/{conversation_id}/pause",
                     dependencies=[Depends(df_control(OperationKind.PAUSE))])

    The dependency: resolves the individual principal from the verified JWT
    only; rejects mixed JWT+session-key presentations and duplicated pin
    headers; canonicalizes the conversation id to ``canvas:<uuid>``; pins
    the claim revision from X-DF-Claim-Rev; adjudicates the SAME
    authoritative claim row (owner, grants, revision) under the injected
    backend transaction; performs the execution-time recheck; then BINDS
    the original DFExecution (actor, expiry, generation, canonical id,
    operation, pin) into the request context so every downstream effect
    gate sees the exact authenticated action. Any denial raises
    Unauthenticated (401). Accepted-but-stale at final effect raises too;
    the effect never runs.
    """
    from fastapi import Depends

    from openhands.agent_server.dependencies import get_config

    async def _enforce(
        request: Request,
        conversation_id: str,
        guard: DFOwnershipGuard = Depends(df_guard_dependency),
        config=Depends(get_config),
    ):
        pinned_rev, command_id, malformed = df_pins_from_headers(request.headers)
        if (malformed or canonical_conversation_id(command_id) != f"canvas:{command_id}"
                or pinned_rev is None or not 0 < pinned_rev <= 2**53 - 1
                or str(pinned_rev) != request.headers.get("x-df-claim-rev")):
            raise Unauthenticated(
                "DF ownership: deny.malformed_command (duplicate or malformed pin headers)"
            )
        canonical = canonical_conversation_id(conversation_id)
        if canonical is None:
            raise Unauthenticated(
                "DF ownership: deny.malformed_command (non-canonical conversation id)"
            )
        try:
            principal = df_caller_principal(request, config)
        except MixedCredentials:
            raise Unauthenticated("DF ownership: deny.mixed_credentials")
        handoff, decision = guard.accept_mutation(
            principal,
            canonical,
            operation,
            pinned_rev=pinned_rev,
            command_id=command_id,
        )
        if not decision.allowed:
            raise Unauthenticated(f"DF ownership: {decision.code.value}")
        final = guard.finalize(handoff)
        if not final.allowed:
            raise Unauthenticated(
                f"DF ownership final recheck: {final.code.value}"
            )
        if principal is None or principal.subject is None:
            raise Unauthenticated("DF ownership: deny.unauthenticated")
        execution = DFExecution(
            subject=principal.subject,
            actor_id=handoff.actor_id,
            generation=handoff.binding_generation,
            expires_at=principal.expires_at,
            conversation_id=canonical,
            operation=operation.value,
            pinned_rev=pinned_rev,
            command_id=command_id,
            admitted_at=handoff.accepted_at,
        )
        token = bind_execution(execution)
        try:
            yield handoff
        finally:
            reset_execution(token)

    return _enforce


def df_bulk_refuse(request: Request):
    """Dependency for bulk/unscoped control routes (e.g. /unload).

    These routes have no per-conversation claim row to adjudicate, so
    individual ownership cannot be established: they are explicitly
    refused rather than admitted on a shared credential.
    """
    raise Unauthenticated(
        "DF ownership: deny.bulk_unscoped (route has no per-conversation authority)"
    )


def df_accept(
    guard: DFOwnershipGuard,
    principal: Optional[DFCallerPrincipal],
    conversation_id: str,
    operation: OperationKind,
    pinned_rev: Optional[int],
    command_id: Optional[str] = None,
) -> tuple[Optional[GuardedHandoff], GuardDecision]:
    """Router-facing acceptance + final-effect wrapper.

    Pattern for every wired route::

        handoff, decision = df_accept(guard, principal, cid, op, rev, cmd)
        if not decision.allowed:
            raise DenyHttp(decision)
        final = guard.finalize(handoff)
        if not final.allowed:
            raise DenyHttp(final)
        try:
            ...perform the effect...
        except RemoteOutcomeUnknown:
            guard.quarantine(handoff)
            raise
        guard.settle(handoff)

    ``DenyHttp`` and the rev/command extraction are deployment choices; the
    guard stays transport-free.
    """
    return guard.accept_mutation(
        principal, conversation_id, operation, pinned_rev=pinned_rev, command_id=command_id
    )
