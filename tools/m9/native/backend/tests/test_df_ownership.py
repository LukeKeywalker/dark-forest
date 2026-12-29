"""Synthetic unit tests for df_ownership (M9 native backend lane).

Written, NOT run in this lane. Coverage: individual-only identity, claim-row
adjudication (owner/grants/revision), acceptance + execution-time recheck,
stale-revision and rotation denial, fail-closed missing authority, read
preservation, replay fence, queued/delayed revalidation, header pin parsing,
canvas operation authorizer, lifecycle, and malformed input rejection.
"""

from __future__ import annotations

import unittest

from . import fakes

mod = fakes.load_guard_module()

OperationKind = mod.OperationKind
DecisionCode = mod.DecisionCode
PrincipalKind = mod.PrincipalKind

CID = "canvas:00000000-0000-4000-8000-000000000001"
NOW = 1000.0


def canon(raw):
    return mod.canonical_conversation_id(raw)


class BaseCase(unittest.TestCase):
    def setUp(self):
        # Every test starts from enforcement-disabled, no shared guard.
        mod.set_enforcement_enabled(False)
        mod.set_shared_guard(None)
        self.initial = mod.bind_execution(None)

    def tearDown(self):
        mod.set_enforcement_enabled(False)
        mod.set_shared_guard(None)
        mod.reset_execution(self.initial)


def make_env(owner="actor-alice", rev=7, grants=None, hidden=False,
             authorizer=True, backend=True, directory=True, cid=CID):
    store = fakes.Store()
    store.rows[cid] = fakes.FakeRow(cid, owner=owner, rev=rev, hidden=hidden)
    if grants is None:
        grants = {(  "f1", "actor-alice", "w1"): {"Read", "Manage"}}
    store.grants = dict(grants)
    clock = fakes.FixedClock(NOW)
    directory_obj = fakes.FakeDirectory(mod) if directory else None
    if directory_obj is not None:
        directory_obj.add("subj-alice", "actor-alice")
    backend_obj = fakes.FakeBackend(store) if backend else None
    authorizer_obj = fakes.FakeAuthorizer(authorizer) if authorizer is not None else None
    guard = mod.DFOwnershipGuard(
        backend_obj, directory_obj, authorizer_obj, wall_clock=clock
    )
    return guard, store, directory_obj


def jwt(subject="subj-alice", expires=NOW + 3600.0):
    return mod.DFCallerPrincipal(kind=PrincipalKind.JWT, subject=subject,
                                 expires_at=expires)


class IdentityTests(BaseCase):
    def test_individual_jwt_accepted(self):
        guard, _, _ = make_env()
        binding, code = guard.resolve_individual(jwt())
        self.assertEqual(code, DecisionCode.ALLOW)
        self.assertEqual(binding.actor_id, "actor-alice")

    def test_session_key_is_not_an_individual(self):
        guard, _, _ = make_env()
        for kind in (PrincipalKind.SESSION_API_KEY, PrincipalKind.INTERNAL,
                     PrincipalKind.ANONYMOUS):
            binding, code = guard.resolve_individual(
                mod.DFCallerPrincipal(kind=kind))
            self.assertIsNone(binding)
            self.assertEqual(code, DecisionCode.DENY_NON_INDIVIDUAL)

    def test_none_principal_unauthenticated(self):
        guard, _, _ = make_env()
        _, code = guard.resolve_individual(None)
        self.assertEqual(code, DecisionCode.DENY_UNAUTHENTICATED)

    def test_expired_jwt_denied(self):
        guard, _, _ = make_env()
        _, code = guard.resolve_individual(jwt(expires=NOW - 1))
        self.assertEqual(code, DecisionCode.DENY_SESSION_REVOKED)

    def test_nonfinite_expiry_denied(self):
        guard, _, _ = make_env()
        # Malformed expiry fails the strict principal validation: denied
        # (as unauthenticated-malformed), never treated as valid.
        for bad in (float("nan"), float("inf"), float("-inf")):
            _, code = guard.resolve_individual(jwt(expires=bad))
            self.assertEqual(code, DecisionCode.DENY_UNAUTHENTICATED)

    def test_whitespace_subject_denied(self):
        guard, _, _ = make_env()
        _, code = guard.resolve_individual(jwt(subject="   "))
        self.assertEqual(code, DecisionCode.DENY_UNAUTHENTICATED)

    def test_unbound_subject_denied(self):
        guard, _, _ = make_env()
        _, code = guard.resolve_individual(jwt(subject="subj-stranger"))
        self.assertEqual(code, DecisionCode.DENY_UNKNOWN_BINDING)

    def test_missing_directory_fails_closed(self):
        guard, _, _ = make_env(directory=False)
        _, code = guard.resolve_individual(jwt())
        self.assertEqual(code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)


