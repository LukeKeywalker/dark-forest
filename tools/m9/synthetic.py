"""M9 guard child only. No live credentials, data or services. Publish counts/stages only."""
import ast
import base64
import csv
import hashlib
import contextlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
V = ROOT / 'target/verification'
HERE = ROOT / 'tools/m9'


def require(ok):
    if not ok:
        raise ValueError('guarded synthetic check failed')


def guarded():
    require(len(sys.argv) == 2 and Path.cwd() == ROOT and os.environ.get('DF_NO_GIT') == '1')
    d = Path(sys.argv[1])
    require(d.resolve(strict=True) == d and d.parent == V and re.fullmatch('m4-M9-synthetic-[A-Za-z0-9._-]+', d.name))
    require(os.path.samestat(os.fstat(9), (ROOT / 'project/build.properties').stat()))
    require(d.stat().st_uid == os.getuid() and d.stat().st_mode & 0o777 == 0o700)
    for p in (d/'xml-fresh.marker', d/'manifest-pre.sha256', V/'pg.run', V/'pg.env', d/'web/dist/main.js'):
        require(p.is_file() and p.resolve() == p)
    require(os.environ['M9_GUARDED_WEB'] == str(d/'web') and not os.path.lexists(d/'synthetic.json'))
    require(re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:[0-9]+/darkforest', os.environ['DF_PG_URL']))
    require(os.environ['DF_PG_USER'] == 'darkforest' and os.environ['DF_PG_PASSWORD'])
    return d


def units(label, modules, result, cwd=None):
    suite = unittest.defaultTestLoader.loadTestsFromNames(modules) if modules else unittest.defaultTestLoader.discover(str(cwd))
    run = unittest.TestResult()
    with contextlib.redirect_stderr(io.StringIO()), contextlib.redirect_stdout(io.StringIO()):
        suite.run(run)
    failures = run.failures + run.errors
    bad = []
    for _, text in failures[:20]:
        locations = re.findall(r'/(test_[a-z_]+\.py|feed\.py|cli\.py|df_ownership\.py)", line (\d+)',text)
        bad.append(locations[-1] if locations else 'import')
    result[label] = dict(tests=run.testsRun, errors=len(run.errors), failures=len(run.failures),
                         skipped=len(run.skipped), locations=bad)
    return run.testsRun > 0 and run.wasSuccessful() and not run.skipped and not run.expectedFailures


def main():
    d = guarded()
    result = {}
    sys.path.insert(0,str(ROOT))
    env = {k: os.environ[k] for k in ('PATH','HOME','TMPDIR','JAVA_HOME','M9_GUARDED_WEB','DF_NO_GIT')}
    db = {k:os.environ[k] for k in ('DF_PG_URL','DF_PG_USER','DF_PG_PASSWORD')}
    try:
        result['stage'] = 'source'
        for p in (HERE/'bridge').glob('*.py'):
            ast.parse(p.read_bytes())
        # Only four source files in the scoped installation; no installation
        # imports, live startup, edits, or collection of reconstructed source.
        from tools.m9.native.backend.source_patch import TRANSFORMS
        runtime = (Path.home()/'Projects/openhands/.local/runtime').resolve(strict=True)
        install = runtime/'agent-server/lib/python3.12/site-packages'
        records = {}
        for pkg in ('openhands_agent_server','openhands_sdk'):
            record = install/(pkg+'-1.69.0.dist-info')/'RECORD'
            require(record.resolve(strict=True) == record)
            with record.open() as f:
                records.update({name:sha for name,sha,_ in csv.reader(f) if name.removeprefix('openhands/') in TRANSFORMS})
        n = 0
        for name, transform in TRANSFORMS.items():
            result['stage'] = 'patch-'+Path(name).stem
            p = install/'openhands'/name
            require(p.resolve(strict=True) == p)
            original = p.read_text()
            sha = base64.urlsafe_b64encode(hashlib.sha256(original.encode()).digest()).decode().rstrip('=')
            require(records.get('openhands/'+name) == 'sha256='+sha)
            require(transform(original) != original)
            n += 1
        result['nativeAnchors'] = n
        result['stage'] = 'feed'
        ok = units('feed', ['tools.m9.feed.tests.test_cli','tools.m9.feed.tests.test_feed'],result)
        result['stage'] = 'native'
        ok &= units('guard', ['tools.m9.native.backend.tests.test_df_ownership'],result)
        ok &= units('provision', ['tools.m9.native.backend.live.tests.test_live_binding'],result)
        ref = ROOT/'integrations/agent-canvas'
        sys.path.insert(0,str(ref))
        ok &= units('reference', None, result, ref/'tests')
        result['stage'] = 'native-ui'
        p = subprocess.run(['node','tools/m9/native/ui/check.mjs'],stdin=subprocess.DEVNULL, env=env,
                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=30)
        result['ui'] = p.returncode == 0 and p.stdout == b'owner-transport-ok\n'
        ok &= result['ui']
        result['stage'] = 'classpath'
        cp = ROOT/'server/target/streams/test/fullClasspath/_global/streams/export'
        require(cp.resolve(strict=True) == cp and cp.stat().st_size <= 1024*1024)
        entries = [Path(p) for p in cp.read_text().strip().split(os.pathsep)]
        require(all(p.is_absolute() and p.exists() and (p.is_dir() or p.suffix == '.jar') for p in entries))
        require(any((p/'darkforest/server/M9Scenario.class').is_file() for p in entries))
        result['stage'] = 'scala'
        child = subprocess.run([env['JAVA_HOME']+'/bin/java','-XX:ActiveProcessorCount=2','-Xmx768m',
            '-Djava.io.tmpdir='+env['TMPDIR'],'-cp',os.pathsep.join(map(str,entries)),'darkforest.server.M9Scenario'],
            env={**env,**db},stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        stages = re.findall(rb'^m9-result:([a-z-]{1,48})$',child.stdout,re.M)
        result['scenario'] = stages[0].decode('ascii') if len(stages)==1 else 'no-report'
        clean = child.returncode == 0 and stages == [b'complete']
        ok &= clean
        if clean:
            result['stage'] = 'native-pg'
            from tools.m9.native.backend.tests import pg_boundary
            # libpq is only used for SQL compatibility in this test, never
            # inherit connection defaults from the workstation.
            for k in list(os.environ):
                if k.startswith('PG'):
                    del os.environ[k]
            result['nativeSyntheticEffects'] = pg_boundary.main()
            ok &= result['nativeSyntheticEffects'] == 6
        result['stage'] = 'complete' if ok else 'failed'
        return 0 if ok else 1
    except Exception as error:
        import traceback
        result['lines'] = [f.lineno for f in traceback.extract_tb(error.__traceback__)
                           if Path(f.filename).name in {'pg_boundary.py','df_native.py','synthetic.py','source_patch.py'}]
        return 1
    finally:
        with (d/'synthetic.json').open('x') as out:
            json.dump(result, out, sort_keys=True)
            out.write('\n')


if __name__ == '__main__':
    sys.exit(main())
