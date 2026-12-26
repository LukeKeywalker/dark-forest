"""Read-only UI advisor + authoritative mutation boundary.

READ advisor: every Canvas read is adjudicated by the guard; non-owners get
READ_ONLY so the UI renders read-only. Reads never create claims, never
require the Canvas operation authorizer, and never enter mutation paths.

MUTATION boundary (single path for direct writes/controls, queued retries):

* `accept_mutation` validates the command shape (protected op only, REQUIRED
  nonnegative-integer pin, bounded ids), freezes a deep copy of the payload
  (no caller aliasing), then RESERVES a queue slot in state `accepting`
  (atomically with the duplicate check under the queue lock). The slot
  transitions to `queued` ONLY after full validation (guard acceptance +
  handoff ready). A concurrent dispatch can never observe or act on a
  partially-accepted command.
* `dispatch` acts only on state `queued` items; it marks them `dispatching`
  under the queue lock (so a concurrent dispatch of the same id can never
  run the effect twice), then re-runs the FULL guard under a fresh lock at
  final effect and executes the injected synchronous participant INSIDE that
  same locked transaction (see ownership_guard.execute_final). No participant
  => deny. Unknown outcomes are quarantined (never blind-resent);
  declines/errors cancel the item.
* Settling is atomic under the queue lock: settle + REMOVE from the queue +
  tombstone write happen together. Settled records are NOT retained in the
  queue forever; the queue holds only live (accepting/queued/dispatching)
  items.
* Identity/session: the resolver is re-run under the lock at dispatch (twice:
  pre- and post-membership-lock); actor, subject, session id AND generation
  must match the acceptance fence. An identity switch or generation rotation
  between acceptance and dispatch makes the queued work stale => cancelled,
  even for the same actor.
* Retry is explicit: a NEW command id with the CURRENT observed revision.
  Replay of a settled/denied/cancelled/quarantined command id denies
  (DENY_DUPLICATE_COMMAND).

REPLAY PROTECTION (explicitly process-local): queue + tombstones live in
THIS process only. They are not durable and imply no external receipt or
delivery; the real durable sink remains BLOCKED. The tombstone fence NEVER
evicts — settled AND quarantined (unknown-outcome) command ids both stay
non-replayable for the process lifetime, because an evicted success would
allow a double-apply replay. Capacity is bounded and fail-closed: when the
fence fills, the advisor refuses further accepts (it reserves fence capacity
for in-flight work so every accepted command can always be tombstoned when
it settles). TRADEOFF until a durable receipt sink exists: bounded capacity
trades availability (new accepts denied when full) for the guarantee that no
command id can ever become replayable.

PARTICIPANT HONESTY: the participant is a fenced, cooperative, synchronous
callback executing inside the guard's locked transaction. It must not do
network I/O or block on external/session locks there. Arbitrary external
effects are never claimed atomic.
"""

from __future__ import annotations

import hashlib
import threading
from dataclasses import dataclass
from typing import Callable, Optional, Protocol

from agent_canvas.canvas_contract import (
    CommandTarget,
    DecisionCode,
    GuardDecision,
    GuardedHandoff,
    is_protected_op,
    is_read_op,
)
from agent_canvas.ownership_guard import (
    MAX_COMMAND_ID_LEN,
    OwnershipGuard,
    validate_command_shape,
)


class ReceiptSink(Protocol):
    """Process-local audit sink for guard decisions. Injected; never fabricated.

    Records are in-process only: they manufacture NO durable claim and imply
    NO external delivery or durable receipt.
    """

    def record(self, decision: GuardDecision, handoff: Optional[GuardedHandoff]) -> None: ...


class InMemoryReceiptSink:
    """Synthetic bounded receipt sink for isolated tests (audit only)."""

    def __init__(self, limit: int = 1024) -> None:
        self._limit = limit
        self.records: list = []

    def record(self, decision: GuardDecision, handoff: Optional[GuardedHandoff]) -> None:
        self.records.append((decision, handoff))
        if len(self.records) > self._limit:
            del self.records[: len(self.records) - self._limit]


def _fingerprint(obj) -> str:
    """Stable content fingerprint (order-insensitive for mappings)."""
    def canon(o):
        if isinstance(o, dict):
            return "{" + ",".join(
                sorted(f"{canon(k)}:{canon(v)}" for k, v in o.items())
            ) + "}"
        if isinstance(o, (list, tuple)):
            return "[" + ",".join(canon(x) for x in o) + "]"
        if isinstance(o, (set, frozenset)):
            return "{" + ",".join(sorted(repr(x) for x in o)) + "}"
        return repr(o)

    return hashlib.sha256(canon(obj).encode("utf-8")).hexdigest()


def _deep_copy(obj):
    if isinstance(obj, dict):
        return {k: _deep_copy(v) for k, v in obj.items()}
    if isinstance(obj, list):
        return [_deep_copy(v) for v in obj]
    if isinstance(obj, tuple):
        return tuple(_deep_copy(v) for v in obj)
    if isinstance(obj, (set, frozenset)):
        return type(obj)(_deep_copy(v) for v in obj)
    return obj


