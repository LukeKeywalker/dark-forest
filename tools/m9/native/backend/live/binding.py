"""Concrete test-scoped M9 binding for ``df_native.install`` / ``app.state.df_m9``.

The binding is the ONLY authority object the native boundary consults. It
carries no request parsing and never infers an actor from anything a client
supplies: ``bridge/df_native.py`` resolves the actor exclusively from the
server-verified JWT subject plus the DB rows this lane provisions, and this
object answers only:

* ``scope``    — the canonical dedicated scope UUID string (one per process).
* ``allows``   — the NORMAL Canvas operation policy (test-scoped matrix,
                   default deny). DF grants/ownership are checked separately
                   by the bridge; this is the additional native layer and
                   must return exactly True or exactly False.
* ``observer`` — metadata-only credential verification for the scoped
                   roots/metadata endpoints; compares SHA-256 digests in
                   constant time and returns exactly True or False.
* ``pool`` / ``sync_pool`` — transactional connections supplied by the isolated driver.

Test-scoped means: every identity, digest, grant and conversation comes
from an explicit provision spec owned by the coordinator; nothing is
fabricated here, and a missing/unknown subject, operation or digest denies.
"""
from __future__ import annotations

import hashlib
import hmac
import re
from dataclasses import dataclass
from uuid import UUID

_HEX64 = re.compile(r"^[0-9a-f]{64}$")


def _canonical_scope(value) -> str:
    if not isinstance(value, str):
        raise ValueError("scope must be a string")
    if str(UUID(value)) != value:
        raise ValueError("scope must be the canonical lowercase UUID string")
    return value


@dataclass(frozen=True)
class M9Binding:
    """One process = one scope. Construct via ``runtime.build_binding``."""

    scope: str
    allows_matrix: dict          # subject -> frozenset(operations)
    observer_digests: frozenset  # 64-char lowercase hex digests
    pool: object                 # async transaction provider
    sync_pool: object            # sync transaction provider

    def __post_init__(self):
        object.__setattr__(self, "scope", _canonical_scope(self.scope))
        if not isinstance(self.allows_matrix, dict):
            raise ValueError("allows_matrix must be a mapping")
        for subject, operations in self.allows_matrix.items():
            if not isinstance(subject, str) or not subject.strip():
                raise ValueError("allows_matrix subject must be a non-empty string")
            if not isinstance(operations, frozenset):
                raise ValueError("allows_matrix operations must be a frozenset")
        if not isinstance(self.observer_digests, frozenset):
            raise ValueError("observer_digests must be a frozenset")
        for digest in self.observer_digests:
            if not isinstance(digest, str) or not _HEX64.match(digest):
                raise ValueError("observer digests must be 64-char lowercase hex")
        if self.pool is None or self.sync_pool is None:
            raise ValueError("both pools are required")

    # -- normal Canvas operation policy (test-scoped, default deny) --------

    def allows(self, subject, operation, conversation_uuid) -> bool:
        """Exactly True/False. Unknown subject/operation/shape denies.

        ``conversation_uuid`` is accepted for future per-conversation policy
        and type-checked here; the test matrix is subject/operation scoped.
        """
        if not isinstance(subject, str) or not isinstance(operation, str):
            return False
        if not isinstance(conversation_uuid, UUID):
            return False
        operations = self.allows_matrix.get(subject)
        if operations is None:
            return False
        return operation in operations

    # -- metadata-only observer credential ---------------------------------

    def observer(self, token) -> bool:
        """Exactly True/False; constant-time digest comparison."""
        if not isinstance(token, str) or not token or token != token.strip():
            return False
        try:
            presented = hashlib.sha256(token.encode("ascii")).hexdigest()
        except (UnicodeEncodeError, AttributeError):
            return False
        for known in self.observer_digests:
            if hmac.compare_digest(presented, known):
                return True
        return False
