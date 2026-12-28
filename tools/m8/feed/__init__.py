"""M8 lane-A feed package: the transactional Canvas metadata Mirror.

Importable as ``tools.m8.feed`` from the repository root (namespace
packages; no ``__init__.py`` is required outside this directory). See
contract.md for the pinned contract, the closed error vocabulary and the
operator CLI. Stdlib library plus a thin opt-in CLI; the live observer
package is never imported by the library.
"""

from .mirror import (
    BATCH_LIMIT,
    MAX_CONVERSATIONS,
    MAX_DEPTH,
    STATES,
    STATUS_TABLE,
    ACTIVITIES,
    STATE_VERSION,
    TIME_STEP,
    Mirror,
    MirrorError,
    canonical_conversation_id,
    event_id,
    parse_timestamp,
)

__all__ = [
    "BATCH_LIMIT",
    "MAX_CONVERSATIONS",
    "MAX_DEPTH",
    "STATES",
    "STATUS_TABLE",
    "ACTIVITIES",
    "STATE_VERSION",
    "TIME_STEP",
    "Mirror",
    "MirrorError",
    "canonical_conversation_id",
    "event_id",
    "parse_timestamp",
]