# queue item states: accepting -> queued -> dispatching -> settled/cancelled/quarantined
# (settled/cancelled/quarantined items are REMOVED from the queue and tombstoned)
LIVE_STATES = ("accepting", "queued", "dispatching")


@dataclass
class QueuedCommand:
    target: CommandTarget
    handoff: Optional[GuardedHandoff]
    payload: dict
    fingerprint: str
    state: str = "accepting"
    accepted_at: int = 0


class _Tombstones:
    """Replay fence. Process-local ONLY (explicitly not durable).

    NEVER evicts: BOTH settled/cancelled ids (an evicted success would allow
    a double-apply replay) AND quarantined unknown-outcome ids stay
    non-replayable for the process lifetime. Bounded capacity with
    fail-closed exhaustion: once full, `exhausted` is set and callers must
    refuse further work. The advisor reserves capacity for in-flight items
    at acceptance so every accepted command can be tombstoned when it
    settles (tradeoff documented in the module docstring until a durable
    receipt sink exists).
    """

    def __init__(self, capacity: int) -> None:
        self._capacity = max(1, capacity)
        self._ids: dict = {}
        self.exhausted = False

    def remaining(self) -> int:
        return max(0, self._capacity - len(self._ids))

    def add(self, command_id: str, outcome: str) -> bool:
        """Record an outcome. Never evicts. Returns False (and sets
        `exhausted`) when bounded capacity is full — fail closed."""
        if command_id in self._ids:
            self._ids[command_id] = outcome
            return True
        if len(self._ids) >= self._capacity:
            self.exhausted = True
            return False
        self._ids[command_id] = outcome
        return True

    def contains(self, command_id: str) -> bool:
        return command_id in self._ids


