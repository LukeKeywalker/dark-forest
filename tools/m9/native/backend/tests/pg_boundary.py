"""Synthetic only: execute the M9 native admission + effect SQL on M9Scenario's DB.

No network service, real principal, SDK mutation, prompt or message. This test
uses libpq on the guarded loopback fixture; deployment uses psycopg pools.
"""
from contextlib import contextmanager, closing
from ctypes import CDLL, c_void_p, c_char_p, c_int, POINTER
from dataclasses import replace
from pathlib import Path
from types import ModuleType, SimpleNamespace
from uuid import UUID, uuid4
import hashlib
import importlib.util
import os
import re
import sys
import time


def require(ok):
    if not ok:
        raise AssertionError('synthetic native invariant')


def load_boundary():
    # No installed application imports. The package fakes are used ONLY for
    # type/import dependencies; the native branch and SQL below are genuine.
    from . import fakes
    guard = fakes.load_guard_module()
    sys.modules['openhands.agent_server'].df_ownership = guard
    creation = ModuleType('openhands.agent_server.df_creation')
    creation.authority = creation.digest = creation.individual = creation.router = None
    sys.modules[creation.__name__] = creation
    requests = ModuleType('starlette.requests')
    requests.Request = None
    responses = ModuleType('starlette.responses')
    responses.Response = responses.JSONResponse = None
    sys.modules[requests.__name__] = requests
    sys.modules[responses.__name__] = responses
    spec = importlib.util.spec_from_file_location('df_native_test', Path(__file__).resolve().parents[3]/'bridge/df_native.py')
    native = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = native
    spec.loader.exec_module(native)
    return native, guard


# Small fixture-only DB-API subset; only parameterized queries, no shell or
# subprocess, and no credentials, error messages or rows are ever emitted.
class Session:
    def __init__(self, port):
        lib = CDLL('libpq.so.5')
        def fn(name, result, *args):
            invoke = getattr(lib, 'PQ'+name)
            invoke.restype, invoke.argtypes = result, list(args)
            return invoke
        ptr, text, n = c_void_p, c_char_p, c_int
        connect = fn('connectdbParams',ptr,POINTER(text),POINTER(text),n)
        self.finish = fn('finish',None,ptr)
        self.query = fn('execParams',ptr,ptr,text,n,ptr,POINTER(text),ptr,ptr,n)
        self.status = fn('resultStatus',n,ptr)
        self.clear = fn('clear',None,ptr)
        self.height = fn('ntuples',n,ptr)
        self.width = fn('nfields',n,ptr)
        self.value = fn('getvalue',text,ptr,n,n)
        self.null = fn('getisnull',n,ptr,n,n)
        self.types = fn('ftype',n,ptr,n)
        opts = dict(hostaddr='127.0.0.1', port=port, dbname='darkforest', user='darkforest',
                    password=os.environ['DF_PG_PASSWORD'], connect_timeout='5',
                    options='-c statement_timeout=5000 -c lock_timeout=1500')
        vector = lambda seq: (text*(len(opts)+1))(*(x.encode() for x in seq),None)
        self.handle = connect(vector(opts.keys()),vector(opts.values()),0)
        require(self.handle and fn('status',n,ptr)(self.handle)==0)

    def execute(self, sql, args=()):
        seq = iter(range(1,len(args)+1))
        sql = re.sub('%s',lambda _: '$'+str(next(seq)),sql)
        values = (c_char_p*len(args))(*(str(a).encode() for a in args))
        result = self.query(self.handle,sql.encode(),len(args),None,values,None,None,0)
        require(result)
        def get(r,c):
            if self.null(result,r,c):
                return None
            v = self.value(result,r,c).decode()
            return {16:lambda x:x=='t',20:int,23:int,2950:UUID}.get(self.types(result,c),str)(v)
        try:
            require(self.status(result) in (1,2))
            return Rows(tuple(get(r,c) for c in range(self.width(result))) for r in range(self.height(result)))
        finally:
            self.clear(result)

    @contextmanager
    def connection(self):
        yield self

    @contextmanager
    def transaction(self):
        self.execute('BEGIN')
        try:
            yield self
        except BaseException:
            self.execute('ROLLBACK')
            raise
        else:
            self.execute('COMMIT')

    def close(self):
        self.finish(self.handle)


class Rows(list):
    def fetchmany(self,n):
        return self[:n]