class MutationAcceptanceTests(BaseCase):
    def test_owner_with_grants_and_pinned_rev_allowed(self):
        guard, _, _ = make_env()
        handoff, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertTrue(decision.allowed, decision.code)
        self.assertIsNotNone(handoff)

    def test_missing_backend_fails_closed(self):
        guard, _, _ = make_env(backend=False)
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_never_claimed_row_denies(self):
        guard, store, _ = make_env(owner=None, rev=0)
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=0)
        self.assertEqual(decision.code, DecisionCode.DENY_NOT_OWNER)

    def test_non_owner_denies(self):
        guard, _, _ = make_env(owner="actor-bob")
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_NOT_OWNER)

    def test_stale_revision_denies(self):
        guard, _, _ = make_env(rev=8)
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_STALE_REVISION)

    def test_missing_or_malformed_pin_denies(self):
        guard, _, _ = make_env()
        for bad in (None, -1, True, "7", 1.5):
            _, decision = guard.accept_mutation(
                jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=bad)
            self.assertEqual(decision.code, DecisionCode.DENY_MALFORMED_COMMAND,
                             f"pin={bad!r}")

    def test_missing_grants_denies(self):
        guard, _, _ = make_env(
            grants={("f1", "actor-alice", "w1"): {"Read"}})
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_NO_GRANT)

    def test_unknown_target_denies(self):
        guard, _, _ = make_env()
        _, decision = guard.accept_mutation(
            jwt(), "conv-absent", OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_TARGET_UNRESOLVED)

    def test_hidden_row_denies_lifecycle(self):
        guard, _, _ = make_env(hidden=True)
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_LIFECYCLE)

    def test_read_op_cannot_enter_mutation(self):
        guard, _, _ = make_env()
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.READ_VIEW, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_OPERATION_CONFLICT)
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.UNKNOWN, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_UNKNOWN_OPERATION)


