"""Isolated Agent Server 1.69.0 source addition; mount only on an M9-only server.

The native operator supplies app.state.df_m9: an async psycopg pool (.pool),
trusted normal Canvas policy (.allows(subject, operation, uuid) -> bool),
metadata-only credential verifier (.observer(token) -> bool), and .scope
(the canonical, dedicated scope UUID string). None is a fallback authority.
"""
from hashlib import sha256
from time import time
from uuid import UUID
import math

from fastapi import APIRouter, Depends, HTTPException, Request
from openhands.agent_server.auth import CredentialKind
from openhands.agent_server.dependencies import check_api_credential, get_conversation_service
from openhands.agent_server.models import StartConversationRequest

router = APIRouter(prefix="/api/df-m9")


def require(ok):
    if ok is not True:
        raise HTTPException(403, "unavailable")


def authority(request):
    binding = getattr(request.app.state, "df_m9", None)
    require(binding is not None and not request.query_params and
            not request.headers.getlist("x-session-api-key") and
            len(request.headers.getlist("authorization")) == 1)
    return binding


def digest(request):
    value = request.headers['authorization']
    scheme, _, secret = value.partition(' ')
    require(scheme == 'Bearer' and bool(secret) and secret == secret.strip())
    return sha256(secret.encode('ascii')).hexdigest()


def individual(p):
    require(p.kind is CredentialKind.JWT and isinstance(p.subject, str) and
            bool(p.subject.strip()) and p.subject.strip() == p.subject and
            isinstance(p.expires_at, (int, float)) and math.isfinite(p.expires_at) and
            p.expires_at > time())
    return p.subject


async def one(conn, sql, args):
    rows = await (await conn.execute(sql, args)).fetchmany(2)
    require(len(rows) == 1)
    return rows[0]


async def locked_target(conn, binding, principal, cid, jwt_digest):
    # The initiating session and its explicit profile choice must still be
    # live. Recheck after waiting for any concurrent change to the grant rows.
    subject = individual(principal)
    actor, = await one(conn, "SELECT actor_id FROM m9.dispatch WHERE uuid=%s AND subject=%s",
                       (str(cid), subject))
    await conn.execute("""SELECT permission FROM membership_grants WHERE forest_id='main'
        AND workspace_id='mirror' AND actor_id=%s ORDER BY permission FOR SHARE""", (actor,))
    await one(conn, """SELECT i.actor FROM m9.individuals i JOIN private_auth.sessions s
        ON s.token_digest=i.token_digest AND s.actor=i.actor JOIN m9.bearers b USING(identity_ref)
        JOIN m9.profile_access a ON a.actor=i.actor JOIN m9.profiles p USING(alias)
        JOIN m9.reservations r ON r.identity_ref=i.identity_ref AND r.profile_id=p.profile_id
        JOIN m9.scope d USING(scope_id) WHERE i.actor=%s AND r.uuid=%s AND b.jwt_digest=%s
        AND b.purpose='dispatch' AND i.subject=%s AND s.revoked_at IS NULL
        AND i.enabled AND d.enabled FOR SHARE OF i,s,b,a,p,d""", (actor,str(cid),jwt_digest,subject))
    path, profile = await one(conn, """SELECT workspace,profile_id FROM m9.dispatch
        WHERE uuid=%s AND subject=%s AND actor_id=%s AND scope_id::text=%s""",
        (str(cid), subject, actor, binding.scope))
    require(binding.allows(individual(principal), "create", cid))
    return path, profile


def witness(info, cid, scope, path, profile):
    require(info is not None and info.id == cid and info.parent_conversation_id is None and
            info.workspace.kind == "LocalWorkspace" and info.workspace.working_dir == path and
            info.tags.get("forestroot") == scope and info.launched_agent_profile is not None and
            str(info.launched_agent_profile.agent_profile_id) == profile)
    return dict(id=str(cid), scope=scope, workspace=path, profile_id=profile,
                parent=None, created=True)


