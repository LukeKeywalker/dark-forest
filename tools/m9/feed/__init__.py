"""M9 root-discovery feed package: scoped discovery and metadata-only
mirroring of the authorized roots of ONE separate M9 workspace deployment
(fresh canonical UUID forestroot scope marker — never the M8 anchor),
with a durable independent queue/cursor.

Importable as ``tools.m9.feed`` from the repository root (namespace
packages; no ``__init__.py`` is required outside this directory). See
contract.md for the pinned contract, the ``/api/df-m9`` observer and
``/dark-forest/ingest`` delivery seams, the closed error vocabulary and
the honest limitations. Stdlib library plus a thin opt-in CLI bound to
the M9 observer Bearer and the distinct M9 ingest Bearer; the live
observer package is never imported, and M8 is never contacted.
"""

from .feed import (
    BATCH_LIMIT,
    DISCOVERY_LIMIT,
    MAX_CONVERSATIONS,
    MAX_DEPTH,
    SOURCE_PREFIX,
    STATES,
    STATUS_TABLE,
    ACTIVITIES,
    STATE_VERSION,
    TIME_STEP,
    FeedError,
    RootFeed,
    canonical_conversation_id,
    event_id,
    parse_timestamp,
)

__all__ = [
    "BATCH_LIMIT",
    "DISCOVERY_LIMIT",
    "MAX_CONVERSATIONS",
    "MAX_DEPTH",
    "SOURCE_PREFIX",
    "STATES",
    "STATUS_TABLE",
    "ACTIVITIES",
    "STATE_VERSION",
    "TIME_STEP",
    "FeedError",
    "RootFeed",
    "canonical_conversation_id",
    "event_id",
    "parse_timestamp",
]
