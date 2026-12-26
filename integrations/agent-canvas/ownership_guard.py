"""Authoritative ownership guard for direct Canvas operations (single path).

TOCTOU design: the FINAL guard runs as ONE locked transaction in which a
controlled synchronous participant is executed DURING the same lock hold —
authorization is never returned and then acted upon outside. `execute_final`
performs, in order, ALL under the row lock:

  1. lock the conversation row (SELECT ... FOR UPDATE); reject malformed rows;
  2. resolve live identity/session through the injected server-verified
     resolver (individual subject, finite unexpired expiry, generation);
  3. lock the membership rows (may WAIT — see step 4);
  4. AUTHENTICATE AGAIN after the potential membership-lock wait: the session
     must still resolve to the SAME subject, actor, session id and generation,
     unexpired, immediately before execution; any change => deny;
  5. verify canonical scope, lifecycle, normal Dark Forest grants, the
     CURRENT individual owner (required: no valid owner at revision 0 — a
     never-claimed row needs an ordinary explicit claim first; no retroactive
     claim), the pinned revision fence, the full handoff compare, AND the
     injected normal Canvas operation authorizer (in addition to DF grants;
     DF `Manage` is NOT the Canvas permission; absent/failing => deny);
  6. execute the participant INSIDE this transaction:
       True  -> commit (a commit FAILURE after the effect is outcome-unknown:
               quarantined, never raised raw, never blind-resent);
       False -> rollback (cancel);
       RemoteOutcomeUnknown -> rollback + quarantine (never blind resend);
       any other error -> rollback + cancel.
     NO participant => deny. There is no guard-then-unlocked-call path and no
     unfenced effect.

PARTICIPANT HONESTY: the participant is a fenced, COOPERATIVE, SYNCHRONOUS
callback. It may persist Dark Forest-side effects through the same locked
transaction. It must NOT perform network I/O or block on external/session
locks inside the transaction (no network inside the transaction). Arbitrary
external, uncooperative effects are out of scope: they are never claimed
atomic, and unknown outcomes are fail-closed quarantined. Rollback failures
never mask a primary denial (they are contained); they are recorded as
containment notes, not as the decision.

DISCLOSURE: owner/claim details are revealed ONLY to actors holding the Read
grant in the canonical workspace (rewrite §3: unauthorized => Unavailable
without identifying the owner). Hidden/unknown/malformed targets disclose
nothing. read -> mutation confusion is denied at both boundaries;
unknown/malformed commands fail closed; payload never overrides
identity/scope. This module is an ISOLATED REFERENCE, not a deployed
integration; receipts here are process-local audit only and imply no durable
external receipt or delivery.
"""

from __future__ import annotations

from typing import Callable, Optional, Protocol

from agent_canvas.canvas_contract import (
    GRANT_READ,
    REQUIRED_GRANTS,
    CanvasOperationAuthorizer,
    CommandTarget,
    DecisionCode,
    GuardDecision,
    GuardedFacts,
    GuardedHandoff,
    RemoteOutcomeUnknown,
    is_protected_op,
    is_read_op,
)
from agent_canvas.identity import (
    DENIAL_EXPIRED,
    DENIAL_INACTIVE_SESSION,
    DENIAL_INVALID_SESSION,
    DENIAL_MALFORMED_PRINCIPAL,
    DENIAL_MISSING_REF,
    DENIAL_NO_FINITE_EXPIRY,
    DENIAL_NO_SUBJECT,
    DENIAL_NON_INDIVIDUAL,
    DENIAL_RESOLVER_ERROR,
    DENIAL_UNKNOWN_BINDING,
    IndividualIdentityPolicy,
)

MAX_COMMAND_ID_LEN = 128
MAX_CONVERSATION_ID_LEN = 256


class GuardTransaction(Protocol):
    """One locked guard transaction. The conversation row lock (and the
    membership row locks) are held until commit()/rollback(). Implementations
    must raise (not swallow) on setup/commit/rollback errors; the guard
    contains them."""

    def lock_conversation(self, conversation_id: str) -> Optional[dict]:
        """SELECT ... FOR UPDATE; dict keys: conversation_id, forest_id,
        workspace_id, status, archived, hidden, owner_id, claim_rev.
        Malformed rows raise."""
        ...

    def lock_membership(self, forest_id: str, actor_id: str, workspace_id: str) -> set:
        """Lock membership rows (FOR SHARE/UPDATE) and return grant labels."""
        ...

    def execute(self, sql: str, params: tuple) -> None:
        """Participant-side write through the SAME locked transaction."""
        ...

    def commit(self) -> None: ...

    def rollback(self) -> None: ...


