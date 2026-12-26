"""Isolated synthetic tests for the Canvas ownership guard (N2).

Mock-contract tests against an in-memory synthetic store and a fake DB-API
for the PostgreSQL adapter's SQL shape. NO PostgreSQL, Docker, network,
Canvas runtime or openhands imports. These tests do NOT satisfy the
Canvas-side enforcement evidence; they pin the guard contract only.

Run in the bounded slot:
  env -i PATH=/usr/bin:/bin timeout 120 python3 -B -m unittest \
      discover -s integrations/agent-canvas/tests -v
"""

from __future__ import annotations

import threading
import unittest

import bootstrap  # noqa: F401

bootstrap.load()

from agent_canvas.canvas_contract import (  # noqa: E402
    CommandTarget,
    DecisionCode,
    OperationKind,
    RemoteOutcomeUnknown,
    is_protected_op,
)
from agent_canvas.identity import (  # noqa: E402
    BindingRegistry,
    IndividualIdentityPolicy,
    PrincipalKind,
    ServerVerifiedPrincipal,
)
from agent_canvas.mutation_boundary import (  # noqa: E402
    CanvasMutationAdvisor,
    InMemoryReceiptSink,
)
from agent_canvas.ownership_guard import OwnershipGuard  # noqa: E402
from agent_canvas.pg_store import CanvasGuardSql, PostgresGuardStore  # noqa: E402

# ---------------------------------------------------------------- fixtures

FOREST = "forest-alpha"
WS = "ws-main"
CONV = "conv-1"
ANACONDA = "ana"
BEN = "ben"
TEAMMATE = "teal"

PROTECTED_OPS = [
    OperationKind.SEND_MESSAGE,
    OperationKind.EDIT_MESSAGE,
    OperationKind.INTERRUPT,
    OperationKind.RESUME,
    OperationKind.PAUSE,
    OperationKind.START,
    OperationKind.RESPOND_CONFIRMATION,
    OperationKind.ANSWER_ASK_USER,
    OperationKind.DELETE,
    OperationKind.ARCHIVE,
    OperationKind.UPDATE_CONFIG,
    OperationKind.TRANSPORT_RUN,
    OperationKind.QUEUED_RETRY,
]


class FakeStore:
    """In-memory GuardStore with FOR-UPDATE-style lock serialization."""

    def __init__(self):
        self._lock = threading.Lock()
        self.conversations: dict = {}
        self.memberships: dict = {}
        self.fail_next = False
        self.commits = 0
        self.rollbacks = 0
        self.executed: list = []

    def add_conversation(self, cid, owner=None, rev=0, status="Growing",
                         archived=False, hidden=False, forest=FOREST, ws=WS):
        self.conversations[cid] = {
            "conversation_id": cid,
            "forest_id": forest,
            "workspace_id": ws,
            "status": status,
            "archived": archived,
            "hidden": hidden,
            "owner_id": owner,
            "claim_rev": rev,
        }

    def add_grants(self, actor, grants):
        self.memberships.setdefault((FOREST, actor, WS), set()).update(grants)

    def mutate_locked(self, fn):
        """Test-side mutation THROUGH the row lock (proves lock blocking).
        `fn` receives the STORED row (mutations apply) while the lock is held."""
        tx = self.transaction()
        tx.lock_conversation(CONV)  # acquire and hold the row lock
        fn(self.conversations[CONV])
        tx.commit()

    def claim(self, cid, actor):
        def _do(row):
            row["owner_id"] = actor
            row["claim_rev"] += 1
        self.mutate_locked(_do)

    def release(self, cid, actor):
        def _do(row):
            assert row["owner_id"] == actor
            row["owner_id"] = None
            row["claim_rev"] += 1
        self.mutate_locked(_do)

    def transaction(self):
        if self.fail_next:
            self.fail_next = False
            raise RuntimeError("synthetic authority outage")
        return FakeTx(self)


class FakeTx:
    def __init__(self, store):
        self._store = store
        self._held = False

    def lock_conversation(self, conversation_id):
        self._store._lock.acquire()
        self._held = True
        row = self._store.conversations.get(conversation_id)
        return dict(row) if row is not None else None

    def lock_membership(self, forest_id, actor_id, workspace_id):
        return set(self._store.memberships.get((forest_id, actor_id, workspace_id), set()))

    def execute(self, sql, params):
        self._store.executed.append((sql, params))

    def commit(self):
        self._store.commits += 1
        if self._held:
            self._held = False
            self._store._lock.release()

    def rollback(self):
        self._store.rollbacks += 1
        if self._held:
            self._held = False
            self._store._lock.release()


class FakeResolver:
    """Injected server-verified resolver of opaque session refs."""

    def __init__(self):
        self.principals: dict = {}

    def set(self, ref, principal):
        self.principals[ref] = principal

    def revoke(self, ref):
        self.principals.pop(ref, None)

    def rotate(self, ref, generation):
        p = self.principals[ref]
        self.principals[ref] = ServerVerifiedPrincipal(
            p.kind, p.subject, p.expires_at, p.session_id, generation
        )

    def switch_subject(self, ref, subject):
        p = self.principals[ref]
        self.principals[ref] = ServerVerifiedPrincipal(
            PrincipalKind.JWT_SUBJECT, subject, p.expires_at, p.session_id, p.generation
        )

    def resolve(self, ref):
        return self.principals.get(ref)


class SyntheticCanvasAuthorizer:
    """TEST-ONLY synthetic normal-Canvas operation authorizer.

    Explicitly NOT real policy: the deployment must inject the trusted
    authorizer; absent/failing means deny (see guard).
    """

    def __init__(self, result=True):
        self.result = result
        self.seen_facts: list = []

    def check(self, facts):
        self.seen_facts.append(facts)
        if isinstance(self.result, Exception):
            raise self.result
        return self.result


class FlakyResolver:
    """Resolver whose Nth call returns a different generation (re-auth test)."""

    def __init__(self, inner):
        self.inner = inner
        self.calls = 0

    def resolve(self, ref):
        self.calls += 1
        p = self.inner.resolve(ref)
        if p is not None and self.calls >= 2:
            return ServerVerifiedPrincipal(
                p.kind, p.subject, p.expires_at, p.session_id, (p.generation or 0) + 1
            )
        return p


class Stack:
    pass


def jwt(subject, session_id, generation=1, expires=2000.0):
    return ServerVerifiedPrincipal(
        PrincipalKind.JWT_SUBJECT, subject=subject, expires_at=expires,
        session_id=session_id, generation=generation,
    )


