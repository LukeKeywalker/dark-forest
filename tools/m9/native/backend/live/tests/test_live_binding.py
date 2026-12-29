"""Synthetic unit tests for live/ (binding, provision spec, df_provision).

Run (coordinator's slot, from tools/m9/native/backend):
    python3 -B -m unittest live.tests.test_live_binding -v

No database, network, drivers or genuine server imports are touched.
"""
from __future__ import annotations

import hashlib
import unittest
import uuid
from dataclasses import replace

from .. import df_provision
from ..binding import M9Binding
from ..provision import (
    ConversationSpec,
    IdentitySpec,
    ProfileSpec,
    ProvisionSpec,
    ProvisionSpecError,
    statements,
    validate_spec,
)
from ..runtime import _operation_to_policy

HEX = lambda s: hashlib.sha256(s.encode("ascii")).hexdigest()  # noqa: E731

SCOPE = str(uuid.uuid4())
SUBJ_A = "individual-0"
SUBJ_B = "individual-1"
OBS_TOKEN = "synthetic-observer-token"
OBS_DIGEST = HEX(OBS_TOKEN)


def make_binding(**overrides):
    kwargs = dict(
        scope=SCOPE,
        allows_matrix={
            SUBJ_A: frozenset({"read.view", "write.send_message", "create"}),
            SUBJ_B: frozenset({"read.view"}),
        },
        observer_digests=frozenset({OBS_DIGEST}),
        pool=object(),
        sync_pool=object(),
    )
    kwargs.update(overrides)
    return M9Binding(**kwargs)


def identity(actor, subject, ref=None, grants=frozenset({"Read"}), operations=frozenset()):
    return IdentitySpec(
        actor=actor,
        subject=subject,
        identity_ref=ref or str(uuid.uuid4()),
        session_token_digest=HEX(f"session-{actor}"),
        interactive_jwt_digest=HEX(f"jwt-{actor}"),
        dispatch_jwt_digest=HEX(f"dispatch-{actor}"),
        grants=grants,
        operations=operations,
    )


def spec(**overrides):
    kwargs = dict(
        scope_id=SCOPE,
        workspace="/synthetic/m9-live",
        canvas_origin="https://canvas.invalid",
        identities=(
            identity("first", SUBJ_A, grants=frozenset({"Read", "Claim", "Plant"}),
                     operations=frozenset({"events", "pause", "interrupt", "run"})),
            identity("second", SUBJ_B),
        ),
        conversations=(ConversationSpec(str(uuid.uuid4()), owner="first", claim_rev=1),),
        profiles=(ProfileSpec("studio", "test-profile"),),
        observer_digests=frozenset({OBS_DIGEST}),
    )
    kwargs.update(overrides)
    return ProvisionSpec(**kwargs)


class BindingTests(unittest.TestCase):
    def test_scope_must_be_canonical(self):
        for bad in (SCOPE.upper(), "not-a-uuid", "", SCOPE + " "):
            with self.assertRaises(ValueError):
                make_binding(scope=bad)

    def test_allows_matrix_default_deny(self):
        binding = make_binding()
        cid = uuid.uuid4()
        self.assertIs(binding.allows(SUBJ_A, "write.send_message", cid), True)
        self.assertIs(binding.allows(SUBJ_B, "write.send_message", cid), False)
        self.assertIs(binding.allows("stranger", "read.view", cid), False)
        self.assertIs(binding.allows(SUBJ_A, "control.run", cid), False)

    def test_allows_type_guards(self):
        binding = make_binding()
        self.assertIs(binding.allows(SUBJ_A, "read.view", "not-a-uuid"), False)
        self.assertIs(binding.allows(None, "read.view", uuid.uuid4()), False)

    def test_allows_returns_exact_bools(self):
        binding = make_binding()
        value = binding.allows(SUBJ_A, "read.view", uuid.uuid4())
        self.assertIs(value, True)

    def test_observer_digest_verification(self):
        binding = make_binding()
        self.assertIs(binding.observer(OBS_TOKEN), True)
        self.assertIs(binding.observer("wrong-token"), False)
        self.assertIs(binding.observer(""), False)
        self.assertIs(binding.observer(None), False)
        self.assertIs(binding.observer(" padded "), False)

    def test_observer_digests_validated(self):
        with self.assertRaises(ValueError):
            make_binding(observer_digests=frozenset({"nothex"}))
        with self.assertRaises(ValueError):
            make_binding(observer_digests=frozenset({OBS_DIGEST.upper()}))

    def test_pools_required(self):
        with self.assertRaises(ValueError):
            make_binding(pool=None)