class GuardStore(Protocol):
    def transaction(self) -> GuardTransaction: ...


_DENIAL_TO_CODE = {
    DENIAL_MISSING_REF: DecisionCode.DENY_UNAUTHENTICATED,
    DENIAL_RESOLVER_ERROR: DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
    DENIAL_MALFORMED_PRINCIPAL: DecisionCode.DENY_NON_INDIVIDUAL,
    DENIAL_INACTIVE_SESSION: DecisionCode.DENY_SESSION_REVOKED,
    DENIAL_NON_INDIVIDUAL: DecisionCode.DENY_NON_INDIVIDUAL,
    DENIAL_NO_SUBJECT: DecisionCode.DENY_NON_INDIVIDUAL,
    DENIAL_NO_FINITE_EXPIRY: DecisionCode.DENY_NON_INDIVIDUAL,
    DENIAL_EXPIRED: DecisionCode.DENY_SESSION_REVOKED,
    DENIAL_INVALID_SESSION: DecisionCode.DENY_NON_INDIVIDUAL,
    DENIAL_UNKNOWN_BINDING: DecisionCode.DENY_UNKNOWN_BINDING,
}


def validate_command_shape(target: CommandTarget, require_pin: bool) -> Optional[str]:
    """Return a reason string when the command shape is malformed."""
    if not isinstance(target.conversation_id, str) or not (
        0 < len(target.conversation_id.strip()) <= MAX_CONVERSATION_ID_LEN
    ):
        return "malformed conversation_id"
    cid = target.command_id
    if require_pin:
        if not isinstance(cid, str) or not (0 < len(cid.strip()) <= MAX_COMMAND_ID_LEN):
            return "malformed command_id"
        pin = target.pinned_rev
        if isinstance(pin, bool) or not isinstance(pin, int) or pin < 0:
            return "pinned_rev must be a nonnegative integer (not bool/None)"
    return None


def _validate_row(row: dict) -> Optional[str]:
    """Reject malformed authoritative rows (fail closed, no disclosure)."""
    required = (
        "conversation_id",
        "forest_id",
        "workspace_id",
        "status",
        "archived",
        "hidden",
        "owner_id",
        "claim_rev",
    )
    for key in required:
        if key not in row:
            return f"row missing {key}"
    for key in ("conversation_id", "forest_id", "workspace_id", "status"):
        if not isinstance(row[key], str) or not row[key].strip():
            return f"row field {key} malformed"
    for key in ("archived", "hidden"):
        if not isinstance(row[key], bool):
            return f"row flag {key} malformed"
    rev = row["claim_rev"]
    if isinstance(rev, bool) or not isinstance(rev, int) or rev < 0:
        return "row claim_rev malformed"
    owner = row["owner_id"]
    if owner is not None and (not isinstance(owner, str) or not owner.strip()):
        return "row owner_id malformed"
    return None


def _safe_rollback(tx) -> None:
    """Rollback that can never mask a primary denial/lock error."""
    try:
        tx.rollback()
    except Exception:
        pass


