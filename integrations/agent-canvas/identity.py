"""Server-verified individual identity + session binding (fail closed).

Rules ([M5-CANVAS-OWNER-20261224-0901] §2b):

* Identity comes ONLY from an injected SERVER-verified resolver of an opaque
  connection/session reference. A user-constructed principal is never proof:
  the guard has no API that accepts a principal directly.
* The session must resolve to the SAME subject AND actor AND generation that
  was captured at acceptance; generation rotation or identity switch between
  acceptance and dispatch makes the queued work stale (cancelled).
* Mandatory: individual kind (JWT subject), non-empty subject, FINITE
  unexpired expiry, session id, integer generation >= 0, sanctioned binding.
* Never accepted: shared bearer / session API keys, internal/service-only
  accounts, anonymous principals, client-provided labels, cached ownership.
* Missing or unknown binding denies; no silent auto-claim/transfer/release.

The subject -> actor mapping is deliberately NOT fabricated: the deployment
injects the sanctioned registry (the approved per-user Canvas identity binding
remains an open blocker). Empty registry => every subject denies.
"""

from __future__ import annotations

import math
import time
from dataclasses import dataclass
from enum import Enum
from typing import Callable, Mapping, Optional, Protocol


class PrincipalKind(Enum):
    JWT_SUBJECT = "jwt_subject"          # verified individual subject
    SESSION_API_KEY = "session_api_key"  # shared bearer: NOT individual
    INTERNAL = "internal"                # service-only: NOT individual
    ANONYMOUS = "anonymous"
    UNKNOWN = "unknown"


@dataclass(frozen=True)
class ServerVerifiedPrincipal:
    """A principal as verified by the SERVER for an opaque session ref."""

    kind: PrincipalKind
    subject: Optional[str] = None
    expires_at: Optional[float] = None  # epoch seconds; MUST be finite for JWT
    session_id: Optional[str] = None
    generation: Optional[int] = None


class ServerSessionResolver(Protocol):
    """Injected server-verified resolver of opaque connection/session refs.

    Returns None when the session is revoked/unknown/inactive. Must not be
    implemented by client-supplied data. Errors are treated as authority
    unavailable (fail closed).
    """

    def resolve(self, session_ref: object) -> Optional[ServerVerifiedPrincipal]: ...


@dataclass(frozen=True)
class IdentityResolution:
    """Outcome of one server-verified resolution attempt."""

    actor_id: Optional[str] = None
    subject: Optional[str] = None
    session_id: Optional[str] = None
    generation: Optional[int] = None
    denial: Optional[str] = None  # see DENIAL_* constants

    @property
    def ok(self) -> bool:
        return self.denial is None and self.actor_id is not None


# denial reasons (mapped to DecisionCode by the guard)
DENIAL_MISSING_REF = "missing_ref"
DENIAL_RESOLVER_ERROR = "resolver_error"
DENIAL_MALFORMED_PRINCIPAL = "malformed_principal"
DENIAL_INACTIVE_SESSION = "inactive_session"
DENIAL_NON_INDIVIDUAL = "non_individual"
DENIAL_NO_SUBJECT = "no_subject"
DENIAL_NO_FINITE_EXPIRY = "no_finite_expiry"
DENIAL_EXPIRED = "expired"
DENIAL_INVALID_SESSION = "invalid_session"
DENIAL_UNKNOWN_BINDING = "unknown_binding"


class BindingRegistry:
    """Sanctioned subject -> Dark Forest actor binding table (injected).

    Empty by default ON PURPOSE (open blocker). Unknown subjects always deny;
    bindings are added/removed only explicitly by the deployment.
    """

    def __init__(self, mapping: Optional[Mapping[str, str]] = None) -> None:
        self._mapping: dict = dict(mapping or {})

    def add(self, subject: str, actor_id: str) -> None:
        self._mapping[subject] = actor_id

    def lookup(self, subject: str) -> Optional[str]:
        return self._mapping.get(subject)

    def remove(self, subject: str) -> None:
        self._mapping.pop(subject, None)


def _wall_clock() -> float:
    return time.time()


class IndividualIdentityPolicy:
    """Resolve an opaque session ref into an individual actor, or deny."""

    def __init__(
        self,
        resolver: ServerSessionResolver,
        bindings: BindingRegistry,
        clock: Callable[[], float] = _wall_clock,
    ) -> None:
        if resolver is None:
            raise ValueError("a server-verified session resolver is mandatory")
        self._resolver = resolver
        self._bindings = bindings
        self._clock = clock

    def resolve(self, session_ref: object) -> IdentityResolution:
        if session_ref is None:
            return IdentityResolution(denial=DENIAL_MISSING_REF)
        try:
            principal = self._resolver.resolve(session_ref)
        except Exception:
            return IdentityResolution(denial=DENIAL_RESOLVER_ERROR)
        if principal is None:
            return IdentityResolution(denial=DENIAL_INACTIVE_SESSION)
        if not isinstance(principal, ServerVerifiedPrincipal):
            # malformed resolver output fails closed
            return IdentityResolution(denial=DENIAL_MALFORMED_PRINCIPAL)
        if principal.kind is not PrincipalKind.JWT_SUBJECT:
            # shared bearer / service-only / anonymous / unknown: never identity
            return IdentityResolution(denial=DENIAL_NON_INDIVIDUAL)
        subject = principal.subject
        if not isinstance(subject, str) or not subject.strip():
            return IdentityResolution(denial=DENIAL_NO_SUBJECT)
        expiry = principal.expires_at
        if isinstance(expiry, bool) or not isinstance(expiry, (int, float)):
            return IdentityResolution(denial=DENIAL_NO_FINITE_EXPIRY)
        if not math.isfinite(expiry):
            # NaN / +/-inf are NOT finite expiries and must not pass
            return IdentityResolution(denial=DENIAL_NO_FINITE_EXPIRY)
        if expiry <= self._clock():
            return IdentityResolution(denial=DENIAL_EXPIRED)
        session_id = principal.session_id
        generation = principal.generation
        if not isinstance(session_id, str) or not session_id.strip():
            return IdentityResolution(denial=DENIAL_INVALID_SESSION)
        if (
            not isinstance(generation, int)
            or isinstance(generation, bool)
            or generation < 0
        ):
            return IdentityResolution(denial=DENIAL_INVALID_SESSION)
        actor_id = self._bindings.lookup(subject)
        if not isinstance(actor_id, str) or not actor_id.strip():
            # revoked / missing / malformed binding denies
            return IdentityResolution(denial=DENIAL_UNKNOWN_BINDING)
        return IdentityResolution(
            actor_id=actor_id,
            subject=subject,
            session_id=session_id,
            generation=generation,
        )