@router.post("/conversations/{cid}", status_code=201)
async def plant(cid: UUID, request: Request, principal=Depends(check_api_credential),
                service=Depends(get_conversation_service)):
    """No caller-provided actor, path, profile, parent, tags, prompt or run."""
    binding = authority(request)
    try:
        # Commit single-use admission BEFORE the nontransactional SDK call.
        # A crash can strand one intent but cannot cause a second start.
        async with binding.pool.connection() as conn, conn.transaction():
            await locked_target(conn, binding, principal, cid, digest(request))
            await one(conn, """INSERT INTO m9.native_attempts(uuid) VALUES (%s)
                ON CONFLICT DO NOTHING RETURNING uuid""", (str(cid),))
        async with binding.pool.connection() as conn, conn.transaction():
            require(await service.get_conversation(cid) is None)
            path, profile = await locked_target(conn, binding, principal, cid, digest(request))
            start = StartConversationRequest.model_validate({
                "conversation_id": str(cid), "autotitle": False,
                "workspace": {"kind": "LocalWorkspace", "working_dir": path},
                "agent_profile_id": profile, "tags": {"forestroot": binding.scope},
            })
            info, is_new = await service.start_conversation(start)
            require(is_new)
            result = witness(info, cid, binding.scope, path, profile)
            await conn.execute("INSERT INTO m9.native_receipts(uuid) VALUES (%s)", (str(cid),))
        return result
    except Exception:
        raise HTTPException(503, "unconfirmed") from None


@router.get("/conversations/{cid}")
async def lookup(cid: UUID, request: Request, principal=Depends(check_api_credential),
                 service=Depends(get_conversation_service)):
    binding = authority(request)
    try:
        async with binding.pool.connection() as conn, conn.transaction():
            path, profile = await locked_target(conn, binding, principal, cid, digest(request))
            await one(conn, "SELECT uuid FROM m9.native_receipts WHERE uuid=%s", (str(cid),))
            return witness(await service.get_conversation(cid), cid, binding.scope, path, profile)
    except Exception:
        raise HTTPException(404, "unavailable") from None


def observer(request):
    binding = authority(request)
    scheme, _, token = request.headers["authorization"].partition(" ")
    require(scheme == "Bearer" and bool(token) and binding.observer(token))
    return binding


@router.get("/roots")
async def roots(request: Request):
    binding = observer(request)
    async with binding.pool.connection() as conn:
        rows = await (await conn.execute("""SELECT c.uuid,c.phase FROM creations c
            JOIN m9.native_receipts n USING(uuid) JOIN m9.reservations r USING(uuid)
            JOIN m9.scope d USING(scope_id) WHERE d.enabled AND d.scope_id::text=%s
            AND r.workspace=d.workspace AND r.canvas_origin=d.canvas_origin
            AND c.phase IN ('pending','confirmed') ORDER BY c.uuid LIMIT 65""", (binding.scope,))).fetchall()
        require(len(rows) <= 64)
        return dict(scope=binding.scope, roots=[u for u, _ in rows],
                    pending=[u for u, phase in rows if phase == "pending"])


@router.get("/metadata/{cid}")
async def metadata(cid: UUID, request: Request, service=Depends(get_conversation_service)):
    binding = observer(request)
    async with binding.pool.connection() as conn:
        path, = await one(conn, "SELECT workspace FROM m9.scope WHERE enabled AND scope_id::text=%s",
                          (binding.scope,))
        # Walk ONLY descendants previously witnessed by this same scoped
        # endpoint. Never fetch an arbitrary id or enumerate the Canvas catalog.
        await one(conn, """SELECT uuid FROM m9.native_receipts JOIN m9.reservations USING(uuid)
            WHERE uuid=%s AND scope_id::text=%s AND workspace=%s
            UNION SELECT uuid FROM m9.descendants WHERE uuid=%s AND scope_id::text=%s""",
            (str(cid), binding.scope, path, str(cid), binding.scope))
        info = await service.get_conversation(cid)
        if info is None or info.workspace.working_dir != path or info.tags.get("forestroot") != binding.scope:
            raise HTTPException(404, "unavailable")
        require(info.id == cid and info.workspace.kind == "LocalWorkspace")
        children = [str(x) for x in info.sub_conversation_ids]
        require(len(children) <= 4096)
        if children:
            await conn.execute("""INSERT INTO m9.descendants(uuid,scope_id)
              SELECT unnest(%s::text[]),%s::uuid ON CONFLICT DO NOTHING""", (children, binding.scope))
        return dict(id=str(cid), workspace={"working_dir": path},
                    created_at=info.created_at.isoformat(), execution_status=info.execution_status,
                    parent_conversation_id=info.parent_conversation_id, sub_conversation_ids=children,
                    tags={k: info.tags[k] for k in ("forestroot", "archived", "forestexplanation") if k in info.tags})
