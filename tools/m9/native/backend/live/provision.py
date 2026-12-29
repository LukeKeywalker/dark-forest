"""Synthetic, idempotent provisioning for the isolated M9 acceptance DB.

Everything inserted comes from an explicit coordinator-owned spec: scope
row, individuals, interactive/dispatch bearer digests, private_auth
sessions, DF membership grants, native operation access, profiles and
optionally seeded conversations. TEST-SCOPED ONLY:

* digests, not raw tokens, are ever stored or accepted here (the gateway /
  coordinator holds the bearer tokens; only SHA-256 digests land in the DB);
* identities are synthetic fixtures (charset-validated), never real user
  data; no messages, transcripts or real IDs are accepted or emitted;
* all statements are parameterized; values are never interpolated into SQL.

The spec is validated before any SQL runs; a malformed spec raises
``ProvisionSpecError`` and nothing is written.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from uuid import UUID

_ACTOR = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
_HEX64 = re.compile(r"^[0-9a-f]{64}$")
_GRANTS = frozenset({"Read", "Claim", "Plant", "Manage"})
_OPERATIONS = frozenset({"events", "pause", "interrupt", "run"})
_FOREST = "main"
_WORKSPACE = "mirror"


class ProvisionSpecError(ValueError):
    """Malformed spec. Message never contains spec values."""


@dataclass(frozen=True)
class IdentitySpec:
    actor: str
    subject: str
    identity_ref: str            # canonical UUID string
    session_token_digest: str    # sha256 hex of the gateway session token
    interactive_jwt_digest: str  # sha256 hex of the interactive Canvas JWT
    dispatch_jwt_digest: str | None = None
    grants: frozenset = frozenset({"Read"})
    operations: frozenset = frozenset()
    session_ttl_seconds: int = 3600


@dataclass(frozen=True)
class ConversationSpec:
    conversation_id: str         # canonical hyphenated UUID (stored as canvas:<uuid>)
    owner: str | None = None     # must be a provisioned actor or None
    claim_rev: int = 0


@dataclass(frozen=True)
class ProfileSpec:
    alias: str
    profile_id: str


@dataclass(frozen=True)
class ProvisionSpec:
    scope_id: str                # canonical UUID string
    workspace: str               # absolute path
    canvas_origin: str           # https:// origin
    identities: tuple[IdentitySpec, ...]
    conversations: tuple[ConversationSpec, ...] = ()
    profiles: tuple[ProfileSpec, ...] = ()
    observer_digests: frozenset = frozenset()


def _canonical_uuid(value, name):
    try:
        canonical = isinstance(value, str) and str(UUID(value)) == value
    except ValueError:
        canonical = False
    if not canonical:
        raise ProvisionSpecError(f"{name} must be a canonical UUID string")
    return value


def validate_spec(spec: ProvisionSpec) -> None:
    if not isinstance(spec, ProvisionSpec):
        raise ProvisionSpecError("spec must be a ProvisionSpec")
    _canonical_uuid(spec.scope_id, "scope_id")
    if not isinstance(spec.workspace, str) or not spec.workspace.startswith("/"):
        raise ProvisionSpecError("workspace must be an absolute path")
    if not isinstance(spec.canvas_origin, str) or not spec.canvas_origin.startswith("https://"):
        raise ProvisionSpecError("canvas_origin must be an https origin")
    if not spec.identities:
        raise ProvisionSpecError("at least one identity is required")
    actors = set()
    subjects = set()
    references = set()
    digests = set()
    for identity in spec.identities:
        if not _ACTOR.match(identity.actor):
            raise ProvisionSpecError("actor has an invalid charset or length")
        if not isinstance(identity.subject, str) or not 1 <= len(identity.subject) <= 256:
            raise ProvisionSpecError("subject length out of bounds")
        _canonical_uuid(identity.identity_ref, "identity_ref")
        for digest_name in ("session_token_digest", "interactive_jwt_digest"):
            value = getattr(identity, digest_name)
            if not isinstance(value, str) or not _HEX64.match(value):
                raise ProvisionSpecError(f"{digest_name} must be 64-char lowercase hex")
        if identity.dispatch_jwt_digest is not None and (
            not isinstance(identity.dispatch_jwt_digest, str)
            or not _HEX64.match(identity.dispatch_jwt_digest)
        ):
            raise ProvisionSpecError("dispatch_jwt_digest must be 64-char lowercase hex or None")
        if not isinstance(identity.grants, frozenset) or not identity.grants <= _GRANTS:
            raise ProvisionSpecError("grants must be a subset of the DF grant vocabulary")
        if not isinstance(identity.operations, frozenset) or not identity.operations <= _OPERATIONS:
            raise ProvisionSpecError("operations must be a subset of the native operation vocabulary")
        if not isinstance(identity.session_ttl_seconds, int) or identity.session_ttl_seconds <= 0:
            raise ProvisionSpecError("session_ttl_seconds must be a positive integer")
        if identity.actor in actors or identity.subject in subjects or identity.identity_ref in references:
            raise ProvisionSpecError('individuals must be distinct')
        actors.add(identity.actor)
        subjects.add(identity.subject)
        references.add(identity.identity_ref)
        for value in (identity.session_token_digest, identity.interactive_jwt_digest, identity.dispatch_jwt_digest):
            if value is not None:
                if value in digests or value in spec.observer_digests:
                    raise ProvisionSpecError('credentials must be distinct')
                digests.add(value)
    for conversation in spec.conversations:
        _canonical_uuid(conversation.conversation_id, "conversation_id")
        if conversation.owner is not None and conversation.owner not in actors:
            raise ProvisionSpecError("conversation owner must be a provisioned actor or None")
        if not isinstance(conversation.claim_rev, int) or isinstance(conversation.claim_rev, bool) or conversation.claim_rev < 0:
            raise ProvisionSpecError("claim_rev must be a nonnegative integer")
        # The native write path requires 0 < rev for a pinned command.
        if conversation.owner is not None and conversation.claim_rev == 0:
            raise ProvisionSpecError("owned conversations need claim_rev >= 1 for write acceptance")
    for profile in spec.profiles:
        if not re.match(r"^[A-Za-z0-9._-]{1,32}$", profile.alias):
            raise ProvisionSpecError("profile alias has an invalid charset or length")
        if not isinstance(profile.profile_id, str) or not 1 <= len(profile.profile_id) <= 256:
            raise ProvisionSpecError("profile_id length out of bounds")
    for digest in spec.observer_digests:
        if not isinstance(digest, str) or not _HEX64.match(digest):
            raise ProvisionSpecError("observer digests must be 64-char lowercase hex")


def statements(spec: ProvisionSpec) -> list[tuple[str, tuple]]:
    """Idempotent, parameterized statement list for ONE transaction.

    Order matters: scope/profiles/individuals before the rows that join to
    them; grants before the m9.active-dependent seeds.
    """
    validate_spec(spec)
    out: list[tuple[str, tuple]] = []
    out.append((
        """INSERT INTO forests(forest_id) VALUES (%s) ON CONFLICT DO NOTHING""",
        (_FOREST,),
    ))
    out.append((
        """INSERT INTO workspaces(forest_id, workspace_id) VALUES (%s, %s)
           ON CONFLICT DO NOTHING""",
        (_FOREST, _WORKSPACE),
    ))
    out.append((
        """INSERT INTO m9.scope(singleton, scope_id, workspace, canvas_origin, enabled)
           VALUES (true, %s, %s, %s, true)
           ON CONFLICT (singleton) DO UPDATE
           SET scope_id = EXCLUDED.scope_id, workspace = EXCLUDED.workspace,
               canvas_origin = EXCLUDED.canvas_origin, enabled = true""",
        (spec.scope_id, spec.workspace, spec.canvas_origin),
    ))
    for profile in spec.profiles:
        out.append((
            """INSERT INTO m9.profiles(alias, profile_id) VALUES (%s, %s)
               ON CONFLICT (alias) DO UPDATE SET profile_id = EXCLUDED.profile_id""",
            (profile.alias, profile.profile_id),
        ))
    for identity in spec.identities:
        out.append((
            """INSERT INTO m9.individuals(actor, subject, identity_ref, token_digest, enabled)
               VALUES (%s, %s, %s, %s, true)
               ON CONFLICT (actor) DO UPDATE
               SET subject = EXCLUDED.subject, identity_ref = EXCLUDED.identity_ref,
                   token_digest = EXCLUDED.token_digest, enabled = true""",
            (identity.actor, identity.subject, identity.identity_ref,
             identity.session_token_digest),
        ))
        out.append((
            """INSERT INTO private_auth.sessions(token_digest, actor, expires_at, revoked_at)
               VALUES (%s, %s, clock_timestamp() + make_interval(secs => %s), NULL)
               ON CONFLICT (token_digest) DO UPDATE
               SET actor = EXCLUDED.actor, expires_at = EXCLUDED.expires_at,
                   revoked_at = NULL""",
            (identity.session_token_digest, identity.actor, identity.session_ttl_seconds),
        ))
        out.append((
            """INSERT INTO m9.bearers(identity_ref, purpose, jwt_digest)
               VALUES (%s, 'interactive', %s)
               ON CONFLICT (identity_ref, purpose) DO UPDATE
               SET jwt_digest = EXCLUDED.jwt_digest""",
            (identity.identity_ref, identity.interactive_jwt_digest),
        ))
        if identity.dispatch_jwt_digest is not None:
            out.append((
                """INSERT INTO m9.bearers(identity_ref, purpose, jwt_digest)
                   VALUES (%s, 'dispatch', %s)
                   ON CONFLICT (identity_ref, purpose) DO UPDATE
                   SET jwt_digest = EXCLUDED.jwt_digest""",
                (identity.identity_ref, identity.dispatch_jwt_digest),
            ))
        for grant in sorted(identity.grants):
            out.append((
                """INSERT INTO membership_grants(forest_id, actor_id, workspace_id, permission)
                   VALUES (%s, %s, %s, %s) ON CONFLICT DO NOTHING""",
                (_FOREST, identity.actor, _WORKSPACE, grant),
            ))
        for operation in sorted(identity.operations):
            out.append((
                """INSERT INTO m9.native_access(actor, operation) VALUES (%s, %s)
                   ON CONFLICT DO NOTHING""",
                (identity.actor, operation),
            ))
        for profile in spec.profiles:
            # Profile access is granted only to identities that hold the
            # plant/claim pair required by the m9.allowed view.
            if {"Plant", "Claim"} <= identity.grants:
                out.append((
                    """INSERT INTO m9.profile_access(actor, alias) VALUES (%s, %s)
                       ON CONFLICT DO NOTHING""",
                    (identity.actor, profile.alias),
                ))
    for conversation in spec.conversations:
        # DO NOTHING on purpose: the m9.claim_guard trigger rejects any
        # UPDATE of owner_id/claim_rev that is not a valid +1 claim
        # transition, so re-provisioning an existing id must fail loudly at
        # acceptance (revision mismatch), never silently re-point a row.
        out.append((
            """INSERT INTO conversations(conversation_id, forest_id, workspace_id,
                                         status, archived, hidden, owner_id, claim_rev)
               VALUES (%s, %s, %s, 'Settled', false, false, %s, %s)
               ON CONFLICT (conversation_id) DO NOTHING""",
            (f"canvas:{UUID(conversation.conversation_id)}", _FOREST, _WORKSPACE,
             conversation.owner, conversation.claim_rev),
        ))
    return out


def provision(conn, spec: ProvisionSpec) -> None:
    """Run the statement list on one open transactional connection.

    ``conn`` is a psycopg-style connection: ``conn.execute(sql, params)``
    and an enclosing ``conn.transaction()`` opened by the caller. Raises on
    the first failure; the caller's transaction rolls back everything.
    """
    for sql, params in statements(spec):
        conn.execute(sql, params)