class CanvasAuthorizerTests(BaseCase):
    def test_absent_authorizer_denies(self):
        guard, _, _ = make_env(authorizer=None)
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_CANVAS_OPERATION)

    def test_ambiguous_verdict_denies(self):
        for verdict in (False, None, 1, "yes"):
            guard, _, _ = make_env(authorizer=verdict)
            _, decision = guard.accept_mutation(
                jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
            self.assertEqual(decision.code, DecisionCode.DENY_CANVAS_OPERATION,
                             f"verdict={verdict!r}")

    def test_failing_authorizer_denies(self):
        guard, _, _ = make_env(authorizer=RuntimeError("boom"))
        _, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertEqual(decision.code, DecisionCode.DENY_CANVAS_OPERATION)

    def test_true_verdict_allows_and_receives_facts(self):
        guard, _, directory = make_env()
        handoff, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertTrue(decision.allowed)
        self.assertEqual(len(guard._canvas_authorizer.calls), 1)
        facts = guard._canvas_authorizer.calls[0]
        self.assertEqual(facts["actor_id"], "actor-alice")
        self.assertEqual(facts["claim_rev"], 7)


class FinalRecheckTests(BaseCase):
    def test_revision_change_between_accept_and_effect_denies(self):
        guard, store, _ = make_env()
        handoff, decision = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertTrue(decision.allowed)
        store.rows[CID].rev = 8  # ownership revision moved
        final = guard.finalize(handoff)
        self.assertEqual(final.code, DecisionCode.DENY_STALE_REVISION)

    def test_owner_release_between_accept_and_effect_denies(self):
        guard, store, _ = make_env()
        handoff, _ = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        store.rows[CID].owner = None
        final = guard.finalize(handoff)
        self.assertEqual(final.code, DecisionCode.DENY_NOT_OWNER)

    def test_binding_rotation_between_accept_and_effect_denies(self):
        guard, store, directory = make_env()
        handoff, _ = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        directory.rotate("actor-alice", 2)
        final = guard.finalize(handoff)
        self.assertEqual(final.code, DecisionCode.DENY_SESSION_ROTATED)

    def test_grant_revocation_between_accept_and_effect_denies(self):
        guard, store, _ = make_env()
        handoff, _ = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        store.grants[("f1", "actor-alice", "w1")] = {"Read"}
        final = guard.finalize(handoff)
        self.assertEqual(final.code, DecisionCode.DENY_NO_GRANT)

    def test_settled_handoff_cannot_finalize_twice(self):
        guard, _, _ = make_env()
        handoff, _ = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        self.assertTrue(guard.finalize(handoff).allowed)
        again = guard.finalize(handoff)
        self.assertEqual(again.code, DecisionCode.DENY_MALFORMED_COMMAND)

    def test_quarantined_handoff_is_fenced(self):
        guard, _, _ = make_env()
        handoff, _ = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7)
        guard.quarantine(handoff)
        decision = guard.finalize(handoff)
        self.assertEqual(decision.code, DecisionCode.DENY_MALFORMED_COMMAND)


class ReplayFenceTests(BaseCase):
    def test_duplicate_command_id_denied(self):
        guard, _, _ = make_env()
        _, first = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7,
            command_id="cmd-1")
        self.assertTrue(first.allowed)
        _, second = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7,
            command_id="cmd-1")
        self.assertEqual(second.code, DecisionCode.DENY_DUPLICATE_COMMAND)

    def test_settled_command_never_replayable(self):
        guard, _, _ = make_env()
        guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7,
            command_id="cmd-2")
        _, again = guard.accept_mutation(
            jwt(), CID, OperationKind.SEND_MESSAGE, pinned_rev=7,
            command_id="cmd-2")
        self.assertEqual(again.code, DecisionCode.DENY_DUPLICATE_COMMAND)


