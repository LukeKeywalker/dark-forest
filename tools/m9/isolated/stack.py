"""Private fixture supervisor. Lives inside the foreground build guard only."""
import asyncio
import base64
import contextlib
import datetime as dt
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import select
import socket
import ssl
import subprocess as sp
import sys
import time
import traceback
import uuid

root=Path(os.environ['M9_REPO'])
here=root/'tools/m9/isolated'
scratch=Path.cwd()
runtime=Path(os.environ['M9_RUNTIME'])
sys.path.extend([str(root),str(runtime/'agent-server/lib/python3.12/site-packages')])
report={'stage':'guard','pass':False}
loopback='127.0.0.1'
proxy_port=None


def stage(value):
    report['stage']=value
    (scratch/'counts.json').write_text(json.dumps(report))


def token():return secrets.token_urlsafe(32)
def digest(x):return hashlib.sha256(x.encode('ascii')).hexdigest()

def check(x):
    if not x: raise ValueError('isolated assertion')


def reserve():
    s=socket.socket(socket.AF_INET,socket.SOCK_STREAM)
    s.bind((loopback,0));s.listen(128)
    return s


def origin(sock):return f'https://{loopback}:{sock.getsockname()[1]}'


def tls():
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes,serialization as ser
    from cryptography.hazmat.primitives.asymmetric import ec
    key=ec.generate_private_key(ec.SECP256R1());now=dt.datetime.now(dt.timezone.utc)
    name=x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME,loopback)])
    cert=(x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
          .serial_number(x509.random_serial_number()).not_valid_before(now-dt.timedelta(minutes=1))
          .not_valid_after(now+dt.timedelta(hours=1))
          .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address(loopback))]),False)
          .sign(key,hashes.SHA256()))
    Path('tls.crt').write_bytes(cert.public_bytes(ser.Encoding.PEM))
    Path('tls.key').write_bytes(key.private_bytes(ser.Encoding.PEM,ser.PrivateFormat.PKCS8,ser.NoEncryption()))
    context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);context.load_cert_chain('tls.crt','tls.key')
    spki=key.public_key().public_bytes(ser.Encoding.DER,ser.PublicFormat.SubjectPublicKeyInfo)
    return context,base64.b64encode(hashlib.sha256(spki).digest()).decode()


def identities():
    import jwt
    from cryptography.hazmat.primitives import serialization as ser
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    key=Ed25519PrivateKey.generate()
    public=key.public_key().public_bytes(ser.Encoding.PEM,ser.PublicFormat.SubjectPublicKeyInfo).decode()
    users=[]
    for actor in ('first','second'):
        subject=str(uuid.uuid4());now=int(time.time())
        def sign():
            return jwt.encode(dict(iss='m9-isolated-issuer',aud='m9-isolated-audience',sub=subject,scope='api',
                jti=str(uuid.uuid4()),iat=now,nbf=now,exp=now+1200),key,algorithm='EdDSA',headers={'kid':'m9-isolated'})
        users.append(dict(actor=actor,subject=subject,ref=str(uuid.uuid4()),session=token(),ticket=token(),
                          interactive=sign(),dispatch=sign() if actor=='first' else None))
    for field in ('subject','ref','session','ticket','interactive'):check(users[0][field]!=users[1][field])
    return public,users


# Byte-transparent HTTPS termination; Host, Origin and auth are verified by
# the real Scala private server, including its websocket upgrade.
async def proxy(browser,down):
    up=None;tasks=[]
    try:
        if not proxy_port:return
        forest,up=await asyncio.open_connection(loopback,proxy_port)
        async def copy(reader,writer):
            while block:=await reader.read(65536):
                writer.write(block);await writer.drain()
        tasks=[asyncio.create_task(copy(browser,up)),asyncio.create_task(copy(forest,down))]
        await asyncio.wait(tasks,return_when=asyncio.FIRST_COMPLETED)
    except (OSError,ConnectionError):pass
    finally:
        for task in tasks:task.cancel()
        if tasks:await asyncio.gather(*tasks,return_exceptions=True)
        down.close()
        if up:up.close()