class OwnershipGuard:
    def __init__(
        self,
        store: GuardStore,
        identity: IndividualIdentityPolicy,
        canvas_authorizer: Optional[CanvasOperationAuthorizer] = None,
        clock: Callable[[], int] = lambda: 0,
    ) -> None:
        if store is None or identity is None:
            raise ValueError("guard requires a store and a server-verified identity policy")
        self._store = store
        self._identity = identity
        # Optional by construction so reads work without it, BUT protected
        # mutations DENY when it is absent (fail closed, no fabricated policy).
        self._canvas_authorizer = canvas_authorizer
        self._clock = clock

    # ------------------------------------------------------------------ reads

    def authorize_read(self, session_ref: object, target: CommandTarget) -> GuardDecision:
        """Authorized read. Grants only; non-owners get READ_ONLY (read-only UI).
        Authorized views are preserved for everyone with the Read grant."""
        if not is_read_op(target.operation):
            return GuardDecision(
                code=DecisionCode.DENY_OPERATION_CONFLICT,
                reason="read path refused non-read operation",
            )
        return self._run(session_ref, target, participant=None,
                         expected_handoff=None, payload=None)

    # ------------------------------------------------- acceptance (fence only)

    def accept_mutation(self, session_ref: object, target: CommandTarget) -> tuple:
        """Guard-accept a protected command INSIDE a locked transaction.

        Returns (decision, handoff|None). Acceptance records the fence only;
        it performs NO effect and creates NO claim (no retroactive claim).
        """
        if is_read_op(target.operation):
            return (
                GuardDecision(
                    code=DecisionCode.DENY_OPERATION_CONFLICT,
                    reason="mutation path refused read operation",
                ),
                None,
            )
        if not is_protected_op(target.operation):
            return (
                GuardDecision(
                    code=DecisionCode.DENY_UNKNOWN_OPERATION,
                    reason="unknown operation fails closed",
                ),
                None,
            )
        malformed = validate_command_shape(target, require_pin=True)
        if malformed:
            return (
                GuardDecision(code=DecisionCode.DENY_MALFORMED_COMMAND, reason=malformed),
                None,
            )
        decision = self._run(session_ref, target, participant=None,
                             expected_handoff=None, payload=None)
        handoff = decision.details.get("handoff") if decision.allowed else None
        return decision, handoff

    # ------------------------------------------------- FINAL guarded effect

    def execute_final(
        self,
        session_ref: object,
        target: CommandTarget,
        handoff: GuardedHandoff,
        participant: Optional[Callable[[GuardedFacts], bool]],
        payload: Optional[dict] = None,
    ) -> GuardDecision:
        """Re-run the FULL guard under a fresh lock and execute the participant
        INSIDE that same locked transaction. No participant => deny."""
        if not is_protected_op(target.operation) or not is_protected_op(handoff.operation):
            return GuardDecision(
                code=DecisionCode.DENY_OPERATION_CONFLICT,
                reason="final effect requires a protected operation on both target and handoff",
            )
        if target.operation is not handoff.operation:
            return GuardDecision(
                code=DecisionCode.DENY_OPERATION_CONFLICT,
                reason="operation mismatch between target and handoff",
            )
        if participant is None:
            return GuardDecision(
                code=DecisionCode.DENY_REMOTE_UNSAFE,
                reason="no fenced participant wired; fail closed",
            )
        malformed = validate_command_shape(target, require_pin=True)
        if malformed:
            return GuardDecision(code=DecisionCode.DENY_MALFORMED_COMMAND, reason=malformed)
        return self._run(session_ref, target, participant=participant,
                         expected_handoff=handoff, payload=payload)

    # ------------------------------------------------------------- internals

    def _run(
        self,
        session_ref: object,
        target: CommandTarget,
        participant,
        expected_handoff: Optional[GuardedHandoff],
        payload: Optional[dict],
    ) -> GuardDecision:
        tx = None
        finished = False
        try:
            try:
                tx = self._store.transaction()
            except Exception:
                return GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    reason="guard store transaction unavailable",
                )

            # 1) row lock FIRST (may raise: fail closed, contained below).
            try:
                row = tx.lock_conversation(target.conversation_id)
            except Exception:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    conversation_id=target.conversation_id,
                    reason="row lock unavailable",
                )
            if row is None:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_TARGET_UNRESOLVED,
                    conversation_id=target.conversation_id,
                    reason="unknown conversation target",
                )
            malformed_row = _validate_row(row)
            if malformed_row:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    conversation_id=target.conversation_id,
                    reason=f"malformed authoritative row: {malformed_row}",
                )

            # 2) live individual identity/session resolved under the lock.
            resolution = self._identity.resolve(session_ref)
            if not resolution.ok:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=_DENIAL_TO_CODE.get(resolution.denial, DecisionCode.DENY_UNAUTHENTICATED),
                    conversation_id=target.conversation_id,
                    reason=f"identity denied: {resolution.denial}",
                )

            # 3) canonical scope; caller hints must agree (ambiguity denies).
            forest_id = row["forest_id"]
            workspace_id = row["workspace_id"]
            if target.expected_forest_id is not None and target.expected_forest_id != forest_id:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_TARGET_UNRESOLVED,
                    conversation_id=target.conversation_id,
                    reason="ambiguous target: caller forest hint disagrees",
                )
            if target.expected_workspace_id is not None and target.expected_workspace_id != workspace_id:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_TARGET_UNRESOLVED,
                    conversation_id=target.conversation_id,
                    reason="ambiguous target: caller workspace hint disagrees",
                )

            # 4) membership rows locked — this MAY WAIT. Then authenticate
            # AGAIN: same session id, subject, actor and generation, still
            # unexpired, immediately before execution.
            try:
                grants = tx.lock_membership(forest_id, resolution.actor_id, workspace_id)
            except Exception:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    conversation_id=target.conversation_id,
                    reason="membership lock unavailable",
                )
            recheck = self._identity.resolve(session_ref)
            if (
                not recheck.ok
                or recheck.subject != resolution.subject
                or recheck.actor_id != resolution.actor_id
                or recheck.session_id != resolution.session_id
                or recheck.generation != resolution.generation
            ):
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_SESSION_ROTATED,
                    conversation_id=target.conversation_id,
                    reason="session changed while awaiting the membership lock (re-authenticate failed)",
                )

            # handoff comparison (final effect): full fence, under the lock.
            if expected_handoff is not None:
                h = expected_handoff
                if (
                    h.conversation_id != target.conversation_id
                    or h.command_id != target.command_id
                    or h.operation is not target.operation
                    or h.actor_id != recheck.actor_id
                    or h.subject != recheck.subject
                    or h.session_id != recheck.session_id
                    or h.generation != recheck.generation
                    or h.forest_id != forest_id
                    or h.workspace_id != workspace_id
                ):
                    _safe_rollback(tx)
                    finished = True
                    return GuardDecision(
                        code=DecisionCode.DENY_SESSION_ROTATED,
                        conversation_id=target.conversation_id,
                        reason="handoff fence stale (identity/session/scope/command changed)",
                    )
                if h.pinned_rev != row["claim_rev"]:
                    _safe_rollback(tx)
                    finished = True
                    return GuardDecision(
                        code=DecisionCode.DENY_STALE_REVISION,
                        conversation_id=target.conversation_id,
                        reason="handoff revision stale (release/reclaim/ABA)",
                    )

            owner_id = row["owner_id"]
            claim_rev = row["claim_rev"]

            # disclosure control: owner/claim facts only for Read-granted actors.
            disclose = GRANT_READ in grants

            def facts_visible() -> dict:
                base = {"conversation_id": target.conversation_id}
                if disclose:
                    base.update(
                        forest_id=forest_id,
                        workspace_id=workspace_id,
                        observed_owner=owner_id,
                        observed_rev=claim_rev,
                    )
                return base

            # 5) hidden rows: Unavailable, no owner/scope disclosure.
            if row["hidden"]:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_LIFECYCLE,
                    conversation_id=target.conversation_id,
                    reason="unavailable",
                )

            required = REQUIRED_GRANTS.get(target.operation, frozenset())
            if is_read_op(target.operation):
                required = frozenset({GRANT_READ})
            if not required.issubset(grants):
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_NO_GRANT,
                    reason="missing normal grant",
                    **facts_visible(),
                )

            if is_read_op(target.operation):
                code = DecisionCode.ALLOWED if owner_id == recheck.actor_id else DecisionCode.READ_ONLY
                try:
                    tx.commit()
                except Exception:
                    finished = True
                    return GuardDecision(
                        code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                        reason="read transaction commit failed",
                    )
                finished = True
                return GuardDecision(code=code, reason="authorized read", **facts_visible())

            # archived rows deny protected Canvas operations (explicit release
            # belongs to the Dark Forest claim algebra, not this path).
            if row["archived"]:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_LIFECYCLE,
                    reason="archived conversation",
                    **facts_visible(),
                )

            # CURRENT individual owner is REQUIRED (docs §2b). There is no
            # valid owner at revision 0: a never-claimed row must receive an
            # ordinary explicit claim first (no retroactive claim here).
            if owner_id is None:
                _safe_rollback(tx)
                finished = True
                reason = (
                    "conversation was never claimed; an ordinary explicit claim "
                    "is required first (no retroactive claim)"
                    if claim_rev == 0
                    else "claim was released; a fresh claim is required"
                )
                return GuardDecision(
                    code=DecisionCode.DENY_NOT_OWNER,
                    reason=reason,
                    **facts_visible(),
                )
            if owner_id != recheck.actor_id:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_NOT_OWNER,
                    reason="conversation is owned by another actor",
                    **facts_visible(),
                )

            # revision fence (ABA-safe). A stale pin never proceeds.
            if target.pinned_rev != claim_rev:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_STALE_REVISION,
                    reason="pinned claim revision is stale",
                    **facts_visible(),
                )

            # normal CANVAS operation-specific authorization, IN ADDITION to
            # DF grants/ownership. Absent or failing => deny (no fabricated
            # policy; DF Manage is not the Canvas permission). Local, trusted,
            # synchronous; no network inside the transaction.
            if self._canvas_authorizer is None:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_CANVAS_OPERATION,
                    reason="no Canvas operation authorizer wired; fail closed",
                    **facts_visible(),
                )
            op_facts = {
                "operation": target.operation.value,
                "conversation_id": target.conversation_id,
                "forest_id": forest_id,
                "workspace_id": workspace_id,
                "actor_id": recheck.actor_id,
                "subject": recheck.subject,
                "session_id": recheck.session_id,
                "generation": recheck.generation,
                "command_id": target.command_id,
                "pinned_rev": claim_rev,
            }
            try:
                canvas_ok = self._canvas_authorizer.check(op_facts)
            except Exception:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_CANVAS_OPERATION,
                    reason="Canvas operation authorizer failed; fail closed",
                    **facts_visible(),
                )
            if canvas_ok is not True:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_CANVAS_OPERATION,
                    reason="Canvas operation authorization denied",
                    **facts_visible(),
                )

            # all checks passed: participant runs INSIDE this locked transaction.
            handoff = GuardedHandoff(
                conversation_id=target.conversation_id,
                forest_id=forest_id,
                workspace_id=workspace_id,
                actor_id=recheck.actor_id,
                subject=recheck.subject,
                session_id=recheck.session_id,
                generation=recheck.generation,
                command_id=target.command_id,
                operation=target.operation,
                pinned_rev=claim_rev,
                accepted_at=self._clock(),
            )
            if participant is None:
                # acceptance-only path: fence recorded, nothing committed.
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.ALLOWED,
                    reason="accepted with fence (no effect at acceptance)",
                    details={"actor_id": recheck.actor_id, "handoff": handoff},
                    **facts_visible(),
                )

            guard_facts = GuardedFacts(
                handoff=handoff,
                transaction=tx,
                payload=dict(payload) if isinstance(payload, dict) else {},
            )
            try:
                result = participant(guard_facts)
            except RemoteOutcomeUnknown:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_REMOTE_UNSAFE,
                    reason="remote outcome unknown; quarantined, never blind-resent",
                    details={"outcome": "unknown", "quarantined": True},
                    **facts_visible(),
                )
            except Exception:
                _safe_rollback(tx)
                finished = True
                return GuardDecision(
                    code=DecisionCode.DENY_REMOTE_UNSAFE,
                    reason="participant error inside locked effect; cancelled",
                    details={"outcome": "error"},
                    **facts_visible(),
                )
            if result is True:
                try:
                    tx.commit()
                except Exception:
                    # commit failed AFTER the effect: outcome unknown.
                    # Fail closed: quarantine, never raise raw, never resend.
                    finished = True
                    return GuardDecision(
                        code=DecisionCode.DENY_REMOTE_UNSAFE,
                        reason="commit failed after effect; outcome unknown; quarantined",
                        details={"outcome": "unknown", "quarantined": True},
                        **facts_visible(),
                    )
                finished = True
                return GuardDecision(
                    code=DecisionCode.ALLOWED,
                    reason="effect committed under the same lock",
                    details={"actor_id": recheck.actor_id, "handoff": handoff},
                    **facts_visible(),
                )
            _safe_rollback(tx)
            finished = True
            return GuardDecision(
                code=DecisionCode.CANCELLED_QUEUED,
                reason="participant declined inside locked effect",
                details={"actor_id": recheck.actor_id},
                **facts_visible(),
            )
        finally:
            if tx is not None and not finished:
                _safe_rollback(tx)