SESS_A = "sess-a"
SESS_B = "sess-b"
SESS_T = "sess-t"
ANA = SESS_A
BEN_REF = SESS_B
TEAL = SESS_T


def make_stack(queue_limit=256):
    s = Stack()
    s.store = FakeStore()
    s.store.add_conversation(CONV)
    s.store.add_grants(ANACONDA, {"Read", "Claim", "Manage"})
    s.store.add_grants(BEN, {"Read", "Claim", "Manage"})
    s.store.add_grants(TEAMMATE, {"Read"})
    s.resolver = FakeResolver()
    s.resolver.set(SESS_A, jwt("jwt:ana", "sess-a", 1))
    s.resolver.set(SESS_B, jwt("jwt:ben", "sess-b", 1))
    s.resolver.set(SESS_T, jwt("jwt:teal", "sess-t", 1))
    s.identity = IndividualIdentityPolicy(
        s.resolver,
        BindingRegistry({"jwt:ana": ANACONDA, "jwt:ben": BEN, "jwt:teal": TEAMMATE}),
        clock=lambda: 1000.0,
    )
    s.authorizer = SyntheticCanvasAuthorizer()
    s.guard = OwnershipGuard(s.store, s.identity, s.authorizer, clock=lambda: 7)
    s.sink = InMemoryReceiptSink()
    s.advisor = CanvasMutationAdvisor(s.guard, s.sink, queue_limit=queue_limit,
                                      clock=lambda: 11)
    return s


def target(op, cid=CONV, cmd="cmd-1", pin=None, forest=FOREST, ws=WS):
    return CommandTarget(
        conversation_id=cid, command_id=cmd, pinned_rev=pin,
        expected_forest_id=forest, expected_workspace_id=ws, operation=op,
    )


def ok_participant(facts):
    facts.transaction.execute("INSERT INTO synthetic_marker VALUES (%s)", (facts.handoff.command_id,))
    return True


def blocking_participant(gate, entered):
    def _p(facts):
        entered.set()
        gate.wait(5.0)
        return True
    return _p


# ------------------------------------------------- 1. identity / session

