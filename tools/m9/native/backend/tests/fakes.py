"""Synthetic fakes for the M9 native-backend guard tests.

Everything here is synthetic: in-memory claim rows, in-memory bindings,
fixed clocks. No PostgreSQL, no network, no genuine package import.
"""

from __future__ import annotations

import importlib.util
import sys
import types
from pathlib import Path

# --- stub the genuine package surface df_ownership imports ---------------

if "fastapi" not in sys.modules:
    # Only what df_ownership touches at import time. ``Depends`` is used
    # lazily inside df_control (production wiring only) and is stubbed too
    # so even that path cannot reach a real framework in tests.
    fastapi_stub = types.ModuleType("fastapi")

    class Request:  # annotation target only
        pass

    def Depends(dependency=None):  # sentinel; never evaluated here
        return dependency

    fastapi_stub.Request = Request
    fastapi_stub.Depends = Depends
    sys.modules.setdefault("fastapi", fastapi_stub)

if "openhands.agent_server" not in sys.modules:
    # Lazy-import targets inside df_ownership wiring helpers. Stubbed so
    # tests never touch genuine packages.
    agent_server_pkg = types.ModuleType("openhands.agent_server")
    auth_stub = types.ModuleType("openhands.agent_server.auth")

    def _authenticate(config, *presented, bearer_token=None, scope=None):
        return None

    auth_stub.authenticate = _authenticate
    dependencies_stub = types.ModuleType("openhands.agent_server.dependencies")

    def _get_config():
        return None

    dependencies_stub.get_config = _get_config
    agent_server_pkg.auth = auth_stub
    agent_server_pkg.dependencies = dependencies_stub
    sys.modules.setdefault("openhands.agent_server", agent_server_pkg)
    sys.modules.setdefault("openhands.agent_server.auth", auth_stub)
    sys.modules.setdefault(
        "openhands.agent_server.dependencies", dependencies_stub
    )

if "openhands.sdk.errors" not in sys.modules:
    openhands_pkg = types.ModuleType("openhands")
    sdk_pkg = types.ModuleType("openhands.sdk")
    errors_mod = types.ModuleType("openhands.sdk.errors")

    class Unauthenticated(Exception):
        pass

    errors_mod.Unauthenticated = Unauthenticated
    sdk_pkg.errors = errors_mod
    openhands_pkg.sdk = sdk_pkg
    sys.modules.setdefault("openhands", openhands_pkg)
    sys.modules.setdefault("openhands.sdk", sdk_pkg)
    sys.modules.setdefault("openhands.sdk.errors", errors_mod)

_MODULE_PATH = (
    Path(__file__).resolve().parent.parent
    / "patch"
    / "new"
    / "openhands"
    / "agent_server"
    / "df_ownership.py"
)


def load_guard_module():
    """Load df_ownership.py standalone from the patch artifact tree."""
    spec = importlib.util.spec_from_file_location("df_ownership_under_test", _MODULE_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules["df_ownership_under_test"] = module
    spec.loader.exec_module(module)
    return module


# --- synthetic authority --------------------------------------------------


class FakeRow:
    """Mutable synthetic claim row."""

    def __init__(self, cid, forest="f1", workspace="w1", owner=None, rev=0,
                 hidden=False, archived=False):
        self.cid = cid
        self.forest = forest
        self.workspace = workspace
        self.owner = owner
        self.rev = rev
        self.hidden = hidden
        self.archived = archived


class FakeTx:
    def __init__(self, store):
        self._store = store
        self._begun = False
        self._done = False

    def begin(self):
        if self._begun or self._done:
            raise RuntimeError("tx misuse")
        self._begun = True

    def _check(self):
        if not self._begun or self._done:
            raise RuntimeError("tx misuse")

    def lock_conversation(self, conversation_id):
        self._check()
        mod = sys.modules["df_ownership_under_test"]
        row = self._store.rows.get(conversation_id)
        if row is None:
            return None
        return mod.DFAuthorityRow(
            conversation_id=row.cid,
            forest_id=row.forest,
            workspace_id=row.workspace,
            owner_id=row.owner,
            claim_rev=row.rev,
            hidden=row.hidden,
            archived=row.archived,
        )

    def lock_membership(self, forest_id, actor_id, workspace_id):
        self._check()
        return set(self._store.grants.get((forest_id, actor_id, workspace_id), set()))

    def execute(self, sql, params):
        self._check()

    def commit(self):
        self._check()
        self._done = True

    def rollback(self):
        self._check()
        self._done = True


class FakeBackend:
    def __init__(self, store, hold_log=None, can_hold=True):
        self._store = store
        self._hold_log = hold_log if hold_log is not None else []
        if not can_hold:
            # getattr-based capability detection sees None -> refuse.
            self.hold = None

    def transaction(self):
        return FakeTx(self._store)

    def hold(self, execution):
        # Synthetic authority hold through the synchronous effect.
        return HoldContext(self._hold_log)


class Store:
    def __init__(self):
        self.rows = {}
        self.grants = {}


class FakeDirectory:
    """subject -> SubjectBinding; generation per actor."""

    def __init__(self, module):
        self._mod = module
        self._by_subject = {}
        self._by_actor = {}

    def add(self, subject, actor_id, generation=1):
        binding = self._mod.SubjectBinding(actor_id=actor_id, generation=generation)
        self._by_subject[subject] = binding
        self._by_actor[actor_id] = binding

    def rotate(self, actor_id, new_generation):
        binding = self._by_actor[actor_id]
        fresh = self._mod.SubjectBinding(actor_id=actor_id, generation=new_generation)
        self._by_actor[actor_id] = fresh
        for subject, existing in list(self._by_subject.items()):
            if existing.actor_id == actor_id:
                self._by_subject[subject] = fresh

    def remove_actor(self, actor_id):
        self._by_actor.pop(actor_id, None)
        for subject, existing in list(self._by_subject.items()):
            if existing.actor_id == actor_id:
                del self._by_subject[subject]

    def lookup(self, jwt_subject):
        return self._by_subject.get(jwt_subject)

    def lookup_actor(self, actor_id):
        return self._by_actor.get(actor_id)


class FakeAuthorizer:
    def __init__(self, verdict=True):
        self.verdict = verdict
        self.calls = []

    def check(self, facts):
        self.calls.append(facts)
        if isinstance(self.verdict, Exception):
            raise self.verdict
        return self.verdict


class FixedClock:
    def __init__(self, now=1000.0):
        self.now = now

    def __call__(self):
        return self.now


class Headers:
    """Synthetic header mapping with duplicate-aware getlist/get."""

    def __init__(self, pairs=None):
        # pairs: list of (name, value) — duplicates preserved in order.
        self._pairs = [(str(k).lower(), v) for k, v in (pairs or [])]

    def get(self, name, default=None):
        name = name.lower()
        for k, v in self._pairs:
            if k == name:
                return v
        return default

    def getlist(self, name):
        name = name.lower()
        return [v for k, v in self._pairs if k == name]


class HoldContext:
    """Synthetic authority hold: records enter/exit for assertions."""

    def __init__(self, log):
        self._log = log

    def __enter__(self):
        self._log.append("hold-enter")
        return self

    def __exit__(self, *exc):
        self._log.append("hold-exit")
        return False