async def responder(reader,writer):
    # No model or inference. Only the tool-free fixture profile can reach this
    # deterministic loopback HTTP responder. No request bodies are persisted.
    try:
        raw=await asyncio.wait_for(reader.readuntil(b'\r\n\r\n'),10)
        check(raw.startswith(b'POST /v1/chat/completions HTTP/1.1\r\n'))
        length=int(re.search(rb'(?im)^content-length: *(\d+)',raw)[1]);check(0<length<1_048_576)
        body=json.loads(await reader.readexactly(length));check(body['model']=='m9-deterministic')
        report['localStaticReplies']=report.get('localStaticReplies',0)+1
        packet=dict(id='chatcmpl-fixture',created=int(time.time()),model=body['model'],object='chat.completion')
        msg={'role':'assistant','content':'Acknowledged.'}
        if body.get('stream'):
            packet['object']='chat.completion.chunk'
            data=''.join('data: '+json.dumps(dict(packet,choices=[dict(index=0,delta=d,finish_reason=f)]))+'\n\n'
                         for d,f in [(msg,None),({},'stop')])+'data: [DONE]\n\n'
            kind='text/event-stream'
        else:
            data=json.dumps(dict(packet,choices=[dict(index=0,message=msg,finish_reason='stop')],
                                 usage=dict(prompt_tokens=1,completion_tokens=1,total_tokens=2)))
            kind='application/json'
        writer.write((f'HTTP/1.1 200 OK\r\nContent-Type: {kind}\r\nContent-Length: {len(data)}\r\nConnection: close\r\n\r\n'+data).encode());await writer.drain()
    except Exception:report['badResponderRequest']=True
    finally:writer.close()


def restricted():
    return {k:v for k,v in os.environ.items() if not k.startswith('DF_PG_')}


def line(stream,seconds):
    check(select.select([stream],[],[],seconds)[0]);data=stream.readline(65536)
    check(data.endswith(b'\n'));return data.strip()


def stop(p):
    if p.poll() is None:
        p.terminate()
        try:p.wait(12)
        except sp.TimeoutExpired:p.kill();p.wait()


class Forest:
    proc=None
    def __init__(self):
        cp=root/'server/target/streams/test/fullClasspath/_global/streams/export'
        check(cp.resolve(strict=True)==cp and cp.stat().st_size<=1024*1024)
        paths=[Path(p) for p in cp.read_text().strip().split(os.pathsep)]
        check(all(p.is_absolute() and p.exists() and (p.is_dir() or p.suffix=='.jar') for p in paths))
        check(any((p/'darkforest/server/M9Isolated.class').is_file() for p in paths))
        self.cmd=[os.environ['JAVA_HOME']+'/bin/java','-XX:ActiveProcessorCount=2','-Xmx768m',
            '-Djava.io.tmpdir='+str(scratch),'-Duser.home='+str(scratch),'-cp',os.pathsep.join(map(str,paths)),
            'darkforest.server.M9Isolated']
    def message(self):
        while True:
            s=line(self.proc.stdout,50)
            if s.startswith(b'df-m9:'):return s[6:]
    def start(self,data=None):
        global proxy_port
        self.proc=sp.Popen(self.cmd,stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.DEVNULL,bufsize=0,cwd=root)
        if data is None:
            self.proc.stdin.write(b'migrate\n');check(self.message()==b'migrated');self.close(False)
        else:
            self.proc.stdin.write(b'start\n'+json.dumps(data).encode()+b'\n')
            s=self.message();check(re.fullmatch(rb'ready:\d{1,5}',s));proxy_port=int(s[6:]);check(0<proxy_port<65536)
    def close(self,running=True):
        global proxy_port
        proxy_port=None
        if self.proc is None:return
        p=self.proc
        try:
            if running:p.stdin.write(b'stop\n')
            check(self.message()==b'closed' and p.wait(30)==0)
        finally:stop(p);self.proc=None


