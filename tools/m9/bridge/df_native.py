"""M9-only Agent Server boundary. Not an install script or a general proxy.

Use on a separate local-runtime service with the SDK edits in source_patch.py.
The ordinary application, shared credentials and websocket APIs must NOT be
reachable beside this boundary. Unsupported paths are closed, including bulk,
legacy creation, WS, goal/ACP delivery, and all cross-conversation senders.
"""
from contextlib import contextmanager
from dataclasses import dataclass
from time import time
from uuid import UUID
import re

from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from openhands.agent_server.auth import authenticate
from openhands.agent_server import df_ownership as guard
from openhands.agent_server.df_creation import authority, digest, individual, router

_ID = r'([a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})'
_OPERATIONS = {'events': 'write.send_message', 'run': 'control.run',
               'pause': 'control.pause', 'interrupt': 'control.interrupt'}
_STAGES = {'events': ('append','run'), 'pause': ('pause',),
           'interrupt': ('interrupt','cancel','pause'), 'run': ('run',)}
_binding = None


def check(value):
    if value is not True:
        raise PermissionError('native authority unavailable')


def row(conn, sql, args):
    rows = conn.execute(sql, args).fetchmany(2)
    check(len(rows) == 1)
    return rows[0]


@dataclass(frozen=True)
class Admission:
    subject: str
    digest: str
    expires: float
    target: str
    op: str
    pin: int | None
    command: str | None


def locked(conn, a):
    """Lock order follows PgStore.submit. No caller/owner substitution or cache."""
    check(a.expires > time())
    owner, rev, archived = row(conn, """SELECT owner_id,claim_rev,archived FROM conversations
        WHERE forest_id='main' AND workspace_id='mirror' AND conversation_id=%s AND NOT hidden
        FOR SHARE""", (a.target,))
    actor, ref = row(conn, """SELECT i.actor,i.identity_ref FROM m9.individuals i
        JOIN private_auth.sessions s ON s.token_digest=i.token_digest AND s.actor=i.actor
        JOIN m9.bearers b USING(identity_ref) CROSS JOIN m9.scope d
        WHERE i.enabled AND i.subject=%s AND d.enabled AND d.scope_id::text=%s
        AND b.purpose='interactive' AND b.jwt_digest=%s AND s.revoked_at IS NULL
        AND s.expires_at>clock_timestamp() FOR SHARE OF i,s,b,d""", (a.subject,_binding.scope,a.digest))
    grants = {r[0] for r in conn.execute("""SELECT permission FROM membership_grants
        WHERE actor_id=%s AND forest_id='main' AND workspace_id='mirror'
        ORDER BY permission FOR SHARE""", (actor,))}
    check('Read' in grants and 0 <= rev <= 2**53-1)
    permissions = {r[0] for r in conn.execute("""SELECT operation FROM m9.native_access
        WHERE actor=%s ORDER BY operation FOR SHARE""", (actor,))}
    if a.op != 'read':
        check(not archived and 'Claim' in grants and owner == actor and rev == a.pin and a.op in permissions)
    # Normal native policy is mandatory IN ADDITION to Dark Forest grants.
    check(_binding.allows(a.subject, _OPERATIONS.get(a.op,'read.view'), UUID(a.target[7:])))
    row(conn, 'SELECT actor FROM m9.active WHERE identity_ref=%s AND actor=%s', (ref,actor))
    check(a.expires > time())
    can_control = (owner == actor and not archived and 'Claim' in grants and
                   set(_OPERATIONS) <= permissions and all(
                       _binding.allows(a.subject,operation,UUID(a.target[7:])) is True
                       for operation in _OPERATIONS.values()))
    return actor,ref,owner,rev,can_control


def admit(a):
    with _binding.sync_pool.connection() as conn, conn.transaction():
        actor,ref,owner,rev,controls = locked(conn,a)
        if a.op == 'read':
            return dict(conversation_id=a.target[7:], owner_id=owner, revision=rev,
                        mode='free' if owner is None else 'owner' if controls else 'reader')
        row(conn, """INSERT INTO m9.commands(command_id,actor,identity_ref,conversation_id,claim_rev,operation,jwt_digest)
            VALUES (%s,%s,%s,%s,%s,%s,%s) ON CONFLICT DO NOTHING RETURNING command_id""",
            (a.command, actor, ref, a.target, rev, a.op, a.digest))
    # The execution is immutable and contains no bearer. A new request cannot
    # reuse a command id, even across a process crash or an ambiguous effect.
    return guard.DFExecution(a.subject, actor, ref.int, a.expires, a.target,
                             _OPERATIONS[a.op], rev, a.command, time())


