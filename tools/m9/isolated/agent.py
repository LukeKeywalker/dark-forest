"""One disposable genuine Agent Server process; launched only by stack.py.

No site initialization, installed file modifications, shared session key,
external model or inherited login. Overlay only the pinned modules. The private
control pipe is not exposed as an HTTP or browser debugging endpoint.
"""
import asyncio
import base64
import contextlib
import csv
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import socket
import sys
import threading
import traceback

root = Path(os.environ['M9_REPO'])
scratch = Path.cwd()
site = Path(os.environ['M9_RUNTIME'])/'agent-server/lib/python3.12/site-packages'
sys.path.extend([str(root), str(site)])
backend = root/'tools/m9/native/backend'
ctl = socket.socket(fileno=int(os.environ.pop('M9_IPC')))
channel = ctl.makefile('rwb',buffering=0)
results = {}
step = 'native-import'


def send(message):
    ctl.sendall(json.dumps(message).encode()+b'\n')


def closed(event,args):
    if event in ('socket.connect','socket.bind','socket.getaddrinfo'):
        address = args[0] if event=='socket.getaddrinfo' else args[1]
        if isinstance(address,tuple): address=address[0]
        if address not in ('127.0.0.1','localhost','::1',None):
            results['blockedNetwork']=True
            raise PermissionError('non-fixture network refused')
    if event in ('os.system','os.exec','os.posix_spawn','subprocess.Popen'):
        results['blockedChild']=True
        raise PermissionError('no external tools')


class Overlay:
    def __init__(self):
        from tools.m9.native.backend.source_patch import TRANSFORMS
        self.paths={}
        hashes={}
        for pkg in ('openhands_agent_server','openhands_sdk'):
            record=site/(pkg+'-1.69.0.dist-info')/'RECORD'
            assert record.resolve(strict=True)==record
            with record.open() as f:
                hashes.update({n:h for n,h,_ in csv.reader(f) if n.removeprefix('openhands/') in TRANSFORMS})
        for name,transform in TRANSFORMS.items():
            p=site/'openhands'/name
            assert p.resolve(strict=True)==p
            data=p.read_bytes()
            sha=base64.urlsafe_b64encode(hashlib.sha256(data).digest()).decode().rstrip('=')
            assert hashes['openhands/'+name]=='sha256='+sha
            self.paths['openhands.'+name[:-3].replace('/','.')]=(p,transform(data.decode()))
        for file in (root/'tools/m9/bridge/df_creation.py',root/'tools/m9/bridge/df_native.py',
                     backend/'live/df_provision.py',backend/'patch/new/openhands/agent_server/df_ownership.py'):
            assert file.resolve(strict=True)==file
            self.paths['openhands.agent_server.'+file.stem]=(file,file.read_text())

    def find_spec(self,fullname,path,target=None):
        if fullname in self.paths:
            return importlib.util.spec_from_file_location(fullname,str(self.paths[fullname][0]),loader=self)

    def create_module(self,spec): return None

    def exec_module(self,module):
        path,source=self.paths[module.__name__]
        exec(compile(source,str(path),'exec'),module.__dict__)


# Diagnostics never contain exception text, URLs, source lines or identifiers.
files={'df_creation','df_native','agent','local_config','binding','pg_provider','provision','api',
       'conversation_router','event_router','event_service','local_conversation','conversation_service',
       'config','auth','jwt_auth','server_context','agent_profile','llm','df_ownership','dependencies'}
errors=(AssertionError,TypeError,KeyError,AttributeError,ImportError,RuntimeError,PermissionError,ValueError,OSError)


def trace(code,offset,exc):
    name=code.co_filename.rsplit('/',1)[-1].removesuffix('.py')
    if name not in files or type(exc) in (StopIteration,StopAsyncIteration,GeneratorExit,asyncio.CancelledError): return
    if name not in ('df_creation','df_native','event_service','event_router','local_conversation','pg_provider','conversation_service'):return
    if name=='df_creation' and isinstance(exc,(ValueError,TypeError,AttributeError,RuntimeError,PermissionError)):
        diagnose(exc)
    if name=='local_conversation' and isinstance(exc,RuntimeError):
        results['runErrorLine']=sys._getframe(1).f_lineno
        for f in traceback.extract_tb(exc.__traceback__):
            if Path(f.filename).stem in files: results['run_'+Path(f.filename).stem]=f.lineno
        for i,k in enumerate(('api key','api_key','retry','provider','authentication','tools','credentials','not found','loop','client','stream','token','limit','prompt','model','connection','external tools')):
            if k in str(exc).lower():results['runHint'+str(i)]=True
    results[name]=sys._getframe(1).f_lineno
    results[name+'Error']=next((i+1 for i,t in enumerate(errors) if isinstance(exc,t)),0)