class Native:
    proc=None
    def start(self,listener,data):
        self.sock,other=socket.socketpair();self.stream=self.sock.makefile('rb',buffering=0)
        with other:
            self.proc=sp.Popen([sys.executable,'-I','-S','-B',here/'agent.py'],stdin=sp.DEVNULL,stdout=sp.DEVNULL,
               stderr=sp.DEVNULL,pass_fds=(listener.fileno(),other.fileno()),env=dict(os.environ,M9_IPC=str(other.fileno())))
        answer=self.call(json.dumps(dict(data,fd=listener.fileno())),120)
        return answer['profile']
    def call(self,op,seconds=25):
        self.sock.sendall(op.encode()+b'\n');reply=json.loads(line(self.stream,seconds))
        if 'stage' in reply:
            report.update(reply);self.proc.wait(15);raise ValueError('native')
        return reply
    def close(self):
        if self.proc is None:return
        try:
            if self.proc.poll() is None:
                for k,v in self.call('stats').items():
                    if k.endswith('Count'):report[k]=report.get(k,0)+v
                    else:report[k]=v
                check(self.call('stop',45)=={'closed':True} and self.proc.wait(25)==0)
        finally:
            stop(self.proc);self.proc=None;self.stream.close();self.sock.close()


def exercise(canvas,forest,model,pin):
    stage('bundle')
    build=sp.run(['node',root/'tools/m9/native/ui/live/bundle.mjs',scratch/'client'],env=restricted(),
                 stdin=sp.DEVNULL,stdout=sp.DEVNULL,stderr=sp.PIPE)
    if build.returncode:
        for label in ('bundle.mjs','source_patch.mjs','isolated-client.tsx'):
            m=re.search(re.escape(label.encode())+rb':(\d+)',build.stderr)
            if m:report['at_'+label.split('.')[0]]=int(m[1])
        for i,k in enumerate((b'Could not resolve',b'ENOENT',b'not exported',b'SyntaxError',b'AssertionError',b'Cannot find',b'unsupported',b'failed to resolve')):
            if k in build.stderr:report['buildError']=i+1
        raise ValueError('bundle')
    report['canvasBundle']=True
    stage('issuer')
    from tools.m9.native.backend.live.provision import IdentitySpec,ProvisionSpec,ProfileSpec,provision
    from tools.m9.isolated.pg_provider import pools
    from tools.m9.isolated.discovery import reconcile
    pg=int(os.environ['DF_PG_URL'].split(':')[-1].split('/')[0]);sync,_=pools(pg,os.environ['DF_PG_PASSWORD'])
    scope=str(uuid.uuid4());ingest=token();observer=token();public,users=identities()
    workspace=str(scratch/'workspace');Path(workspace).mkdir();Path('cursor').mkdir()
    config=dict(pg=pg,scope=scope,workspace=workspace,public=public,canvas=origin(canvas),model=model,
        observerDigest=digest(observer),users=[dict(subject=u['subject'],actor=u['actor'],ticketDigest=digest(u['ticket']),
            interactive=u['interactive']) for u in users])
    df=dict(forest=forest,canvas=config['canvas'],scope=scope,ingest=ingest,workspace=workspace,
        ca=str(scratch/'tls.crt'),delegates={u['ref']:u['dispatch'] for u in users if u['dispatch']})
    def sql(stmt,args=()):
        with sync.connection() as c:return c.execute(stmt,args).fetchall()
    def count(table):return sql('SELECT count(*) FROM '+table)[0][0]
    def snapshots():
        for table in ('creations','conversations','m9.observed','m9.native_attempts','m9.native_receipts','m9.commands','m9.effects'):
            report[table.split('.')[-1]]=count(table)
    def history(n):
        rows=sql('SELECT cid,actor,rev FROM m9.observed ORDER BY seq')
        check(rows==[('canvas:'+cid,a,r+1) for r,a in enumerate(['first',None,'second',None,'first'][:n])])
        snapshots()
        check(all(report[t]==1 for t in ('creations','conversations','native_attempts','native_receipts')))
        check(sql('SELECT uuid,phase,actor_id FROM creations')==[(cid,'confirmed','first')])
    def feed(initial):
        stats=reconcile(str(scratch/'cursor'),scope,workspace,config['canvas'],forest,observer,ingest,df['ca'],cid)
        check(stats['created']==int(initial) and stats['pending']==0 and stats['duplicates']>=2)
        report['feedUpdates']=report.get('feedUpdates',0)+stats['updated']
        report['feedDiscovered']=report.get('feedDiscovered',0)+stats['created']
        report['feedDelivered']=report.get('feedDelivered',0)+stats['delivered']
        report['feedDuplicates']=report.get('feedDuplicates',0)+stats['duplicates']
    stage('migrations')
    java=Forest();native=Native()
    with contextlib.ExitStack() as stack:
        stack.callback(java.close);stack.callback(native.close)
        java.start()
        stage('native-start')
        profile=native.start(canvas,config)
        stage('provision')
        ids=tuple(IdentitySpec(u['actor'],u['subject'],u['ref'],digest(u['session']),digest(u['interactive']),
            digest(u['dispatch']) if u['dispatch'] else None,frozenset(['Read','Claim']+(['Plant'] if i==0 else [])),
            frozenset(['events','run','pause','interrupt']),1200) for i,u in enumerate(users))
        spec=ProvisionSpec(scope,workspace,config['canvas'],ids,profiles=(ProfileSpec('studio',profile),),
                           observer_digests=frozenset([digest(observer)]))
        with sync.connection() as c,c.transaction():provision(c,spec)
        check(count('m9.active')==2 and count('m9.allowed')==1 and count('conversations')==0)
        report['isolatedPrincipals']=2
        stage('forest-start');java.start(df)
        stage('browser')
        browser=sp.Popen(['node',here/'accept.mjs'],stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.DEVNULL,bufsize=0,
            env=dict(restricted(),NODE_EXTRA_CA_CERTS=df['ca']))
        def cleanup():
            if browser.poll() is None:
                with contextlib.suppress(Exception):browser.stdin.close();browser.wait(15)
                stop(browser)
            with contextlib.suppress(Exception):snapshots()
        stack.callback(cleanup)
        def reply(obj):browser.stdin.write(json.dumps(obj).encode()+b'\n')
        reply(dict(forest=forest,canvas=config['canvas'],pin=pin,users=[{k:u[k] for k in ('session','ticket')} for u in users]))
        cid=None
        while True:
            if cid is None:
                for _ in range(25):
                    if select.select([browser.stdout],[],[],3)[0]:break
                    state=native.call('stats')
                    if state.get('nativeCreatePost',0)>=400 and count('m9.native_receipts')==0:
                        stage('native-create-refused');raise ValueError('unconfirmed')
            req=json.loads(line(browser.stdout,100));op=req['op']
            check(re.fullmatch('[a-z0-9_-]{1,60}',op));stage(op)
            if op=='failed':
                report.update(req['diagnostic']);raise ValueError('browser')
            if op=='planted':
                check(cid is None and str(uuid.UUID(req['id']))==req['id']);cid=req['id'];history(1)
                proof=native.call('stats')
                check(proof['nativeCreatePostCount']==1 and proof['nativeCreatePost']==201 and proof['creationReplySuppressed'])
                check(proof['nativeCreateGetCount']>=1 and proof['nativeCreateGet']==200)
                report['atomicCreator']=True;stage('feed');feed(True);history(1)
            elif op in ('arm','arm-pause','wait','resume'):check(native.call(op)=={'ok':True})
            elif op=='transferred':
                history(3);check(sql("SELECT count(*) FROM m9.commands c WHERE operation='events' AND actor='first' AND NOT EXISTS (SELECT FROM m9.effects e WHERE e.command_id=c.command_id)")==[(1,)])
                report['delayedAppendDenied']=True
            elif op=='restart':
                history(3);java.close();native.close();stage('native-restart')
                check(native.start(canvas,config)==profile);stage('forest-restart');java.start(df)
                stage('cursor-restart');feed(False);history(3);report['processRestarts']=2
            elif op=='withdraw-run':
                # Explicit negative controls on this disposable DB only. Never
                # alter ownership, issue a claim or grant new privileges here.
                history(5)
                check(sql("DELETE FROM m9.native_access WHERE actor='first' AND operation='run' RETURNING actor")==[('first',)])
            elif op=='withdraw-claim':
                check(sql("""DELETE FROM membership_grants WHERE forest_id='main' AND workspace_id='mirror'
                    AND actor_id='first' AND permission='Claim' RETURNING actor_id""")==[('first',)])
            elif op=='withdraw-session':
                check(sql("UPDATE private_auth.sessions SET revoked_at=now() WHERE actor='first' RETURNING actor")==[('first',)])
                # Previously issued interactive bearer is also dead, independently
                # of the cookie-to-JWT broker and browser's visual write gates.
                from http.client import HTTPSConnection
                with contextlib.closing(HTTPSConnection(loopback,canvas.getsockname()[1],timeout=5,
                        context=ssl.create_default_context(cafile=df['ca']))) as conn:
                    conn.request('GET','/api/conversations/'+cid,headers={'Authorization':'Bearer '+users[0]['interactive']})
                    resp=conn.getresponse();check(resp.status==403 and resp.read()==b'')
                report['revokedJwtDenied']=True
            elif op=='effects':
                sqlrows=sql('SELECT actor,claim_rev,operation,stage FROM m9.effects JOIN m9.commands USING(command_id)')
                reply({'effects':sqlrows});continue
            elif op=='done':
                report.update(req['counts']);history(5)
                rows=sql('SELECT actor,claim_rev,operation,stage FROM m9.effects JOIN m9.commands USING(command_id)')
                check(all((a,r) in {('first',1),('second',3),('first',5)} for a,r,_,_ in rows))
                check(len([x for x in rows if x[-1]=='append'])==3)
                check(sql("SELECT count(*) FROM m9.commands c WHERE operation='pause' AND actor='second' AND claim_rev=3 AND NOT EXISTS (SELECT FROM m9.effects e WHERE e.command_id=c.command_id)")==[(1,)])
                report['delayedPauseDenied']=True
                check(count('m9.commands')==8)
                check(all(any(x[2]==x[3]==s for x in rows) for s in ('pause','interrupt','run')))
                check(report['feedDelivered']>0 and report.get('localStaticReplies',0)>0 and not report.get('badResponderRequest'))
                check(browser.wait(20)==0);break
            reply({'ok':True})
        stage('teardown')
    report['teardown']=True
    check(report['nativeCreatePostCount']==1 and report['nativeCreateGetCount']>=1)
    check(not report.get('blockedNetwork') and not report.get('runErrorLine'))
    # Do not publish routine caught exceptions from negative assertions as
    # unexplained errors in a passing count report.
    for key in list(report):
        if key.removesuffix('Error') in {'pg_provider','local_conversation','conversation_service','event_service','event_router','df_creation','df_native'}:
            del report[key]


async def main():
    check(os.path.samestat(os.fstat(9),(root/'project/build.properties').stat()))
    check(scratch.parent.parent==root/'target/verification' and scratch.parent.name.startswith('m4-M9-isolated-'))
    check(scratch==Path(os.environ['HOME']) and scratch.stat().st_mode & 0o777==0o700)
    stage('tls');context,pin=tls()
    with reserve() as canvas,reserve() as forest,reserve() as model:
        front=await asyncio.start_server(proxy,sock=forest,ssl=context)
        offline=await asyncio.start_server(responder,sock=model)
        async with front,offline:
            await asyncio.to_thread(exercise,canvas,origin(forest),f'http://{loopback}:{model.getsockname()[1]}/v1',pin)
    report['pass']=True;stage('complete')


if __name__=='__main__':
    try:asyncio.run(main())
    except BaseException as exc:
        for f in traceback.extract_tb(exc.__traceback__):
            name=Path(f.filename).stem
            if name in ('stack','discovery','feed','pg_provider','provision','cli'):
                report['at_'+name]=f.lineno
        report['pass']=False;stage(report['stage']);sys.exit(1)
