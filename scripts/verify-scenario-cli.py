#!/usr/bin/env python3
"""Exercise bin/mockctl against an isolated, disposable local DEMO backend."""
import json
import os
import subprocess
import sys
from pathlib import Path

cli = Path(__file__).resolve().parents[1] / 'bin' / 'mockctl'
env = dict(os.environ, MOCK_PROJECT='DEMO', MOCK_ENV='dev', MOCK_SESSION='cli-test',
           MOCK_BASE_URL='http://127.0.0.1:' + str(int(sys.argv[1])))


def run(*args, data=None, success=True):
    p = subprocess.run([sys.executable, str(cli), '--json', 'scenario', *args], env=env,
                       capture_output=True, text=True, input=json.dumps(data))
    assert (p.returncode == 0) == success, (args, p.stderr)
    return json.loads(p.stdout) if success else None


def check_output(*args, code=0):
    p = subprocess.run([sys.executable, str(cli), 'scenario', *args], env=env,
                       capture_output=True, text=True)
    assert p.returncode == code, (args, p.stderr)
    if code:
        assert p.stderr and not p.stdout and 'Traceback' not in p.stderr
    else:
        assert p.stdout and not p.stderr
    return p.stdout


source = dict(code='ok', rules={'pay': dict(method='POST', path='/scenario/pay', response={'paid': True})})
child = dict(code='blocked', extends='ok', overrides={'pay': dict(statusCode=422, response={'paid': False})})
run('import', '--file', '-', data={'scenarios': [child, source]})
run('import', '--file', '-', data={'scenarios': [source]}, success=False)
run('create', '--file', '-', data=dict(code='cycle', extends='cycle'), success=False)
assert len(run('list')) == 2
assert 'rules=1' in check_output('list', 'DEMO', '--env', 'dev')
assert 'HTTP 422' in check_output('show', 'DEMO', 'blocked')
assert 'HTTP 200' in check_output('show', 'ok', '--project', 'DEMO')
check_output('show', 'missing', code=1)
check_output('verify', code=1)
check_output('use', 'ok', '--ttl', '0m', code=2)
assert run('show', 'blocked')['rules'][0]['statusCode'] == 422
a = run('use', 'ok', '--ttl', '5m')
b = run('use', 'blocked', '--session', 'other')
assert a['token'] != b['token']
assert run('verify')[0]['status'] == 200
assert run('verify', '--session', 'other')[0]['status'] == 422
assert 'HIT' in check_output('logs')
assert 'OK' in check_output('verify')
assert run('logs')[str(a['ruleIds'][0])][0]['matched']
source['rules']['pay']['statusCode'] = 409
run('update', '--file', '-', data=source)
assert run('verify')[0]['status'] == 200
run('use', 'ok')
assert run('verify')[0]['status'] == 409
run('off')
assert not run('current')['active']
assert run('current', '--session', 'other')['active']
run('off', '--session', 'other')
print('scenario CLI OK')