def diagnose(exc):
    for f in traceback.extract_tb(exc.__traceback__):
        name=Path(f.filename).stem
        if name in files: results['at_'+name]=f.lineno
    results['exception']=next((i+1 for i,t in enumerate(errors) if isinstance(exc,t)),0)
    if hasattr(exc,'errors'):
        for e in exc.errors():
            field=e['loc'][0] if e['loc'] else None
            if field in ('tools','llm','name','model','id','agent','api_key','scopes','public_key',
                         'conversation_runtime','telemetry','llm_profile_ref','agent_profile_id','workspace','usage_id'):
                results['invalid_'+field]=True


async def main():
    global step
    data=json.loads(channel.readline())
    assert scratch.is_relative_to(root/'target/verification') and scratch.name.startswith('test-')
    assert scratch.parent.name.startswith('m4-M9-isolated-') and scratch==Path(os.environ['HOME'])
    listener=socket.socket(fileno=data['fd'])
    host,port=listener.getsockname()
    assert host=='127.0.0.1' and data['canvas']==f'https://{host}:{port}'
    # Do not let any optional native integration inherit credentials.
    password=os.environ.pop('DF_PG_PASSWORD')
    sys.addaudithook(closed)
    # The OpenAI client requires a nonempty argument even for a local
    # responder. This fixture-only literal grants nothing, anywhere.
    os.environ.update(OPENAI_API_KEY='offline-placeholder',OPENAI_BASE_URL=data['model'],OPENAI_API_BASE=data['model'])
    overlay=Overlay();sys.meta_path.insert(0,overlay)
    import uvicorn
    from starlette.requests import Request
    from starlette.responses import Response, JSONResponse
    from tools.m9.isolated.pg_provider import pools
    from tools.m9.native.backend.live.runtime import build_binding
    from tools.m9.native.backend.live.local_config import make_config,provision_profile
    from openhands.agent_server import df_provision
    step='native-config'
    work=Path(data['workspace'])
    assert work==scratch/'workspace'
    config=make_config(scratch/'agent',work,data['public'],port,data['model'])
    sync,pool=pools(data['pg'],password)
    binding=build_binding(data['scope'],data['users'],data['observerDigest'],sync,pool)
    df_provision.configure(binding)
    step='app-factory'
    from openhands.agent_server.api import create_app
    app=create_app(config)
    from openhands.agent_server import df_native
    assert app.state.df_m9 is binding and all(k in sys.modules for k in overlay.paths)
    # A test-only scheduling barrier at the actual SDK transition. Never
    # replaces policy, modifies context, or supplies an authorization result.
    reached=threading.Event();resume=threading.Event();arm=[]
    original=df_native.effect
    @contextlib.contextmanager
    def scheduled(cid,stage):
        if arm and stage==arm[0]:
            arm.clear();reached.set()
            if not resume.wait(40): raise TimeoutError('stalled effect')
        with original(cid,stage): yield
    df_native.effect=scheduled
    sys.monitoring.use_tool_id(4,'closed-locations')
    sys.monitoring.register_callback(4,sys.monitoring.events.RAISE,trace)
    sys.monitoring.set_events(4,sys.monitoring.events.RAISE)
    # TLS shell for only the new single-conversation client. All native
    # reads, writes and websocket refusals go through the genuine app.
    bundle=(scratch/'client/client.js').read_bytes()
    page=b'''<!doctype html><html lang="en"><meta charset=utf-8><title>Agent Canvas</title>
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <style>body{margin:auto;max-width:64rem;--oh-muted:#888;--oh-contrast:currentColor}
    button{min-width:2.5rem;min-height:2.5rem} button svg{height:1.2rem;width:1.2rem}
    [role=textbox]{min-height:3rem;white-space:pre-wrap}[role=textbox]:empty::before{content:attr(data-placeholder);color:#666}
    [aria-disabled=true]{opacity:.6} [data-m9-readonly-guidance]{padding:1rem;background:#fff2da}
    </style><div id="root"></div><script src="/client.js"></script></html>'''
    headers={'Cache-Control':'no-store','Content-Security-Policy':"default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'",'Referrer-Policy':'no-referrer'}
    tickets={x['ticketDigest']:x for x in data['users']}
    def login(request):
        cookies=request.headers.getlist('cookie')
        if len(cookies)!=1 or not re.fullmatch('m9_canvas=[a-zA-Z0-9_-]{43}',cookies[0]): return None
        user=tickets.get(hashlib.sha256(cookies[0].split('=',1)[1].encode()).hexdigest())
        if user is None:return None
        # Never hand out a token for a withdrawn login, even though the
        # admission and effect boundaries independently reject it too.
        try:
            with sync.connection() as conn:
                rows=conn.execute('''SELECT actor FROM m9.active JOIN m9.bearers USING(identity_ref)
                    WHERE subject=%s AND actor=%s AND scope_id=%s AND purpose='interactive' AND jwt_digest=%s''',
                    (user['subject'],user['actor'],binding.scope,hashlib.sha256(user['interactive'].encode()).hexdigest())).fetchall()
                return user['interactive'] if rows==[(user['actor'],)] else None
        except Exception:return None
    async def entry(scope,receive,send_http):
        if scope['type']!='http':return await app(scope,receive,send_http)
        req=Request(scope,receive);path=scope['path']
        if req.headers.get('host')!=f'{host}:{port}' or req.headers.get('origin',data['canvas'])!=data['canvas']:
            return await Response(status_code=403)(scope,receive,send_http)
        if req.method=='GET' and not req.query_params and (path in ('/client.js','/api/df-m9/login-token') or re.fullmatch('/conversations/[a-f0-9-]{36}',path)):
            if path=='/api/df-m9/login-token':
                jwt=await asyncio.to_thread(login,req)
                res=JSONResponse({'token':jwt},headers=headers) if jwt and req.headers.get('sec-fetch-site')=='same-origin' else Response(status_code=401)
            elif path=='/client.js':res=Response(bundle,media_type='text/javascript',headers=headers)
            else:res=Response(page,media_type='text/html',headers=headers)
            return await res(scope,receive,send_http)
        lose=False
        async def watch(message):
            nonlocal lose
            if message['type']=='http.response.start':
                for prefix,label in [('/api/df-m9/conversations/','nativeCreate'),('/api/df-m9/owner/','nativeOwner'),('/api/df-m9/metadata/','nativeMetadata'),('/api/conversations/','nativeApi')]:
                    if path.startswith(prefix):
                        key=label+req.method.title();results[key]=message['status'];results[key+'Count']=results.get(key+'Count',0)+1
                if path.startswith('/api/df-m9/conversations/') and req.method=='POST' and message['status']==201:
                    # The genuine service has committed its receipt. Suppress only
                    # this reply at the transport, forcing a real same-id lookup.
                    results['creationReplySuppressed']=True;lose=True
                    return await send_http({'type':'http.response.start','status':503,'headers':[(b'content-length',b'0')]})
            if lose and message['type']=='http.response.body':
                return await send_http({'type':'http.response.body','body':b''})
            await send_http(message)
        await app(scope,receive,watch)
    step='native-lifespan'
    server=uvicorn.Server(uvicorn.Config(entry,host=host,port=port,log_level='critical',access_log=False,
        lifespan='on',ssl_keyfile=str(scratch/'tls.key'),ssl_certfile=str(scratch/'tls.crt'),
        proxy_headers=False,timeout_graceful_shutdown=6,loop='asyncio'))
    task=asyncio.create_task(server.serve(sockets=[listener]))
    try:
        while not server.started:
            if task.done(): await task;raise RuntimeError('startup')
            await asyncio.sleep(.05)
        step='profile'
        profile=await provision_profile(app,work,data['model'])
        send({'profile':profile})
        step='native-control'
        while True:
            msg=await asyncio.to_thread(channel.readline)
            if not msg or msg==b'stop\n':break
            if msg==b'stats\n': send(results.copy());continue
            if msg in (b'arm\n',b'arm-pause\n'):
                reached.clear();resume.clear();arm.append('append' if msg==b'arm\n' else 'pause')
            elif msg==b'wait\n': assert await asyncio.to_thread(reached.wait,12)
            elif msg==b'resume\n': resume.set()
            else:raise ValueError('control')
            send({'ok':True})
    finally:
        resume.set();server.should_exit=True
        await task
        sys.monitoring.set_events(4,0)
    send({'closed':True})


if __name__=='__main__':
    try: asyncio.run(main())
    except BaseException as exc:
        diagnose(exc);send({'stage':step,**results});sys.exit(1)