class TestIdentity(unittest.TestCase):
    def test_missing_ref_denied(self):
        s = make_stack()
        d, _h = s.guard.accept_mutation(None, target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_UNAUTHENTICATED)

    def test_unknown_ref_denied_as_revoked(self):
        s = make_stack()
        d, _h = s.guard.accept_mutation("ghost-ref", target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_SESSION_REVOKED)

    def _kind_denial(self, kind, subject=None):
        s = make_stack()
        s.resolver.set("ref-x", ServerVerifiedPrincipal(kind, subject=subject,
                                                         expires_at=2000.0,
                                                         session_id="sx", generation=1))
        d, _h = s.guard.accept_mutation("ref-x", target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_NON_INDIVIDUAL)

    def test_anonymous_denied(self):
        self._kind_denial(PrincipalKind.ANONYMOUS)

    def test_shared_bearer_denied(self):
        self._kind_denial(PrincipalKind.SESSION_API_KEY)

    def test_service_account_denied(self):
        self._kind_denial(PrincipalKind.INTERNAL)

    def test_unknown_kind_denied(self):
        self._kind_denial(PrincipalKind.UNKNOWN, subject=ANACONDA)

    def test_no_subject_denied(self):
        self._kind_denial(PrincipalKind.JWT_SUBJECT)

    def test_no_finite_expiry_denied(self):
        s = make_stack()
        s.resolver.set("ref-x", ServerVerifiedPrincipal(
            PrincipalKind.JWT_SUBJECT, subject="jwt:ana", expires_at=None,
            session_id="sx", generation=1))
        d, _h = s.guard.accept_mutation("ref-x", target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_NON_INDIVIDUAL)

    def test_expired_denied(self):
        s = make_stack()
        s.resolver.set("ref-x", jwt("jwt:ana", "sx", 1, expires=999.0))  # clock 1000
        d, _h = s.guard.accept_mutation("ref-x", target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_SESSION_REVOKED)

    def test_bad_generation_denied(self):
        for gen in (None, -1, True, "1"):
            s = make_stack()
            s.resolver.set("ref-x", ServerVerifiedPrincipal(
                PrincipalKind.JWT_SUBJECT, subject="jwt:ana", expires_at=2000.0,
                session_id="sx", generation=gen))
            d, _h = s.guard.accept_mutation("ref-x", target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
            self.assertEqual(d.code, DecisionCode.DENY_NON_INDIVIDUAL, f"gen={gen!r}")

    def test_unknown_binding_denied(self):
        s = make_stack()
        s.resolver.set("ref-x", jwt("jwt:stranger", "sx", 1))
        d, _h = s.guard.accept_mutation("ref-x", target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_UNKNOWN_BINDING)

    def test_user_constructed_principal_is_not_proof(self):
        # Negative control: a principal OBJECT passed as the session ref is
        # not resolvable by the server resolver => denied, never trusted.
        s = make_stack()
        fake_principal = jwt("jwt:ana", "sess-a", 1)
        d, _h = s.guard.accept_mutation(fake_principal, target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertFalse(d.allowed)

    def test_resolver_error_fails_closed(self):
        s = make_stack()

        class Boom:
            def resolve(self, ref):
                raise RuntimeError("resolver down")

        s.identity = IndividualIdentityPolicy(Boom(), BindingRegistry(), clock=lambda: 1000.0)
        s.guard = OwnershipGuard(s.store, s.identity)
        d, _h = s.guard.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_no_resolver_wired_construction_fails(self):
        with self.assertRaises(ValueError):
            IndividualIdentityPolicy(None, BindingRegistry())


# ------------------------------------------------- 2. reads

class TestReads(unittest.TestCase):
    def test_owner_read_allowed(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        d = s.advisor.allow_read_request(SESS_A, target(OperationKind.READ_VIEW))
        self.assertEqual(d.code, DecisionCode.ALLOWED)

    def test_teammate_read_readonly_with_disclosure(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        d = s.advisor.allow_read_request(SESS_T, target(OperationKind.READ_HISTORY))
        self.assertEqual(d.code, DecisionCode.READ_ONLY)
        self.assertTrue(d.read_only)
        self.assertEqual(d.observed_owner, ANACONDA)  # Read-granted: disclosure ok

    def test_read_without_grant_denied_without_owner_disclosure(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.resolver.set(SESS_T, jwt("jwt:nogrant", "sess-t", 1))  # binding -> nobody
        s.identity._bindings.add("jwt:nogrant", "ghost")
        d = s.advisor.allow_read_request(SESS_T, target(OperationKind.READ_VIEW))
        self.assertEqual(d.code, DecisionCode.DENY_NO_GRANT)
        self.assertIsNone(d.observed_owner)
        self.assertIsNone(d.forest_id)

    def test_hidden_row_denied_without_disclosure(self):
        s = make_stack()
        s.store.add_conversation(CONV, owner=ANACONDA, rev=3, hidden=True)
        d = s.advisor.allow_read_request(SESS_A, target(OperationKind.READ_VIEW))
        self.assertEqual(d.code, DecisionCode.DENY_LIFECYCLE)
        self.assertIsNone(d.observed_owner)

    def test_read_op_refused_by_mutation_boundary(self):
        s = make_stack()
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.READ_VIEW, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_OPERATION_CONFLICT)

    def test_protected_op_refused_by_read_advisor(self):
        s = make_stack()
        d = s.advisor.allow_read_request(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="c", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_OPERATION_CONFLICT)


# ------------------------------------------------- 3. ownership / fence

class TestOwnership(unittest.TestCase):
    def test_owner_write_and_dispatch(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)  # rev 1
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="c1", pin=1))
        self.assertTrue(d.allowed)
        d2 = s.advisor.dispatch(SESS_A, "c1", ok_participant)
        self.assertEqual(d2.code, DecisionCode.ALLOWED)
        self.assertEqual(s.store.executed, [("INSERT INTO synthetic_marker VALUES (%s)", ("c1",))])
        self.assertEqual(s.store.commits, 2)  # fixture claim commit + final effect commit

    def test_nonowner_denied_all_direct_control_paths(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        for i, op in enumerate(PROTECTED_OPS):
            d = s.advisor.accept_mutation(SESS_B, target(op, cmd=f"c{i}", pin=1))
            self.assertEqual(d.code, DecisionCode.DENY_NOT_OWNER, f"{op} must deny non-owner")
            self.assertEqual(d.observed_owner, ANACONDA)  # ben holds Read: ok to disclose

    def test_previously_released_row_denies_without_fresh_claim(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)   # rev 1
        s.store.release(CONV, ANACONDA)  # rev 2, owner None
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="c2", pin=2))
        self.assertEqual(d.code, DecisionCode.DENY_NOT_OWNER)  # old ownership not resurrected

    def test_never_claimed_row_requires_explicit_claim(self):
        # docs §2b: BOTH normal permissions AND current individual owner.
        # No valid owner at revision 0: deny until an ordinary explicit claim.
        s = make_stack()
        d = s.advisor.accept_mutation(SESS_B, target(OperationKind.SEND_MESSAGE, cmd="c3", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_NOT_OWNER)
        self.assertIn("never claimed", d.reason)
        # explicit claim first (ordinary K1 claim algebra), then normal policy
        s.store.claim(CONV, BEN)  # rev 1, ben owns
        d2 = s.advisor.accept_mutation(SESS_B, target(OperationKind.SEND_MESSAGE, cmd="c3b", pin=1))
        self.assertTrue(d2.allowed)
        d3 = s.advisor.dispatch(SESS_B, "c3b", ok_participant)
        self.assertEqual(d3.code, DecisionCode.ALLOWED)

    def test_stale_pin_after_release_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)   # rev 1
        s.store.release(CONV, ANACONDA)  # rev 2, owner None
        # N3/N4 contract: a released row has NO valid owner, so the denial is
        # DENY_NOT_OWNER ("claim was released; a fresh claim is required") —
        # the stale pin can never continue a claim either way. (Corrects the
        # pre-N3 expectation of DENY_STALE_REVISION on this direct path; the
        # handoff/final-effect path still reports DENY_STALE_REVISION — see
        # test_queued_item_cancelled_on_release.)
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="c4", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_NOT_OWNER)
        self.assertIn("released", d.reason)

    def test_aba_release_reclaim(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)    # 1
        s.store.release(CONV, ANACONDA)  # 2
        s.store.claim(CONV, ANACONDA)    # 3
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.RESUME, cmd="c5", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_STALE_REVISION)
        d2 = s.advisor.accept_mutation(SESS_A, target(OperationKind.RESUME, cmd="c6", pin=3))
        self.assertTrue(d2.allowed)

    def test_queued_item_cancelled_on_release(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)  # rev 1
        s.advisor.accept_mutation(SESS_A, target(OperationKind.INTERRUPT, cmd="q1", pin=1))
        s.store.release(CONV, ANACONDA)
        d = s.advisor.dispatch(SESS_A, "q1", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(d.details.get("underlying"), DecisionCode.DENY_STALE_REVISION.value)
        self.assertEqual(s.store.executed, [])  # effect never ran

    def test_generation_rotation_cancels_stale_queue(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="q2", pin=1))
        s.resolver.rotate(SESS_A, 2)  # session rotated after acceptance
        d = s.advisor.dispatch(SESS_A, "q2", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(d.details.get("underlying"), DecisionCode.DENY_SESSION_ROTATED.value)
        self.assertEqual(s.store.executed, [])

    def test_identity_switch_between_accept_and_dispatch_cancels(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="q3", pin=1))
        s.resolver.switch_subject(SESS_A, "jwt:ben")  # same ref resolves to another person
        d = s.advisor.dispatch(SESS_A, "q3", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(s.store.executed, [])

    def test_revocation_before_dispatch_cancels(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="q4", pin=1))
        s.resolver.revoke(SESS_A)
        d = s.advisor.dispatch(SESS_A, "q4", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(d.details.get("underlying"), DecisionCode.DENY_SESSION_REVOKED.value)

    def test_revocation_winning_before_accept_check_denies(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.resolver.revoke(SESS_A)
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="c7", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_SESSION_REVOKED)

    def test_grant_revoke_blocked_through_whole_effect_then_applies(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        gate = threading.Event()
        entered = threading.Event()
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="g1", pin=1))

        revoke_result = {}

        def revoke_thread():
            def _revoke(row):
                s.store.memberships[(FOREST, ANACONDA, WS)].discard("Manage")
            s.store.mutate_locked(_revoke)  # blocks on the row lock
            revoke_result["done"] = True

        d_holder = {}

        def dispatch_thread():
            d_holder["d"] = s.advisor.dispatch(
                SESS_A, "g1", blocking_participant(gate, entered))

        # dispatch FIRST: it takes the row lock and holds it through the effect
        t2 = threading.Thread(target=dispatch_thread)
        t2.start()
        self.assertTrue(entered.wait(5.0))
        t = threading.Thread(target=revoke_thread)
        t.start()
        t.join(timeout=0.3)
        self.assertFalse(revoke_result.get("done", False))  # revocation BLOCKED during effect
        gate.set()
        t2.join(5.0)
        t.join(5.0)
        self.assertEqual(d_holder["d"].code, DecisionCode.ALLOWED)  # effect finished under lock
        self.assertTrue(revoke_result.get("done"))
        # now the revoked grant takes effect for NEW commands
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="g2", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_NO_GRANT)

    def test_release_blocked_through_whole_effect(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)  # rev 1
        s.advisor.accept_mutation(SESS_A, target(OperationKind.RESUME, cmd="g3", pin=1))
        gate = threading.Event()
        entered = threading.Event()
        release_done = {}

        def release_thread():
            def _rel(row):
                row["owner_id"] = None
                row["claim_rev"] += 1
            s.store.mutate_locked(_rel)
            release_done["rev"] = True

        result = {}

        def dispatch_thread():
            result["d"] = s.advisor.dispatch(
                SESS_A, "g3", blocking_participant(gate, entered))

        # dispatch FIRST: it takes the row lock and holds it through the effect
        t2 = threading.Thread(target=dispatch_thread)
        t2.start()
        self.assertTrue(entered.wait(5.0))
        t = threading.Thread(target=release_thread)
        t.start()
        t.join(timeout=0.3)
        self.assertNotIn("rev", release_done)  # release BLOCKED through the whole effect
        gate.set()
        t2.join(5.0)
        t.join(5.0)
        self.assertEqual(result["d"].code, DecisionCode.ALLOWED)
        self.assertTrue(release_done.get("rev"))
        self.assertEqual(s.store.conversations[CONV]["claim_rev"], 2)