class ReadPreservationTests(BaseCase):
    def test_read_grant_allows_non_owner_read_only(self):
        guard, _, _ = make_env(owner="actor-bob")
        decision = guard.authorize_read(jwt(), CID)
        self.assertTrue(decision.allowed)
        self.assertTrue(decision.read_only)
        self.assertEqual(decision.detail, "READ_ONLY")

    def test_owner_read_gets_read_affordance(self):
        guard, _, _ = make_env()
        decision = guard.authorize_read(jwt(), CID)
        self.assertEqual(decision.detail, "READ")

    def test_read_without_grant_denies(self):
        guard, _, _ = make_env(
            grants={("f1", "actor-alice", "w1"): set()})
        decision = guard.authorize_read(jwt(), CID)
        self.assertEqual(decision.code, DecisionCode.DENY_NO_GRANT)

    def test_shared_credential_cannot_read(self):
        guard, _, _ = make_env()
        decision = guard.authorize_read(
            mod.DFCallerPrincipal(kind=PrincipalKind.SESSION_API_KEY), CID)
        self.assertEqual(decision.code, DecisionCode.DENY_NON_INDIVIDUAL)

    def test_read_does_not_require_canvas_authorizer(self):
        guard, _, _ = make_env(authorizer=None)
        decision = guard.authorize_read(jwt(), CID)
        self.assertTrue(decision.allowed)

    def test_read_missing_backend_fails_closed(self):
        guard, _, _ = make_env(backend=False)
        decision = guard.authorize_read(jwt(), CID)
        self.assertEqual(decision.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_hidden_row_not_readable(self):
        guard, _, _ = make_env(hidden=True)
        decision = guard.authorize_read(jwt(), CID)
        self.assertEqual(decision.code, DecisionCode.DENY_LIFECYCLE)


class QueuedDelayedRetriedTests(BaseCase):
    def _execution(self, guard, rev=7, actor="actor-alice", cid=None):
        return mod.DFExecution(
            subject="subj-alice",
            actor_id=actor,
            generation=1,
            expires_at=NOW + 3600.0,
            conversation_id=cid if cid is not None else CID,
            operation=mod.OperationKind.SEND_MESSAGE.value,
            pinned_rev=rev,
            command_id=None,
            admitted_at=NOW,
        )

    def test_revalidation_with_bound_execution_allows(self):
        guard, _, _ = make_env(cid=CID)
        decision = guard.revalidate(CID, self._execution(guard))
        self.assertTrue(decision.allowed, decision.code)

    def test_revalidation_without_execution_refuses(self):
        # No owner-from-DB-as-caller: a bare revalidate is refused.
        guard, _, _ = make_env(cid=CID)
        decision = guard.revalidate(CID, None)
        self.assertEqual(decision.code, DecisionCode.DENY_MISSING_EXECUTION)

    def test_revalidation_stale_revision_refuses(self):
        guard, store, _ = make_env(rev=9, cid=CID)
        decision = guard.revalidate(CID, self._execution(guard, rev=7))
        self.assertEqual(decision.code, DecisionCode.DENY_STALE_REVISION)

    def test_revalidation_non_owner_execution_refuses(self):
        guard, _, _ = make_env(owner="actor-bob", cid=CID)
        decision = guard.revalidate(
            CID, self._execution(guard, actor="actor-alice")
        )
        self.assertEqual(decision.code, DecisionCode.DENY_NOT_OWNER)

    def test_revalidation_expired_execution_refuses(self):
        guard, _, _ = make_env(cid=CID)
        execution = mod.DFExecution(
            subject="subj-alice", actor_id="actor-alice", generation=1,
            expires_at=NOW - 1, conversation_id=CID,
            operation=mod.OperationKind.SEND_MESSAGE.value,
            pinned_rev=7, command_id=None, admitted_at=NOW,
        )
        decision = guard.revalidate(CID, execution)
        self.assertEqual(decision.code, DecisionCode.DENY_SESSION_REVOKED)

    def test_revalidation_rotated_binding_refuses(self):
        guard, _, directory = make_env(cid=CID)
        directory.rotate("actor-alice", 2)
        decision = guard.revalidate(CID, self._execution(guard))
        self.assertEqual(decision.code, DecisionCode.DENY_SESSION_ROTATED)

    def test_revalidation_mismatched_conversation_refuses(self):
        guard, _, _ = make_env(cid=CID)
        decision = guard.revalidate(
            CID, self._execution(guard, cid="canvas:other")
        )
        self.assertEqual(decision.code, DecisionCode.DENY_EXECUTION_MISMATCH)


class HeaderPinTests(BaseCase):
    def test_pins_parsed_strictly(self):
        rev, cmd, malformed = mod.df_pins_from_headers(
            fakes.Headers([( "x-df-claim-rev", "7"), ("x-df-command-id", " cmd-9 ")])
        )
        self.assertFalse(malformed)
        self.assertEqual(rev, 7)
        self.assertEqual(cmd, "cmd-9")

        rev, cmd, malformed = mod.df_pins_from_headers(
            fakes.Headers([("x-df-claim-rev", "abc")])
        )
        self.assertTrue(malformed)
        self.assertIsNone(rev)

        rev, cmd, malformed = mod.df_pins_from_headers(fakes.Headers([]))
        self.assertFalse(malformed)  # missing pin: guard denies malformed separately
        self.assertIsNone(rev)
        self.assertIsNone(cmd)

        rev, cmd, malformed = mod.df_pins_from_headers(
            fakes.Headers([("x-df-command-id", "   ")])
        )
        self.assertTrue(malformed)  # blank command id is malformed
        self.assertIsNone(cmd)

    def test_duplicate_pin_headers_fail_closed(self):
        rev, cmd, malformed = mod.df_pins_from_headers(
            fakes.Headers(
                [("x-df-claim-rev", "7"), ("x-df-claim-rev", "8")]
            )
        )
        self.assertTrue(malformed)
        self.assertIsNone(rev)

        _, _, malformed = mod.df_pins_from_headers(
            fakes.Headers(
                [("x-df-command-id", "a"), ("x-df-command-id", "b")]
            )
        )
        self.assertTrue(malformed)

    def test_headers_are_never_identity(self):
        # df_caller_principal only consults the Authorization bearer (and
        # refuses mixed presentations); there is no API anywhere in the
        # module that reads an actor from headers.
        src = open(fakes._MODULE_PATH, "rb").read().decode("utf-8")
        for forbidden in ("x-actor", "x-user", "x-forwarded-user",
                          "remote-user", "x-caller"):
            self.assertNotIn(forbidden, src.lower())


class CanonicalIdTests(BaseCase):
    def test_canonical_form(self):
        import uuid

        u = uuid.UUID(int=5)
        self.assertEqual(mod.canonical_conversation_id(u), f"canvas:{u}")
        self.assertEqual(mod.canonical_conversation_id(str(u)), f"canvas:{u}")
        self.assertEqual(mod.canonical_conversation_id(f"canvas:{u}"), f"canvas:{u}")
        self.assertIsNone(mod.canonical_conversation_id(u.hex))

    def test_non_uuid_refused(self):
        for bad in ("", "  ", "conv-1", None, 5, "canvas:", "canvas:zzz"):
            self.assertIsNone(mod.canonical_conversation_id(bad), f"bad={bad!r}")


class MixedCredentialsTests(BaseCase):
    class _Req:
        def __init__(self, headers):
            self.headers = headers

    def test_mixed_bearer_and_session_key_refused(self):
        req = self._Req(
            fakes.Headers(
                [("authorization", "bearer tok"),
                 ("x-session-api-key", "shared")]
            )
        )
        with self.assertRaises(mod.MixedCredentials):
            mod.df_caller_principal(req, config=None)

    def test_bearer_alone_reaches_authenticate(self):
        req = self._Req(fakes.Headers([("authorization", "bearer tok")]))
        # Stubbed authenticate returns None -> principal None (denied).
        self.assertIsNone(mod.df_caller_principal(req, config=None))

    def test_session_key_alone_not_mixed(self):
        req = self._Req(fakes.Headers([("x-session-api-key", "shared")]))
        # Not mixed; authenticate (stubbed) returns None -> None principal.
        self.assertIsNone(mod.df_caller_principal(req, config=None))


class ExecutionGateTests(BaseCase):
    def _bound(self, guard, cid=CID, operation=None, expires=NOW + 3600.0):
        execution = mod.DFExecution(
            subject="subj-alice", actor_id="actor-alice", generation=1,
            expires_at=expires, conversation_id=cid,
            operation=(operation or mod.OperationKind.SEND_MESSAGE).value,
            pinned_rev=7, command_id=None, admitted_at=NOW,
        )
        return mod.bind_execution(execution)

    def test_inert_when_enforcement_disabled(self):
        guard, _, _ = make_env(cid=CID)
        hold, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE
        )
        self.assertTrue(decision.allowed)
        self.assertIsNone(hold)

    def test_missing_execution_refused_when_enabled(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        _, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE
        )
        self.assertEqual(decision.code, DecisionCode.DENY_MISSING_EXECUTION)

    def test_mismatched_conversation_or_operation_refused(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        self._bound(guard)
        _, decision = guard.require_execution(
            "canvas:deadbeef", mod.OperationKind.SEND_MESSAGE
        )
        self.assertEqual(decision.code, DecisionCode.DENY_EXECUTION_MISMATCH)
        _, decision = guard.require_execution(
            CID, mod.OperationKind.INTERRUPT
        )
        self.assertEqual(decision.code, DecisionCode.DENY_EXECUTION_MISMATCH)

    def test_expired_execution_refused(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        self._bound(guard, expires=NOW - 1)
        _, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE
        )
        self.assertEqual(decision.code, DecisionCode.DENY_SESSION_REVOKED)

    def test_hold_capability_required_strict(self):
        store = fakes.Store()
        store.rows[CID] = fakes.FakeRow(CID, owner="actor-alice", rev=7)
        store.grants = {("f1", "actor-alice", "w1"): {"Read", "Manage"}}
        no_hold = fakes.FakeBackend(store, can_hold=False)
        directory = fakes.FakeDirectory(mod)
        directory.add("subj-alice", "actor-alice")
        guard = mod.DFOwnershipGuard(
            no_hold, directory, fakes.FakeAuthorizer(True),
            wall_clock=fakes.FixedClock(NOW),
        )
        mod.set_enforcement_enabled(True)
        self._bound(guard)
        _, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE, strict_hold=True
        )
        self.assertEqual(decision.code, DecisionCode.DENY_EFFECT_UNGUARDED)
        # Non-strict: admission recheck passes without a hold.
        _, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE, strict_hold=False
        )
        self.assertTrue(decision.allowed)

    def test_hold_used_through_effect_when_supported(self):
        store = fakes.Store()
        store.rows[CID] = fakes.FakeRow(CID, owner="actor-alice", rev=7)
        store.grants = {("f1", "actor-alice", "w1"): {"Read", "Manage"}}
        log = []
        backend = fakes.FakeBackend(store, hold_log=log)
        directory = fakes.FakeDirectory(mod)
        directory.add("subj-alice", "actor-alice")
        guard = mod.DFOwnershipGuard(
            backend, directory, fakes.FakeAuthorizer(True),
            wall_clock=fakes.FixedClock(NOW),
        )
        mod.set_enforcement_enabled(True)
        self._bound(guard)
        hold, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE, strict_hold=True
        )
        self.assertTrue(decision.allowed)
        self.assertIsNotNone(hold)
        with hold:
            pass  # synchronous effect under the authority lock
        self.assertEqual(log, ["hold-enter", "hold-exit"])

    def test_execution_reset_restores_previous(self):
        guard, _, _ = make_env(cid=CID)
        token = self._bound(guard)
        self.assertIsNotNone(mod.current_execution())
        mod.reset_execution(token)
        self.assertIsNone(mod.current_execution())

    def test_delayed_action_loses_native_policy_or_grant(self):
        guard, store, _ = make_env()
        mod.set_enforcement_enabled(True)
        self._bound(guard, operation=OperationKind.PAUSE)
        self.assertTrue(guard.require_execution(CID, OperationKind.PAUSE)[1].allowed)
        guard._canvas_authorizer.verdict = False
        self.assertEqual(guard.require_execution(CID, OperationKind.PAUSE)[1].code,
                         DecisionCode.DENY_CANVAS_OPERATION)
        guard._canvas_authorizer.verdict = True
        store.grants.clear()
        self.assertEqual(guard.require_execution(CID, OperationKind.PAUSE)[1].code,
                         DecisionCode.DENY_NO_GRANT)

    def test_follow_on_effects_use_explicit_map(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        # A goal-loop nudge is a SEND_MESSAGE effect of an admitted goal run.
        goal_exec = mod.DFExecution(
            subject="subj-alice", actor_id="actor-alice", generation=1,
            expires_at=NOW + 3600.0, conversation_id=CID,
            operation=mod.OperationKind.START_GOAL.value,
            pinned_rev=7, command_id=None, admitted_at=NOW,
        )
        mod.bind_execution(goal_exec)
        _, decision = guard.require_execution(
            CID, mod.OperationKind.SEND_MESSAGE
        )
        self.assertTrue(decision.allowed, decision.code)
        # But the same execution may not drive a control.
        _, decision = guard.require_execution(
            CID, mod.OperationKind.INTERRUPT
        )
        self.assertEqual(decision.code, DecisionCode.DENY_EXECUTION_MISMATCH)


class SdkGateTests(BaseCase):
    def test_inert_without_enforcement(self):
        hold, decision = mod.sdk_user_message_gate(CID)
        self.assertTrue(decision.allowed)
        self.assertIsNone(hold)

    def test_enabled_without_shared_guard_fails_closed(self):
        mod.set_enforcement_enabled(True)
        _, decision = mod.sdk_user_message_gate(CID)
        self.assertEqual(decision.code, DecisionCode.DENY_AUTHORITY_UNAVAILABLE)

    def test_enabled_without_execution_refuses(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        mod.set_shared_guard(guard)
        _, decision = mod.sdk_user_message_gate(CID)
        self.assertEqual(decision.code, DecisionCode.DENY_MISSING_EXECUTION)

    def test_enabled_with_bound_execution_and_hold_allows(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        mod.set_shared_guard(guard)
        execution = mod.DFExecution(
            subject="subj-alice", actor_id="actor-alice", generation=1,
            expires_at=NOW + 3600.0, conversation_id=CID,
            operation=mod.OperationKind.SEND_MESSAGE.value,
            pinned_rev=7, command_id=None, admitted_at=NOW,
        )
        mod.bind_execution(execution)
        hold, decision = mod.sdk_user_message_gate(CID)
        self.assertTrue(decision.allowed, decision.code)
        self.assertIsNotNone(hold)

    def test_non_canonical_id_refused(self):
        guard, _, _ = make_env(cid=CID)
        mod.set_enforcement_enabled(True)
        mod.set_shared_guard(guard)
        _, decision = mod.sdk_user_message_gate("not-a-uuid")
        self.assertEqual(decision.code, DecisionCode.DENY_MALFORMED_COMMAND)


class BulkRefuseTests(BaseCase):
    def test_bulk_refuse_denies(self):
        from openhands.sdk.errors import Unauthenticated

        with self.assertRaises(Unauthenticated):
            mod.df_bulk_refuse(request=None)


class PrincipalTranslationTests(BaseCase):
    def test_kind_mapping(self):
        class AuthPrincipal:
            def __init__(self, kind, subject=None, expires_at=None):
                self.kind = kind
                self.subject = subject
                self.expires_at = expires_at

        mapped = mod.principal_from_auth(
            AuthPrincipal("jwt", subject="s", expires_at=1.0))
        self.assertEqual(mapped.kind, PrincipalKind.JWT)
        self.assertEqual(mapped.subject, "s")
        mapped = mod.principal_from_auth(AuthPrincipal("session_api_key"))
        self.assertEqual(mapped.kind, PrincipalKind.SESSION_API_KEY)
        mapped = mod.principal_from_auth(AuthPrincipal("internal"))
        self.assertEqual(mapped.kind, PrincipalKind.INTERNAL)
        mapped = mod.principal_from_auth(AuthPrincipal("anonymous"))
        self.assertEqual(mapped.kind, PrincipalKind.ANONYMOUS)
        mapped = mod.principal_from_auth(AuthPrincipal("weird"))
        self.assertEqual(mapped.kind, PrincipalKind.ANONYMOUS)


if __name__ == "__main__":
    unittest.main()
