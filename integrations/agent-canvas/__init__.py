"""DarkForest N-workstream: isolated Agent Canvas ownership-enforcement integration.

STATUS: ISOLATED MOCK-CONTRACT MODULE (N2). Static round; tests run only in
the bounded private slot. NOT connected to any Canvas runtime. Real Canvas
direct enforcement remains REQUIRED and BLOCKED until the genuine path is
executed (README.md §5).

Imports: standard library only, Python 3.10+. No openhands/Canvas imports, no
downloads, no runtime interaction, no PostgreSQL execution in this workspace.

Import note: the directory name `agent-canvas` is hyphenated, so import this
package through `integrations/agent-canvas/bootstrap.load()` which registers
it as `agent_canvas` from this exact directory. No symlinks, no installation.
"""

from agent_canvas.canvas_contract import (  # noqa: F401
    CanvasOperationAuthorizer,
    DecisionCode,
    GuardDecision,
    GuardedFacts,
    GuardedHandoff,
    OperationKind,
    RemoteOutcomeUnknown,
    is_protected_op,
    is_read_op,
)
from agent_canvas.identity import (  # noqa: F401
    BindingRegistry,
    IndividualIdentityPolicy,
    PrincipalKind,
    ServerSessionResolver,
    ServerVerifiedPrincipal,
)
from agent_canvas.ownership_guard import (  # noqa: F401
    GuardStore,
    GuardTransaction,
    OwnershipGuard,
    validate_command_shape,
)
from agent_canvas.mutation_boundary import (  # noqa: F401
    CanvasMutationAdvisor,
    InMemoryReceiptSink,
    QueuedCommand,
    ReceiptSink,
)
from agent_canvas.pg_store import (  # noqa: F401
    CanvasGuardSql,
    PostgresGuardStore,
)

__all__ = [
    "BindingRegistry",
    "CanvasGuardSql",
    "CanvasMutationAdvisor",
    "CanvasOperationAuthorizer",
    "DecisionCode",
    "GuardDecision",
    "GuardStore",
    "GuardTransaction",
    "GuardedFacts",
    "GuardedHandoff",
    "IndividualIdentityPolicy",
    "InMemoryReceiptSink",
    "OperationKind",
    "OwnershipGuard",
    "PostgresGuardStore",
    "PrincipalKind",
    "QueuedCommand",
    "ReceiptSink",
    "RemoteOutcomeUnknown",
    "ServerSessionResolver",
    "ServerVerifiedPrincipal",
    "is_protected_op",
    "is_read_op",
    "validate_command_shape",
]
