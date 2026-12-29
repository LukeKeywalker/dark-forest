"""Foreground coordinator for M9-isolated-* only. Never install or start a shared service."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
V = ROOT/'target/verification'
HERE = ROOT/'tools/m9/isolated'


def require(ok):
    if not ok:
        raise ValueError('isolated gate refused')


def main():
    require(Path.cwd()==ROOT and len(sys.argv)==2 and os.environ.get('DF_NO_GIT')=='1')
    d=Path(sys.argv[1])
    require(d.resolve(strict=True)==d and d.parent==V and re.fullmatch('m4-M9-isolated-[a-zA-Z0-9._-]+',d.name))
    require(os.path.samestat(os.fstat(9),(ROOT/'project/build.properties').stat()))
    require(d.stat().st_uid==os.getuid() and d.stat().st_mode & 0o777==0o700)
    for p in (d/'xml-fresh.marker',d/'manifest-pre.sha256',V/'pg.run',V/'pg.env',d/'web/dist/main.js'):
        require(p.is_file() and p.resolve()==p)
    require(os.environ['M9_GUARDED_WEB']==str(d/'web') and not os.path.lexists(d/'acceptance.json'))
    require(re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:[0-9]+/darkforest',os.environ['DF_PG_URL']))
    require(os.environ['DF_PG_USER']=='darkforest' and os.environ['DF_PG_PASSWORD'])
    runtime=(Path.home()/'Projects/openhands/.local/runtime').resolve(strict=True)
    python=runtime/'agent-server/bin/python3.12'
    node=Path(os.environ['NODE_HOME'])/'bin/node'
    require(python.is_file() and node.is_file())
    result={'stage':'bootstrap','pass':False}
    try:
        with tempfile.TemporaryDirectory(dir=d,prefix='test-') as name:
            scratch=Path(name)
            # Never inherit bearer tokens, API keys, session clients, PG overrides,
            # CA overrides, npm config or existing OpenHands/agent state.
            env={k:os.environ[k] for k in ('DF_NO_GIT','JAVA_HOME','NODE_HOME','M9_GUARDED_WEB')}
            env.update(HOME=name, TMPDIR=name, XDG_CONFIG_HOME=name+'/config', XDG_CACHE_HOME=name+'/cache',
                       XDG_DATA_HOME=name+'/data', OH_PERSISTENCE_DIR=name+'/persistence',
                       M9_RUNTIME=str(runtime), M9_REPO=str(ROOT), PATH=str(node.parent)+':/usr/bin:/bin',
                       LANG='C.UTF-8', PYTHONDONTWRITEBYTECODE='1', LITELLM_LOCAL_MODEL_COST_MAP='True',
                       DO_NOT_TRACK='1', OTEL_SDK_DISABLED='true', NO_PROXY='127.0.0.1,localhost',
                       PLAYWRIGHT_BROWSERS_PATH=str(Path.home()/'.cache/ms-playwright'))
            env.update({k:os.environ[k] for k in ('DF_PG_URL','DF_PG_USER','DF_PG_PASSWORD')})
            # Only the single foreground driver inherits the guard descriptor.
            proc=subprocess.run([python,'-I','-S','-B',HERE/'stack.py'],cwd=scratch,env=env,
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,pass_fds=(9,))
            result['stage']='driver'
            report=scratch/'counts.json'
            if report.is_file() and report.resolve()==report:
                value=json.loads(report.read_bytes())
                require(isinstance(value,dict) and all(re.fullmatch('[a-zA-Z0-9_-]{1,48}',key) and
                        (type(x) in (int,bool) or (key=='stage' and re.fullmatch('[a-z0-9_-]{1,64}',x)))
                        for key,x in value.items()))
                result=value
            require(proc.returncode==0 and result.get('pass') is True and result['stage']=='complete')
        result['privateFixtureRemoved']=True
        return 0
    except Exception:
        result['pass']=False
        return 1
    finally:
        with (d/'acceptance.json').open('x') as out:
            json.dump(result,out,sort_keys=True);out.write('\n')


if __name__=='__main__':
    sys.exit(main())
