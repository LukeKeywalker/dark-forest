"""Vocabulary and classification for the Canvas ownership guard.

Pure stdlib. Operations map direct Agent Canvas surfaces onto the Dark Forest
grant vocabulary. The authoritative grant labels are the persisted
`membership_grants.permission` strings used by the checkout store
(PgStore.scala reads/writes them via `StoreGrant.valueOf`): `Read`, `Claim`,
`Plant`, `Manage` — exact case matters. Authoritative claim facts live on
`conversations.owner_id` / `claim_rev` (migrations V1).

Reviewed-interface seam references (Agent Server 1.69.0; STATIC, READ-ONLY,
narrow scope: declarations/dispatch seams of the four authorized files only,
plus one incidental include-wiring grep (api.py) and a dist-info version
listing; NO package code is quoted anywhere in this package):

  auth.py:25            Principal (kind/subject/expires_at)
  auth.py:56            authenticate(...) — session keys / JWT / internal
  auth.py:97            primary_session_api_key — SHARED bearer (not identity)
  conversation_router.py:104-105  routers (prefix /conversations)
  conversation_router.py:302/317  archive / unarchive
  conversation_router.py:383      start
  conversation_router.py:433/452/467  unload / pause / interrupt
  conversation_router.py:486      delete
  conversation_router.py:507      run
  conversation_router.py:538/569/595  start/stop/resume goal
  conversation_router.py:620/645/668/685  mcp / secrets / confirmation / analyzer
  conversation_router.py:707/735  switch profile / llm
  conversation_router.py:963      update_conversation
  conversation_router.py:990/1011 ask_agent / condense
  conversation_router.py:1038/1089 fork / start_child
  event_router.py:67/70           event read/write routers
  event_router.py:276             send_message (direct write + run trigger)
  event_router.py:356             run_gateway_message (transport run)
  event_router.py:447             respond_to_confirmation (execution control)
  event_router.py:489             react_to_message
  event_router.py:535             answer_ask_user (execution control)
  conversation_service.py:619     ConversationService
  conversation_service.py:1188    _conversation_lifecycle (asyncio lock, NOT a DB lock)
  conversation_service.py:2044/2056/2073  pause / interrupt / resume
  conversation_service.py:2107    delete
  conversation_service.py:2200/2264  update / set_archived

Limitation: the four reviewed files carry no per-route principal wiring;
router-level auth lives outside the authorized scope. This package therefore
requires an injected SERVER-verified session resolver and fails closed
otherwise.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Optional, Protocol

# Exact persisted grant labels (membership_grants.permission; PgStore.scala:2931-2942).
GRANT_READ = "Read"
GRANT_CLAIM = "Claim"
GRANT_PLANT = "Plant"
GRANT_MANAGE = "Manage"


class OperationKind(Enum):
    """Direct Canvas operation classes. READ_* never enter mutation paths."""

    # authorized reads (grants only)
    READ_VIEW = "read.view"
    READ_HISTORY = "read.history"
    READ_MODEL_ROUTER = "read.model_router"

    # protected mutations / execution controls
    SEND_MESSAGE = "write.send_message"
    EDIT_MESSAGE = "write.edit_message"
    INTERRUPT = "control.interrupt"
    RESUME = "control.resume"
    PAUSE = "control.pause"
    START = "control.start"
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

# Normal Canvas authority per class, in addition to Dark Forest grants.
# Protected direct writes/controls require Read + Manage on the same
# membership; ownership is checked separately against the claim row.
REQUIRED_GRANTS: dict = {op: frozenset({GRANT_READ}) for op in READ_OPS}
for _op in PROTECTED_OPS:
    REQUIRED_GRANTS[_op] = frozenset({GRANT_READ, GRANT_MANAGE})


def is_read_op(op: OperationKind) -> bool:
    return op in READ_OPS


def is_protected_op(op: OperationKind) -> bool:
    return op in PROTECTED_OPS


class RemoteOutcomeUnknown(Exception):
    """Participant could not establish the remote outcome.

    Fail closed: the guard transaction is rolled back, the command is
    quarantined and NEVER blind-resent. Only fenced, cooperative synchronous
    participants may run inside the locked transaction; arbitrary external
    effects are never claimed atomic.
    """


class CanvasOperationAuthorizer(Protocol):
    """Trusted injected NORMAL Canvas operation-specific authorization.

    Required IN ADDITION to Dark Forest grants/ownership for every direct
    protected mutation/control (docs §2b: normal permissions AND current
    individual owner). DF `Manage` is NOT the Canvas permission and must not
    be equated with it. Absent or failing authorizer => deny by default.

    Contract: a LOCAL, trusted, synchronous callback. It must not perform
    network I/O, block on external session locks, or touch the database
    outside the guard transaction — no network inside the transaction.
    """

    def check(self, facts: dict) -> bool: ...


@dataclass(frozen=True)
class CommandTarget:
    """Caller-requested target. NEVER trusted as identity or scope.

    `pinned_rev` is REQUIRED for protected mutations: a nonnegative integer
    (bool rejected). `expected_*` hints must agree with the authoritative row
    or the target is ambiguous and denied.
    """

    conversation_id: str
    command_id: str
    pinned_rev: Optional[int] = None
    expected_forest_id: Optional[str] = None
    expected_workspace_id: Optional[str] = None
    operation: OperationKind = OperationKind.UNKNOWN


class DecisionCode(Enum):
    ALLOWED = "allowed"
    READ_ONLY = "read_only"  # authorized read; UI must render read-only
    # denials (all fail closed, no effect, no owner disclosure when unauthorized)
    DENY_UNAUTHENTICATED = "deny.unauthenticated"
    DENY_NON_INDIVIDUAL = "deny.non_individual"
    DENY_UNKNOWN_BINDING = "deny.unknown_binding"
    DENY_SESSION_REVOKED = "deny.session_revoked"
    DENY_SESSION_ROTATED = "deny.session_rotated"  # stale generation/identity switch
    DENY_NO_GRANT = "deny.no_grant"
    DENY_CANVAS_OPERATION = "deny.canvas_operation"  # Canvas op authorizer absent/failing
    DENY_NOT_OWNER = "deny.not_owner"  # no valid owner at final effect (incl. rev0/never-claimed)
    DENY_STALE_REVISION = "deny.stale_revision"
    DENY_LIFECYCLE = "deny.lifecycle"  # hidden/archived; no owner disclosure
    DENY_TARGET_UNRESOLVED = "deny.target_unresolved"
    DENY_UNKNOWN_OPERATION = "deny.unknown_operation"
    DENY_OPERATION_CONFLICT = "deny.operation_conflict"  # read/mutation confusion
    DENY_MALFORMED_COMMAND = "deny.malformed_command"
    DENY_DUPLICATE_COMMAND = "deny.duplicate_command"  # replay/duplicate/concurrent
    DENY_AUTHORITY_UNAVAILABLE = "deny.authority_unavailable"
    DENY_REMOTE_UNSAFE = "deny.remote_unsafe"  # incl. quarantined unknown outcome
    CANCELLED_QUEUED = "cancelled.queued"


@dataclass(frozen=True)
class GuardDecision:
    """Result of one adjudication. Server-resolved facts are disclosed ONLY
    to actors holding the Read grant in the canonical workspace."""

    code: DecisionCode
    conversation_id: Optional[str] = None
    forest_id: Optional[str] = None
    workspace_id: Optional[str] = None
    observed_owner: Optional[str] = None
    observed_rev: Optional[int] = None
    reason: str = ""
    details: dict = field(default_factory=dict)

    @property
    def allowed(self) -> bool:
        return self.code in (DecisionCode.ALLOWED, DecisionCode.READ_ONLY)

    @property
    def read_only(self) -> bool:
        return self.code is DecisionCode.READ_ONLY


@dataclass(frozen=True)
class GuardedHandoff:
    """Fenced snapshot captured at guarded acceptance.

    At final effect the guard RE-RUNS every check under a fresh row lock and
    compares: actor, subject, session id + generation, operation, canonical
    scope, conversation id, command id and pinned revision. A mismatch (idle
    switch, generation rotation, release/reclaim ABA, scope change) cancels
    the queued work. There is no guard-then-unlocked-call path.
    """

    conversation_id: str
    forest_id: str
    workspace_id: str
    actor_id: str
    subject: str
    session_id: str
    generation: int
    command_id: str
    operation: OperationKind
    pinned_rev: int
    accepted_at: int


@dataclass(frozen=True)
class GuardedFacts:
    """What a synchronous participant may see while the lock is held.

    `transaction` is the SAME locked guard transaction: a cooperative
    participant may persist Dark Forest-side effects through it so they
    commit/rollback together with the guard decision. `payload` is the
    frozen accepted copy (never caller-aliasable).
    """

    handoff: GuardedHandoff
    transaction: object
    payload: dict