@contextmanager
def effect(cid, stage):
    """Called UNDER the SDK state lock at the actual synchronous transition."""
    e = guard.current_execution()
    check(e is not None and _binding is not None and e.expires_at > time())
    check(guard.canonical_conversation_id(cid) == e.conversation_id)
    op = next(k for k,v in _OPERATIONS.items() if v == e.operation)
    check(stage in _STAGES[op])
    with _binding.sync_pool.connection() as conn, conn.transaction():
        jwt_digest, = row(conn, """SELECT b.jwt_digest FROM m9.commands c
            JOIN m9.bearers b USING(identity_ref) WHERE c.command_id=%s AND c.actor=%s
            AND c.identity_ref=%s AND c.conversation_id=%s AND c.claim_rev=%s AND c.operation=%s
            AND b.purpose='interactive' AND b.jwt_digest=c.jwt_digest FOR SHARE OF c,b""",
            (e.command_id,e.actor_id,UUID(int=e.generation),e.conversation_id,e.pinned_rev,op))
        a = Admission(e.subject,jwt_digest,e.expires_at,e.conversation_id,op,e.pinned_rev,e.command_id)
        actor,ref,_,_,_ = locked(conn,a)
        check(actor == e.actor_id and ref.int == e.generation)
        if op == 'events' and stage == 'run':
            # A send carrying run=true is not a grant to control the agent.
            row(conn, "SELECT actor FROM m9.native_access WHERE actor=%s AND operation='run' FOR SHARE", (actor,))
            check(_binding.allows(a.subject, _OPERATIONS['run'], UUID(a.target[7:])))
        row(conn, """INSERT INTO m9.effects(command_id,stage) VALUES (%s,%s)
            ON CONFLICT DO NOTHING RETURNING command_id""", (e.command_id,stage))
        check(e.expires_at > time())
        yield


def require_action(cid, *ops):
    e = guard.current_execution()
    check(e is not None and e.expires_at > time() and e.operation in {_OPERATIONS[op] for op in ops}
          and guard.canonical_conversation_id(cid) == e.conversation_id)
    return e


class Boundary:
    def __init__(self, app, config):
        self.app, self.config = app, config

    async def __call__(self, scope, receive, send):
        if scope['type'] == 'lifespan':
            return await self.app(scope, receive, send)
        if scope['type'] == 'websocket':
            return await send({'type':'websocket.close','code':1008})
        request = Request(scope, receive)
        path = request.url.path
        method = request.method
        token = None
        try:
            check(_binding is not None and authority(request) is _binding)
            check(scope['raw_path'] == path.encode('ascii') and not request.cookies)
            bridge = ((method == 'GET' and (path == '/api/df-m9/roots' or
                       bool(re.fullmatch('/api/df-m9/metadata/'+_ID,path)))) or
                      (method in ('GET','POST') and bool(re.fullmatch('/api/df-m9/conversations/'+_ID,path))))
            if not bridge:
                owner = re.fullmatch('/api/df-m9/owner/'+_ID,path)
                read = re.fullmatch('/api/conversations/'+_ID+'(?:/events(?:/search)?)?',path)
                write = method == 'POST' and re.fullmatch('/api/conversations/'+_ID+'/(events|pause|interrupt|run)',path)
                target = owner or read or write
                check(bool(target) and method == ('POST' if write else 'GET') and (method == 'GET' or bool(write)))
                jwt_digest = digest(request)
                principal = authenticate(self.config,bearer_token=request.headers['authorization'][7:])
                sub = individual(principal)
                rev,cmd,bad = guard.df_pins_from_headers(request.headers)
                if write:
                    check(not bad and rev is not None and 0 < rev <= 2**53-1 and
                          str(rev) == request.headers.get('x-df-claim-rev') and
                          isinstance(cmd,str) and str(UUID(cmd)) == cmd)
                a = Admission(sub,jwt_digest,principal.expires_at,'canvas:'+target[1],
                              write[2] if write else 'read',rev,cmd)
                state = admit(a)
                if owner:
                    return await JSONResponse(state,headers={'Cache-Control':'no-store'})(scope,receive,send)
                if write:
                    token = guard.bind_execution(state)
        except Exception:
            return await Response(status_code=403)(scope, receive, send)
        try:
            await self.app(scope,receive,send)
        finally:
            if token is not None:
                guard.reset_execution(token)


def install(app, config, binding):
    """Only on an isolated source build, BEFORE lifespan; one scope per process."""
    global _binding
    from openhands.sdk.conversation.impl import local_conversation
    from openhands.agent_server import event_service
    check(local_conversation.DF_M9_PATCH == event_service.DF_M9_PATCH == 1)
    check(_binding is None and not config.conversation_runtime_selectable and bool(config.auth_public_keys))
    check(str(UUID(binding.scope)) == binding.scope and callable(binding.allows) and callable(binding.observer))
    check(binding.pool is not None and binding.sync_pool is not None)
    async def refused(request, exc):
        return Response(status_code=403,headers={'Cache-Control':'no-store'})
    app.add_exception_handler(PermissionError,refused)
    app.include_router(router)
    app.add_middleware(Boundary, config=config)
    app.state.df_m9 = _binding = binding