class CanvasMutationAdvisor:
    def __init__(
        self,
        guard: OwnershipGuard,
        receipt_sink: ReceiptSink,
        queue_limit: int = 256,
        tombstone_limit: int = 1024,
        clock: Callable[[], int] = lambda: 0,
    ) -> None:
        self._guard = guard
        self._sink = receipt_sink
        self._queue_limit = max(1, queue_limit)
        # tombstone_limit is the NEVER-EVICT replay-fence capacity
        self._tombstones = _Tombstones(tombstone_limit)
        self._clock = clock
        self._lock = threading.Lock()
        self._queue: list = []  # QueuedCommand, guarded by self._lock

    # ------------------------------------------------------------ read advice

    def allow_read_request(self, session_ref: object, target: CommandTarget) -> GuardDecision:
        if not is_read_op(target.operation):
            decision = GuardDecision(
                code=DecisionCode.DENY_OPERATION_CONFLICT,
                reason="read advisor refused non-read operation",
            )
            self._sink.record(decision, None)
            return decision
        decision = self._guard.authorize_read(session_ref, target)
        self._sink.record(decision, None)
        return decision

    # ------------------------------------------------------- mutation boundary

    def accept_mutation(
        self,
        session_ref: object,
        target: CommandTarget,
        payload: Optional[dict] = None,
    ) -> GuardDecision:
        # shape validation BEFORE any store interaction (malformed => closed)
        if is_read_op(target.operation):
            decision = GuardDecision(
                code=DecisionCode.DENY_OPERATION_CONFLICT,
                reason="mutation boundary refused read operation",
            )
            self._sink.record(decision, None)
            return decision
        if not is_protected_op(target.operation):
            decision = GuardDecision(
                code=DecisionCode.DENY_UNKNOWN_OPERATION,
                reason="unknown operation fails closed",
            )
            self._sink.record(decision, None)
            return decision
        malformed = validate_command_shape(target, require_pin=True)
        if malformed:
            decision = GuardDecision(code=DecisionCode.DENY_MALFORMED_COMMAND, reason=malformed)
            self._sink.record(decision, None)
            return decision

        frozen_payload = _deep_copy(payload) if isinstance(payload, dict) else {}
        fingerprint = _fingerprint(frozen_payload)

        with self._lock:
            # duplicate check FIRST (a known id is always reported as replay,
            # even when the fence is exhausted)
            if self._tombstones.contains(target.command_id) or any(
                q.target.command_id == target.command_id for q in self._queue
            ):
                decision = GuardDecision(
                    code=DecisionCode.DENY_DUPLICATE_COMMAND,
                    conversation_id=target.conversation_id,
                    reason="command id already settled/queued (replay or duplicate)",
                )
                self._sink.record(decision, None)
                return decision
            # bounded fail-closed: replay fence full
            if self._tombstones.exhausted:
                decision = GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    conversation_id=target.conversation_id,
                    reason="replay fence capacity exhausted (never-evict, process-local); "
                           "fail closed until a durable receipt sink exists",
                )
                self._sink.record(decision, None)
                return decision
            # reserve fence capacity for in-flight work: every queued item
            # (including this one) must be tombstonable when it settles
            if self._tombstones.remaining() < len(self._queue) + 1:
                decision = GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    conversation_id=target.conversation_id,
                    reason="replay fence capacity reserved for in-flight work; fail closed",
                )
                self._sink.record(decision, None)
                return decision
            if len(self._queue) >= self._queue_limit:
                decision = GuardDecision(
                    code=DecisionCode.DENY_AUTHORITY_UNAVAILABLE,
                    conversation_id=target.conversation_id,
                    reason="mutation queue at capacity; command not accepted",
                )
                self._sink.record(decision, None)
                return decision
            item = QueuedCommand(
                target=target,
                handoff=None,
                payload=frozen_payload,
                fingerprint=fingerprint,
                state="accepting",  # NOT yet dispatchable
                accepted_at=self._clock(),
            )
            self._queue.append(item)

        decision, handoff = self._guard.accept_mutation(session_ref, target)

        with self._lock:
            if item.state == "accepting":
                if decision.allowed and handoff is not None:
                    item.handoff = handoff
                    item.state = "queued"  # full validation complete
                else:
                    # denial: release the reserved slot
                    try:
                        self._queue.remove(item)
                    except ValueError:
                        pass
            # else: concurrently cancelled by cancel_all — slot already dead
        self._sink.record(decision, handoff)
        return decision

    def dispatch(
        self,
        session_ref: object,
        command_id: str,
        participant: Optional[Callable],
    ) -> GuardDecision:
        """Final-effect dispatch. Participant runs INSIDE the locked guard
        transaction. No participant => deny (item left untouched)."""
        if not isinstance(command_id, str) or not (
            0 < len(command_id.strip()) <= MAX_COMMAND_ID_LEN
        ):
            decision = GuardDecision(
                code=DecisionCode.DENY_MALFORMED_COMMAND, reason="malformed command_id"
            )
            self._sink.record(decision, None)
            return decision
        if participant is None:
            decision = GuardDecision(
                code=DecisionCode.DENY_REMOTE_UNSAFE,
                reason="no fenced participant wired; fail closed",
            )
            self._sink.record(decision, None)
            return decision

        with self._lock:
            item = next(
                (q for q in self._queue if q.target.command_id == command_id), None
            )
            if item is None or item.state != "queued":
                # covering accepting (not yet validated) and in-flight ids
                decision = GuardDecision(
                    code=DecisionCode.DENY_TARGET_UNRESOLVED,
                    reason="unknown or non-queued command",
                )
                self._sink.record(decision, None)
                return decision
            # mark in-flight UNDER the queue lock so a concurrent dispatch of
            # the same command can never run the effect twice
            item.state = "dispatching"

        target = item.target
        handoff = item.handoff
        if handoff is None:  # unreachable for queued items; defensive
            self._settle(command_id, item, "cancelled")
            decision = GuardDecision(
                code=DecisionCode.CANCELLED_QUEUED,
                reason="queued command lost its fence",
            )
            self._sink.record(decision, None)
            return decision

        decision = self._guard.execute_final(
            session_ref, target, handoff, participant, payload=item.payload
        )

        details = decision.details or {}
        if decision.code is DecisionCode.ALLOWED:
            outcome = "settled"
        elif details.get("quarantined") or details.get("outcome") == "unknown":
            outcome = "quarantined"
        else:
            outcome = "cancelled"
            if decision.code not in (DecisionCode.CANCELLED_QUEUED,):
                # wrap non-cancel denials as cancelled queued work
                decision = GuardDecision(
                    code=DecisionCode.CANCELLED_QUEUED,
                    conversation_id=decision.conversation_id,
                    forest_id=decision.forest_id,
                    workspace_id=decision.workspace_id,
                    observed_owner=decision.observed_owner,
                    observed_rev=decision.observed_rev,
                    reason=f"queued work cancelled at final effect: {decision.code.value}",
                    details={"underlying": decision.code.value, "reason": decision.reason},
                )
        # settle + remove + tombstone ATOMICALLY under the queue lock
        self._settle(command_id, item, outcome)
        self._sink.record(decision, handoff)
        return decision

    def _settle(self, command_id: str, item: QueuedCommand, state: str) -> None:
        """Atomic settle: state, queue removal and tombstone under one lock.
        The fence never evicts; if capacity were somehow full, `add` sets
        `exhausted` and all further accepts fail closed."""
        with self._lock:
            try:
                self._queue.remove(item)
            except ValueError:
                pass
            item.state = state
            self._tombstones.add(command_id, state)

    # ------------------------------------------------------------- queue view

    def pending_count(self) -> int:
        with self._lock:
            return sum(1 for q in self._queue if q.state == "queued")

    def cancel_all(self) -> int:
        """Cancel live items. Cancelled queued items are removed and
        tombstoned under the lock; accepting items are marked and their
        accepting thread releases the slot."""
        with self._lock:
            n = 0
            doomed: list = []
            for q in self._queue:
                if q.state == "queued":
                    q.state = "cancelled"
                    n += 1
                    doomed.append(q)  # removed + tombstoned now
                elif q.state == "accepting":
                    # marked dead; the accepting thread releases the slot
                    q.state = "cancelled"
                    n += 1
            for q in doomed:
                try:
                    self._queue.remove(q)
                except ValueError:
                    pass
                self._tombstones.add(q.target.command_id, "cancelled")
            return n