# ------------------------------------------------- 4. queue / replay

class TestQueueReplay(unittest.TestCase):
    def test_duplicate_command_id_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        d1 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="dup", pin=1))
        self.assertTrue(d1.allowed)
        d2 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="dup", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_DUPLICATE_COMMAND)

    def test_same_command_different_payload_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="dup2", pin=1),
                                  payload={"text": "a"})
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="dup2", pin=1),
                                      payload={"text": "b"})
        self.assertEqual(d.code, DecisionCode.DENY_DUPLICATE_COMMAND)

    def test_payload_aliasing_mutation_frozen(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        payload = {"text": "original", "nested": {"k": 1}}
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="al", pin=1),
                                  payload=payload)
        payload["text"] = "MUTATED"          # caller mutates its own object
        payload["nested"]["k"] = 999
        seen = {}

        def spy(facts):
            seen["payload"] = facts.payload
            return True

        s.advisor.dispatch(SESS_A, "al", spy)
        self.assertEqual(seen["payload"], {"text": "original", "nested": {"k": 1}})

    def test_replay_of_settled_command_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="rp", pin=1))
        d = s.advisor.dispatch(SESS_A, "rp", ok_participant)
        self.assertEqual(d.code, DecisionCode.ALLOWED)
        d2 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="rp", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_DUPLICATE_COMMAND)
        d3 = s.advisor.dispatch(SESS_A, "rp", ok_participant)
        self.assertEqual(d3.code, DecisionCode.DENY_TARGET_UNRESOLVED)

    def test_queue_capacity_bounded(self):
        s = make_stack(queue_limit=1)
        s.store.claim(CONV, ANACONDA)
        d1 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cap1", pin=1))
        self.assertTrue(d1.allowed)
        d2 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cap2", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        self.assertEqual(s.advisor.pending_count(), 1)

    def test_cancel_all(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ca1", pin=1))
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ca2", pin=1))
        self.assertEqual(s.advisor.cancel_all(), 2)
        d = s.advisor.dispatch(SESS_A, "ca1", ok_participant)
        self.assertEqual(d.code, DecisionCode.DENY_TARGET_UNRESOLVED)

    def test_no_participant_denies_item_stays_queued(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="np", pin=1))
        d = s.advisor.dispatch(SESS_A, "np", None)
        self.assertEqual(d.code, DecisionCode.DENY_REMOTE_UNSAFE)
        self.assertEqual(s.advisor.pending_count(), 1)
        self.assertEqual(s.store.executed, [])

    def test_participant_decline_cancels_and_tombstones(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="pd", pin=1))
        d = s.advisor.dispatch(SESS_A, "pd", lambda facts: False)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        d2 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="pd", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_DUPLICATE_COMMAND)

    def test_unknown_outcome_quarantined_never_resend(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="uq", pin=1))

        def unknown(facts):
            raise RemoteOutcomeUnknown()

        d = s.advisor.dispatch(SESS_A, "uq", unknown)
        self.assertEqual(d.code, DecisionCode.DENY_REMOTE_UNSAFE)
        self.assertTrue(d.details.get("quarantined"))
        # no blind resend: the id is tombstoned and cannot re-enter
        d2 = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="uq", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_DUPLICATE_COMMAND)
        d3 = s.advisor.dispatch(SESS_A, "uq", ok_participant)
        self.assertEqual(d3.code, DecisionCode.DENY_TARGET_UNRESOLVED)

    def test_participant_error_rolls_back_and_releases_lock(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="pe", pin=1))
        rollbacks_before = s.store.rollbacks

        def boom(facts):
            raise RuntimeError("transport blew up")

        d = s.advisor.dispatch(SESS_A, "pe", boom)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(s.store.rollbacks, rollbacks_before + 1)
        self.assertEqual(s.store.executed, [])
        # lock released: a following guarded command still works
        d2 = s.advisor.accept_mutation(SESS_B, target(OperationKind.SEND_MESSAGE, cmd="pe2", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_NOT_OWNER)

    def test_concurrent_same_command_dispatch_one_winner(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cw", pin=1))
        results = {}
        barrier = threading.Barrier(2)

        def run(name):
            barrier.wait()
            results[name] = s.advisor.dispatch(SESS_A, "cw", ok_participant)

        t1 = threading.Thread(target=run, args=("a",))
        t2 = threading.Thread(target=run, args=("b",))
        t1.start(); t2.start(); t1.join(5); t2.join(5)
        codes = sorted(r.code.value for r in results.values())
        self.assertEqual(codes, sorted([DecisionCode.ALLOWED.value,
                                        DecisionCode.DENY_TARGET_UNRESOLVED.value]))
        self.assertEqual(len(s.store.executed), 1)  # effect ran exactly once


# ------------------------------------------------- 5. concurrency primitives

class TestConcurrency(unittest.TestCase):
    def test_serialized_row_lock_blocks_until_commit(self):
        s = make_stack()
        tx1 = s.store.transaction()
        self.assertIsNotNone(tx1.lock_conversation(CONV))
        second_done = threading.Event()

        def second():
            tx2 = s.store.transaction()
            tx2.lock_conversation(CONV)
            second_done.set()

        t = threading.Thread(target=second)
        t.start()
        self.assertFalse(second_done.wait(0.2))  # blocked on the held row lock
        tx1.commit()
        self.assertTrue(second_done.wait(2.0))

    def test_two_users_race_same_revision(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)  # rev 1, ana owns
        results = {}
        barrier = threading.Barrier(2)

        def run(name, ref):
            barrier.wait()
            results[name] = s.advisor.accept_mutation(
                ref, target(OperationKind.SEND_MESSAGE, cmd=f"race-{name}", pin=1))

        t1 = threading.Thread(target=run, args=("ana", SESS_A))
        t2 = threading.Thread(target=run, args=("ben", SESS_B))
        t1.start(); t2.start(); t1.join(5); t2.join(5)
        self.assertEqual(results["ana"].code, DecisionCode.ALLOWED)
        self.assertEqual(results["ben"].code, DecisionCode.DENY_NOT_OWNER)


# ------------------------------------------------- 6. malformed / closed

class TestMalformedAndClosed(unittest.TestCase):
    def test_bad_pins_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        for bad in (None, True, -1, "1", 1.5):
            d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd=f"b{bad}", pin=bad))
            self.assertEqual(d.code, DecisionCode.DENY_MALFORMED_COMMAND, f"pin={bad!r}")

    def test_bad_command_ids_denied(self):
        s = make_stack()
        for bad in ("", "x" * 200, None):
            d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd=bad, pin=0))
            self.assertEqual(d.code, DecisionCode.DENY_MALFORMED_COMMAND, f"cmd={bad!r}")

    def test_unknown_operation_denied(self):
        s = make_stack()
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.UNKNOWN, cmd="u", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_UNKNOWN_OPERATION)

    def test_unknown_target_denied(self):
        s = make_stack()
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cid="ghost", cmd="g", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_TARGET_UNRESOLVED)

    def test_ambiguous_scope_hints_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        d = s.advisor.accept_mutation(
            SESS_A, target(OperationKind.SEND_MESSAGE, cmd="a", pin=1, forest="other"))
        self.assertEqual(d.code, DecisionCode.DENY_TARGET_UNRESOLVED)

    def test_authority_outage_fails_closed(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.store.fail_next = True
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="f", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_payload_cannot_override_identity_or_scope(self):
        # Negative control: payload claims ana ownership, but the session
        # resolves to ben => still DENY_NOT_OWNER; payload is never identity.
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        d = s.advisor.accept_mutation(
            SESS_B, target(OperationKind.SEND_MESSAGE, cmd="po", pin=1),
            payload={"actor_id": ANACONDA, "owner_id": ANACONDA, "forest_id": FOREST},
        )
        self.assertEqual(d.code, DecisionCode.DENY_NOT_OWNER)

    def test_all_direct_control_paths_classified_protected(self):
        for op in PROTECTED_OPS:
            self.assertTrue(is_protected_op(op), f"{op} must be protected")


# ------------------------------------------------- 7. SQL shape (fake DB-API)

class FakeCursor:
    def __init__(self, conn):
        self.conn = conn

    def execute(self, sql, params=()):
        self.conn.executed.append((sql, params))
        if self.conn.fail_membership and sql.startswith("SELECT permission"):
            raise RuntimeError("membership lock failed")

    def fetchone(self):
        sql = self.conn.executed[-1][0]
        if sql.startswith("SELECT conversation_id"):
            return ("conv-1", "forest-alpha", "ws-main", "Growing", False, False, None, 0)
        return None

    def fetchall(self):
        # membership SQL selects a single `permission` column
        return [("Read",), ("Manage",)]

    def close(self):
        self.conn.cursors_closed += 1


class FakeConn:
    def __init__(self):
        self.executed: list = []
        self.commits = 0
        self.rollbacks = 0
        self.closes = 0
        self.cursors_closed = 0
        self.fail_membership = False
        self.autocommit = True

    def cursor(self):
        return FakeCursor(self)

    def commit(self):
        self.commits += 1

    def rollback(self):
        self.rollbacks += 1

    def close(self):
        self.closes += 1


class TestSqlShapeFakeDbApi(unittest.TestCase):
    def _store(self, conn):
        return PostgresGuardStore(lambda: conn)

    def test_transactional_shape_and_release(self):
        conn = FakeConn()
        store = self._store(conn)
        tx = store.transaction()
        self.assertFalse(conn.autocommit)  # explicit, no autocommit
        row = tx.lock_conversation("conv-1")
        self.assertEqual(row["conversation_id"], "conv-1")
        grants = tx.lock_membership(FOREST, ANACONDA, WS)
        self.assertEqual(grants, {"Read", "Manage"})
        tx.commit()
        sqls = [s for s, _ in conn.executed]
        self.assertIn("BEGIN", sqls)
        self.assertTrue(any(s.startswith("SET LOCAL lock_timeout") for s in sqls))
        self.assertTrue(any(s.startswith("SET LOCAL statement_timeout") for s in sqls))
        conv_sql = next(s for s in sqls if s.startswith("SELECT conversation_id"))
        mem_sql = next(s for s in sqls if s.startswith("SELECT permission"))
        self.assertIn("FOR UPDATE", conv_sql)
        self.assertIn("FOR UPDATE", mem_sql)  # membership rows locked too
        self.assertEqual(conn.commits, 1)
        self.assertEqual(conn.closes, 1)  # connection released in finally
        self.assertGreaterEqual(conn.cursors_closed, 3)

    def test_error_path_rolls_back_and_closes(self):
        conn = FakeConn()
        conn.fail_membership = True
        tx = self._store(conn).transaction()
        tx.lock_conversation("conv-1")
        with self.assertRaises(RuntimeError):
            tx.lock_membership(FOREST, ANACONDA, WS)
        tx.rollback()
        self.assertEqual(conn.rollbacks, 1)
        self.assertEqual(conn.closes, 1)

    def test_timeouts_clamped_bounded(self):
        stmts = CanvasGuardSql.timeout_statements(-5, 10 ** 12)
        joined = " ".join(stmts)
        self.assertIn("lock_timeout = 1", joined)
        self.assertIn("statement_timeout = 60000", joined)

    def test_guard_end_to_end_over_fake_pg(self):
        conn = FakeConn()
        store = self._store(conn)
        bindings = BindingRegistry({"jwt:ana": ANACONDA})
        identity = IndividualIdentityPolicy(
            FakeResolverForPg(), bindings, clock=lambda: 1000.0)
        guard = OwnershipGuard(store, identity, SyntheticCanvasAuthorizer())

        class ClaimedPgCursor(FakeCursor):
            def fetchone(self):
                return ("conv-1", "forest-alpha", "ws-main", "Growing",
                        False, False, "ana", 1)

        conn.cursor = lambda: ClaimedPgCursor(conn)
        d, handoff = guard.accept_mutation(
            "pg-sess", target(OperationKind.SEND_MESSAGE, cmd="pg1", pin=1))
        self.assertTrue(d.allowed)
        self.assertIsNotNone(handoff)
        sqls = [s for s, _ in conn.executed]
        self.assertTrue(any("FOR UPDATE" in s for s in sqls))
        self.assertEqual(conn.commits, 0)   # acceptance rolls back (fence only)
        self.assertEqual(conn.closes, 1)    # released even without an effect


class FakeResolverForPg:
    def resolve(self, ref):
        return jwt("jwt:ana", "pg-sess", 1)


# ------------------------------------------------- 8. Canvas op authorizer (N3)

class TestCanvasOperationAuthorizer(unittest.TestCase):
    def test_absent_authorizer_denies_protected_mutation(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.guard = OwnershipGuard(s.store, s.identity, None, clock=lambda: 7)
        s.advisor = CanvasMutationAdvisor(s.guard, s.sink, clock=lambda: 11)
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ca", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_CANVAS_OPERATION)

    def test_failing_authorizer_denies(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.authorizer.result = False
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cb", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_CANVAS_OPERATION)

    def test_raising_authorizer_denies_fail_closed(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.authorizer.result = RuntimeError("authorizer down")
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cc", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_CANVAS_OPERATION)

    def test_authorizer_checked_at_final_too(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cd", pin=1))
        s.authorizer.result = False  # flips between acceptance and final effect
        d = s.advisor.dispatch(SESS_A, "cd", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(d.details.get("underlying"), DecisionCode.DENY_CANVAS_OPERATION.value)
        self.assertEqual(s.store.executed, [])

    def test_authorizer_receives_canonical_facts(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ce", pin=1))
        d = s.advisor.dispatch(SESS_A, "ce", ok_participant)
        self.assertEqual(d.code, DecisionCode.ALLOWED)
        facts = s.authorizer.seen_facts[-1]
        self.assertEqual(facts["actor_id"], ANACONDA)
        self.assertEqual(facts["forest_id"], FOREST)
        self.assertEqual(facts["workspace_id"], WS)
        self.assertEqual(facts["session_id"], "sess-a")
        self.assertEqual(facts["generation"], 1)
        self.assertEqual(facts["pinned_rev"], 1)

    def test_reads_do_not_require_canvas_authorizer(self):
        s = make_stack()
        s.guard = OwnershipGuard(s.store, s.identity, None, clock=lambda: 7)
        s.advisor = CanvasMutationAdvisor(s.guard, s.sink, clock=lambda: 11)
        s.store.claim(CONV, ANACONDA)
        d = s.advisor.allow_read_request(SESS_T, target(OperationKind.READ_VIEW))
        self.assertEqual(d.code, DecisionCode.READ_ONLY)  # authorized views preserved

    def test_authorized_view_cannot_substitute_for_canvas_permission(self):
        # An authorized READ view (even READ_ONLY affordance for the owner)
        # NEVER substitutes for the normal Canvas operation permission:
        # with the authorizer absent, every protected mutation denies even
        # for the owner with full DF grants.
        s = make_stack()
        s.guard = OwnershipGuard(s.store, s.identity, None, clock=lambda: 7)
        s.advisor = CanvasMutationAdvisor(s.guard, s.sink, clock=lambda: 11)
        s.store.claim(CONV, ANACONDA)
        rd = s.advisor.allow_read_request(SESS_A, target(OperationKind.READ_VIEW))
        self.assertEqual(rd.code, DecisionCode.ALLOWED)
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="vs", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_CANVAS_OPERATION)

    def test_ambiguous_authorizer_return_denied(self):
        # fail closed on ambiguous normal-mutation authorizer outcomes
        for bad in (None, "yes", 1, 0.5, [True]):
            s = make_stack()
            s.store.claim(CONV, ANACONDA)
            s.authorizer.result = bad
            d = s.advisor.accept_mutation(
                SESS_A, target(OperationKind.SEND_MESSAGE, cmd=f"ab{bad!r}", pin=1))
            self.assertEqual(d.code, DecisionCode.DENY_CANVAS_OPERATION, f"result={bad!r}")


# ------------------------------------------------- 9. re-auth after membership wait (N3)

class TestReauthentication(unittest.TestCase):
    def test_session_rotated_while_awaiting_membership_lock_denied(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.identity = IndividualIdentityPolicy(
            FlakyResolver(s.resolver),
            BindingRegistry({"jwt:ana": ANACONDA}),
            clock=lambda: 1000.0,
        )
        s.guard = OwnershipGuard(s.store, s.identity, s.authorizer)
        d, _h = s.guard.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ra", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_SESSION_ROTATED)
        self.assertIn("membership lock", d.reason)

    def test_revoked_binding_denied_at_final(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="rb", pin=1))
        # binding revoked between acceptance and dispatch
        s.identity._bindings.remove("jwt:ana")
        d = s.advisor.dispatch(SESS_A, "rb", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        self.assertEqual(d.details.get("underlying"), DecisionCode.DENY_UNKNOWN_BINDING.value)
        self.assertEqual(s.store.executed, [])


# ------------------------------------------------- 10. strict expiry / malformed inputs (N3)

class TestStrictExpiryAndMalformed(unittest.TestCase):
    def _denied(self, principal, ref="ref-x"):
        s = make_stack()
        s.resolver.set(ref, principal)
        d, _h = s.guard.accept_mutation(ref, target(OperationKind.SEND_MESSAGE, cmd="se", pin=0))
        return d.code

    def test_nan_expiry_denied(self):
        p = ServerVerifiedPrincipal(PrincipalKind.JWT_SUBJECT, subject="jwt:ana",
                                    expires_at=float("nan"), session_id="sx", generation=1)
        self.assertEqual(self._denied(p), DecisionCode.DENY_NON_INDIVIDUAL)

    def test_infinite_expiry_denied(self):
        p = ServerVerifiedPrincipal(PrincipalKind.JWT_SUBJECT, subject="jwt:ana",
                                    expires_at=float("inf"), session_id="sx", generation=1)
        self.assertEqual(self._denied(p), DecisionCode.DENY_NON_INDIVIDUAL)

    def test_whitespace_subject_denied(self):
        p = ServerVerifiedPrincipal(PrincipalKind.JWT_SUBJECT, subject="   ",
                                    expires_at=2000.0, session_id="sx", generation=1)
        self.assertEqual(self._denied(p), DecisionCode.DENY_NON_INDIVIDUAL)

    def test_whitespace_session_denied(self):
        p = ServerVerifiedPrincipal(PrincipalKind.JWT_SUBJECT, subject="jwt:ana",
                                    expires_at=2000.0, session_id="  ", generation=1)
        self.assertEqual(self._denied(p), DecisionCode.DENY_NON_INDIVIDUAL)

    def test_whitespace_actor_binding_denied(self):
        s = make_stack()
        s.identity._bindings.add("jwt:whitespace", "   ")
        s.resolver.set("ref-w", jwt("jwt:whitespace", "sx", 1))
        d, _h = s.guard.accept_mutation("ref-w", target(OperationKind.SEND_MESSAGE, cmd="sw", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_UNKNOWN_BINDING)

    def test_malformed_resolver_output_denied(self):
        class BadResolver:
            def resolve(self, ref):
                return "not-a-principal"

        s = make_stack()
        s.identity = IndividualIdentityPolicy(BadResolver(), BindingRegistry(),
                                              clock=lambda: 1000.0)
        s.guard = OwnershipGuard(s.store, s.identity, s.authorizer)
        d, _h = s.guard.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="bm", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_NON_INDIVIDUAL)


# ------------------------------------------------- 11. malformed authoritative rows (N3)

class TestMalformedRows(unittest.TestCase):
    def test_owner_id_type_denied(self):
        s = make_stack()
        s.store.conversations[CONV]["owner_id"] = 5  # malformed
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="mr", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_claim_rev_bool_denied(self):
        s = make_stack()
        s.store.conversations[CONV]["claim_rev"] = True  # bool masquerading as int
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="mb", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_hidden_non_bool_denied(self):
        s = make_stack()
        s.store.conversations[CONV]["hidden"] = "yes"  # malformed flag
        d = s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="mh", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)


# ------------------------------------------------- 12. boundary state machine (N3)

class GuardAcceptDelay:
    """Wraps a guard; blocks accept_mutation until released (test-only)."""

    def __init__(self, inner, gate, entered):
        self.inner = inner
        self.gate = gate
        self.entered = entered

    def __getattr__(self, name):
        return getattr(self.inner, name)

    def accept_mutation(self, session_ref, target):
        self.entered.set()
        self.gate.wait(5.0)
        return self.inner.accept_mutation(session_ref, target)


class TestBoundaryStateMachine(unittest.TestCase):
    def test_dispatch_during_accepting_is_denied_not_cancelled(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        gate = threading.Event()
        entered = threading.Event()
        s.guard = GuardAcceptDelay(s.guard, gate, entered)
        s.advisor = CanvasMutationAdvisor(s.guard, s.sink, clock=lambda: 11)
        results = {}

        def accept_thread():
            results["accept"] = s.advisor.accept_mutation(
                SESS_A, target(OperationKind.SEND_MESSAGE, cmd="sm1", pin=1))

        t = threading.Thread(target=accept_thread)
        t.start()
        self.assertTrue(entered.wait(5.0))
        # concurrent dispatch of the same id while still ACCEPTING:
        d = s.advisor.dispatch(SESS_A, "sm1", ok_participant)
        self.assertEqual(d.code, DecisionCode.DENY_TARGET_UNRESOLVED)
        self.assertEqual(s.store.executed, [])  # effect never ran on a partial accept
        gate.set()
        t.join(5.0)
        self.assertTrue(results["accept"].allowed)
        # now fully queued: dispatch works
        d2 = s.advisor.dispatch(SESS_A, "sm1", ok_participant)
        self.assertEqual(d2.code, DecisionCode.ALLOWED)

    def test_settled_item_removed_from_queue(self):
        s = make_stack()
        s.store.claim(CONV, ANACONDA)
        s.advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="sm2", pin=1))
        s.advisor.dispatch(SESS_A, "sm2", ok_participant)
        self.assertEqual(s.advisor.pending_count(), 0)
        self.assertEqual(s.advisor.cancel_all(), 0)  # nothing live retained

    def test_full_capacity_settled_and_unknown_replay_denied(self):
        # N4: the fence NEVER evicts — settled ids are as non-replayable as
        # quarantined ones (an evicted success would double-apply).
        s = make_stack()
        advisor = CanvasMutationAdvisor(s.guard, InMemoryReceiptSink(),
                                        queue_limit=64, tombstone_limit=3,
                                        clock=lambda: 11)
        s.store.claim(CONV, ANACONDA)

        def unknown(facts):
            raise RemoteOutcomeUnknown()

        # fill the fence: 1 quarantined + 2 settled
        advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="qz", pin=1))
        advisor.dispatch(SESS_A, "qz", unknown)
        for i in range(2):
            advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd=f"ev{i}", pin=1))
            advisor.dispatch(SESS_A, f"ev{i}", ok_participant)
        # quarantined id: never replayable
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="qz", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_DUPLICATE_COMMAND)
        # SETTLED ids: also never replayable (no eviction)
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ev0", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_DUPLICATE_COMMAND)
        # fence full + in-flight reservation => new accepts fail closed
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ev9", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_replay_fence_exhausted_fails_closed(self):
        s = make_stack()
        advisor = CanvasMutationAdvisor(s.guard, InMemoryReceiptSink(),
                                        queue_limit=64, tombstone_limit=1,
                                        clock=lambda: 11)
        s.store.claim(CONV, ANACONDA)

        def unknown(facts):
            raise RemoteOutcomeUnknown()

        advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ex1", pin=1))
        advisor.dispatch(SESS_A, "ex1", unknown)  # fence now full (capacity 1)
        # in-flight reservation refuses the next accept (fail closed)
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ex2", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        # white-box: direct fence overflow also sets exhausted (defensive path)
        advisor._tombstones.add("manual-fill", "settled")  # capacity full -> exhausted
        self.assertTrue(advisor._tombstones.exhausted)
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="ex3", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        self.assertIn("exhausted", d.reason)

    def test_cancelled_id_not_replayable_after_cancel_all(self):
        s = make_stack()
        advisor = CanvasMutationAdvisor(s.guard, InMemoryReceiptSink(),
                                        queue_limit=64, tombstone_limit=8,
                                        clock=lambda: 11)
        s.store.claim(CONV, ANACONDA)
        advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cn1", pin=1))
        advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cn2", pin=1))
        self.assertEqual(advisor.cancel_all(), 2)
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cn1", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_DUPLICATE_COMMAND)
        d = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="cn2", pin=1))
        self.assertEqual(d.code, DecisionCode.DENY_DUPLICATE_COMMAND)

    def test_rotation_then_replay_still_denied(self):
        # rotation cancels the queued item; the id stays non-replayable
        s = make_stack()
        advisor = CanvasMutationAdvisor(s.guard, InMemoryReceiptSink(),
                                        queue_limit=64, tombstone_limit=8,
                                        clock=lambda: 11)
        s.store.claim(CONV, ANACONDA)
        advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="rt1", pin=1))
        s.resolver.rotate(SESS_A, 2)
        d = advisor.dispatch(SESS_A, "rt1", ok_participant)
        self.assertEqual(d.code, DecisionCode.CANCELLED_QUEUED)
        d2 = advisor.accept_mutation(SESS_A, target(OperationKind.SEND_MESSAGE, cmd="rt1", pin=1))
        self.assertEqual(d2.code, DecisionCode.DENY_DUPLICATE_COMMAND)