def exercise(db):
    native, guard = load_boundary()
    (scope,) = db.execute("SELECT scope_id FROM m9.scope WHERE enabled AND workspace='/synthetic/m9'")
    (target,) = db.execute("SELECT conversation_id FROM conversations WHERE owner_id='first' AND claim_rev=1")
    (other,) = db.execute("SELECT conversation_id FROM conversations WHERE owner_id='second' AND claim_rev=3")
    allowed = True
    native._binding = SimpleNamespace(scope=str(scope[0]),sync_pool=db,allows=lambda *args:allowed)
    digests = [hashlib.sha256(uuid4().bytes).hexdigest() for _ in range(2)]
    for i,name in enumerate(('first','second')):
        db.execute("INSERT INTO m9.bearers SELECT identity_ref,'interactive',%s FROM m9.individuals WHERE actor=%s",(digests[i],name))
        for op in ('events','pause','interrupt','run'):
            db.execute('INSERT INTO m9.native_access VALUES (%s,%s)', (name,op))
    def request(i=0,op='events',cid=target[0],rev=1):
        return native.Admission('individual-'+str(i),digests[i],time.time()+300,cid,op,rev,str(uuid4()))
    def denied(f):
        try:
            f()
        except PermissionError:
            return
        raise AssertionError('expected refusal')
    effects=[]
    def run(e,stage='append',cid=target[0]):
        token=guard.bind_execution(e)
        try:
            with native.effect(UUID(cid[7:]),stage):
                effects.append(stage)
        finally:
            guard.reset_execution(token)
    require(native.admit(request(1,'read'))['mode']=='reader')
    require(native.admit(request(0,'read'))['mode']=='owner')
    for op,stage in [('events','append'),('pause','pause'),('interrupt','interrupt'),('run','run')]:
        denied(lambda: native.admit(request(1,op)))
        denied(lambda: native.admit(request(0,op,rev=2)))
        a=request(0,op)
        e=native.admit(a)
        denied(lambda: native.admit(a))
        denied(lambda: run(e,stage,other[0]))
        run(e,stage)
        denied(lambda: run(e,stage))
    run(native.admit(request(1,'events',other[0],3)),cid=other[0])
    e=native.admit(request())
    denied(lambda: run(None))
    denied(lambda: run(replace(e,expires_at=1.0)))
    denied(lambda: native.admit(replace(request(),digest=digests[1])))
    allowed=False
    denied(lambda: run(e))
    allowed=True
    # V9 grants are a closed vocabulary. Revoke a single synthetic fixture
    # grant rather than inventing a fifth permission and testing a CHECK.
    require(db.execute("""DELETE FROM membership_grants WHERE forest_id='main' AND workspace_id='mirror'
        AND actor_id='first' AND permission='Claim' RETURNING actor_id""")==[('first',)])
    denied(lambda: run(e))
    db.execute("INSERT INTO membership_grants VALUES ('main','first','mirror','Claim')")
    # Simulate the handoff in this disposable DB only, AFTER the real Scala
    # release/reclaim scenario and its audit assertions have finished.
    db.execute("UPDATE conversations SET owner_id=NULL,claim_rev=2 WHERE conversation_id=%s",(target[0],))
    denied(lambda: run(e))
    db.execute("UPDATE conversations SET owner_id='second',claim_rev=3 WHERE conversation_id=%s",(target[0],))
    denied(lambda: run(e))
    denied(lambda: native.admit(request(0,rev=3)))
    run(native.admit(request(1,rev=3)))
    pending=native.admit(request(1,'pause',rev=3))
    db.execute("UPDATE private_auth.sessions SET revoked_at=now() WHERE actor='second'")
    denied(lambda: run(pending,'pause'))
    denied(lambda: native.admit(request(1,'read')))
    require(effects==['append','pause','interrupt','run','append','append'])
    require(db.execute('SELECT count(*) FROM m9.effects')==[(6,)])
    return len(effects)


def main():
    url=re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:([0-9]+)/darkforest',os.environ['DF_PG_URL'])
    require(url and os.environ['DF_PG_USER']=='darkforest' and os.path.samestat(os.fstat(9),Path('project/build.properties').stat()))
    require((Path('target/verification')/'pg.run').is_file())
    with closing(Session(url[1])) as db:
        return exercise(db)