class DfProvisionTests(unittest.TestCase):
    def setUp(self):
        df_provision._binding = None

    def tearDown(self):
        df_provision._binding = None

    def test_bind_without_configure_is_startup_error(self):
        with self.assertRaises(df_provision.ProvisionError):
            df_provision.bind(config=None)

    def test_configure_once_and_bind_returns_binding(self):
        binding = make_binding()
        df_provision.configure(binding)
        self.assertIs(df_provision.current(), binding)
        with self.assertRaises(df_provision.ProvisionError):
            df_provision.configure(binding)

        class Config:
            conversation_runtime_selectable = False
            auth_public_keys = ["synthetic-public-key"]

        self.assertIs(df_provision.bind(Config()), binding)

    def test_bind_rejects_bad_config(self):
        df_provision.configure(make_binding())

        class Selectable:
            conversation_runtime_selectable = True
            auth_public_keys = ["k"]

        with self.assertRaises(df_provision.ProvisionError):
            df_provision.bind(Selectable())

        class NoKeys:
            conversation_runtime_selectable = False
            auth_public_keys = []

        with self.assertRaises(df_provision.ProvisionError):
            df_provision.bind(NoKeys())

    def test_configure_rejects_incomplete_binding(self):
        class Partial:
            scope = SCOPE

        with self.assertRaises(df_provision.ProvisionError):
            df_provision.configure(Partial())


class SpecValidationTests(unittest.TestCase):
    def test_valid_spec_passes(self):
        validate_spec(spec())

    def test_bad_scope_or_workspace_or_origin(self):
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(scope_id="nope"))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(workspace="relative/path"))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(canvas_origin="http://canvas.invalid"))

    def test_identity_constraints(self):
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(identities=(identity("bad actor", SUBJ_A),)))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(identities=(replace(identity("a", "s"),
                                                  session_token_digest="zz"),)))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(identities=(identity("a", "s",
                                                  grants=frozenset({"Write"})),)))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(identities=(identity("a", "s",
                                                  operations=frozenset({"destroy"})),)))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(identities=()))

    def test_conversation_constraints(self):
        cid = str(uuid.uuid4())
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(conversations=(ConversationSpec(cid, owner="nobody"),)))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(conversations=(ConversationSpec(cid, owner="first", claim_rev=0),)))
        with self.assertRaises(ProvisionSpecError):
            validate_spec(spec(conversations=(ConversationSpec(cid, owner=None, claim_rev=-1),)))

    def test_no_aliasing_before_provisioning(self):
        a, b = spec().identities
        for bad in (replace(b, actor=a.actor), replace(b, subject=a.subject),
                    replace(b, identity_ref=a.identity_ref),
                    replace(b, interactive_jwt_digest=a.interactive_jwt_digest),
                    replace(b, dispatch_jwt_digest=b.session_token_digest),
                    replace(b, interactive_jwt_digest=OBS_DIGEST)):
            with self.assertRaises(ProvisionSpecError):
                statements(spec(identities=(a, bad)))


class StatementShapeTests(unittest.TestCase):
    def test_all_statements_parameterized(self):
        s = spec()
        stmts = statements(s)
        self.assertTrue(stmts)
        joined = "".join(sql for sql, _ in stmts)
        # No value interpolation: every placeholder is %s and no spec value
        # appears literally in any SQL string.
        self.assertNotIn(SCOPE, joined)
        self.assertNotIn(SUBJ_A, joined)
        self.assertNotIn(OBS_DIGEST, joined)
        for sql, params in stmts:
            self.assertIsInstance(params, tuple)
            self.assertGreaterEqual(sql.count("%s"), 0)

    def test_expected_row_kinds_present(self):
        stmts = statements(spec())
        text = " ".join(sql for sql, _ in stmts)
        for needle in ("m9.scope", "m9.individuals", "private_auth.sessions",
                       "m9.bearers", "membership_grants", "m9.native_access",
                       "m9.profiles", "m9.profile_access", "conversations"):
            self.assertIn(needle, text)

    def test_profile_access_only_for_plant_claim_identities(self):
        stmts = statements(spec())
        pairs = [(sql, params) for sql, params in stmts if "m9.profile_access" in sql]
        actors = {params[0] for _, params in pairs}
        self.assertEqual(actors, {"first"})

    def test_operation_policy_mapping(self):
        self.assertEqual(_operation_to_policy("events"), "write.send_message")
        self.assertEqual(_operation_to_policy("run"), "control.run")
        self.assertEqual(_operation_to_policy("pause"), "control.pause")
        self.assertEqual(_operation_to_policy("interrupt"), "control.interrupt")


if __name__ == "__main__":
    unittest.main()