# ------------------------------------------------- 13. pg fail-closed (N3)

class TestPgFailClosed(unittest.TestCase):
    def test_autocommit_setup_failure_closes_and_raises(self):
        class RaisingConn:
            # standalone (NOT FakeConn-derived: the base __init__ would trip
            # the raising setter before the test could observe it)
            def __init__(self):
                self.closes = 0
                self.executed = []

            @property
            def autocommit(self):
                return True

            @autocommit.setter
            def autocommit(self, value):
                raise RuntimeError("cannot disable autocommit")

            def cursor(self):
                return FakeCursor(self)

            def commit(self):
                pass

            def rollback(self):
                pass

            def close(self):
                self.closes += 1

        conn = RaisingConn()
        store = PostgresGuardStore(lambda: conn)
        with self.assertRaises(RuntimeError):
            store.transaction()
        self.assertEqual(conn.closes, 1)  # closed on setup failure

    def test_unverified_transaction_mode_fails_closed(self):
        class IgnoringConn:
            # autocommit setter silently ignores (mode never becomes False)
            def __init__(self):
                self._autocommit = True
                self.closes = 0
                self.executed = []

            @property
            def autocommit(self):
                return self._autocommit

            @autocommit.setter
            def autocommit(self, value):
                pass  # ignores

            def cursor(self):
                return FakeCursor(self)

            def commit(self):
                pass

            def rollback(self):
                pass

            def close(self):
                self.closes += 1

        conn = IgnoringConn()
        store = PostgresGuardStore(lambda: conn)
        with self.assertRaises(RuntimeError):
            store.transaction()
        self.assertEqual(conn.closes, 1)

    def test_begin_failure_closes_and_raises(self):
        class BadBeginConn(FakeConn):
            def cursor(self):
                cur = FakeCursor(self)
                orig = cur.execute

                def execute(sql, params=()):
                    if sql == "BEGIN":
                        raise RuntimeError("BEGIN refused")
                    return orig(sql, params)

                cur.execute = execute
                return cur

        conn = BadBeginConn()
        store = PostgresGuardStore(lambda: conn)
        with self.assertRaises(RuntimeError):
            store.transaction()
        self.assertEqual(conn.closes, 1)

    def test_commit_failure_after_effect_quarantines_not_raises(self):
        conn = FakeConn()

        def boom_commit():
            conn.commits += 1
            raise RuntimeError("commit lost")

        conn.commit = boom_commit
        store = PostgresGuardStore(lambda: conn)
        bindings = BindingRegistry({"jwt:ana": ANACONDA})
        identity = IndividualIdentityPolicy(FakeResolverForPg(), bindings,
                                            clock=lambda: 1000.0)
        authorizer = SyntheticCanvasAuthorizer()
        guard = OwnershipGuard(store, identity, authorizer)
        # claimed row owned by ana at rev 1 via a fake row in the cursor
        class ClaimedCursor(FakeCursor):
            def fetchone(self):
                return ("conv-1", "forest-alpha", "ws-main", "Growing",
                        False, False, "ana", 1)

        conn.cursor = lambda: ClaimedCursor(conn)
        d = guard.execute_final(
            "pg-sess",
            target(OperationKind.SEND_MESSAGE, cmd="cf", pin=1),
            _handoff_for("cf", 1),
            ok_participant,
        )
        self.assertEqual(d.code, DecisionCode.DENY_REMOTE_UNSAFE)
        self.assertTrue(d.details.get("quarantined"))
        self.assertEqual(conn.closes, 1)

    def test_rollback_failure_does_not_mask_denial(self):
        conn = FakeConn()
        conn.fail_membership = True

        def boom_rollback():
            conn.rollbacks += 1
            raise RuntimeError("rollback lost")

        conn.rollback = boom_rollback
        store = PostgresGuardStore(lambda: conn)
        bindings = BindingRegistry({"jwt:ana": ANACONDA})
        identity = IndividualIdentityPolicy(FakeResolverForPg(), bindings,
                                            clock=lambda: 1000.0)
        guard = OwnershipGuard(store, identity, SyntheticCanvasAuthorizer())
        d, _h = guard.accept_mutation(
            "pg-sess", target(OperationKind.SEND_MESSAGE, cmd="rf", pin=0))
        # primary denial survives; rollback error contained
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        self.assertEqual(conn.closes, 1)

    def test_malformed_row_shape_denied(self):
        conn = FakeConn()

        class ShortCursor(FakeCursor):
            def fetchone(self):
                return ("conv-1", "forest-alpha")  # too short

        conn.cursor = lambda: ShortCursor(conn)
        store = PostgresGuardStore(lambda: conn)
        bindings = BindingRegistry({"jwt:ana": ANACONDA})
        identity = IndividualIdentityPolicy(FakeResolverForPg(), bindings,
                                            clock=lambda: 1000.0)
        guard = OwnershipGuard(store, identity, SyntheticCanvasAuthorizer())
        d, _h = guard.accept_mutation(
            "pg-sess", target(OperationKind.SEND_MESSAGE, cmd="ms", pin=0))
        self.assertEqual(d.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)
        self.assertEqual(conn.closes, 1)


def _handoff_for(command_id, pin):
    from agent_canvas.canvas_contract import GuardedHandoff, OperationKind as OK
    return GuardedHandoff(
        conversation_id=CONV, forest_id=FOREST, workspace_id=WS,
        actor_id=ANACONDA, subject="jwt:ana", session_id="pg-sess", generation=1,
        command_id=command_id, operation=OK.SEND_MESSAGE, pinned_rev=pin,
        accepted_at=0,
    )


if __name__ == "__main__":
    unittest.main()
