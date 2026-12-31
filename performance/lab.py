"""Local, isolated performance project. No development credentials or volumes."""
import base64
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
from urllib import request, parse, error
from uuid import UUID

ROOT = Path(__file__).resolve().parents[1]
os.chdir(ROOT)
lab_name = os.getenv('PERF_LAB', 'perf')
if not re.fullmatch('perf(-[a-z0-9]{1,16})?', lab_name):
    raise ValueError('Use perf or perf-SUFFIX')
PRIVATE = ROOT / '.private' / lab_name
STATE = PRIVATE / 'state.json'
ISSUER = 'http://127.0.0.1:28180/realms/flowgrid'
API = 'http://127.0.0.1:28080/api/v1'
os.umask(0o077)


def initialize():
    PRIVATE.mkdir(parents=True, exist_ok=True)
    if STATE.exists():
        return
    keys = re.findall(r'^([A-Z_]+PASSWORD)=$', Path('.env.example').read_text(), re.M)
    env = {key: secrets.token_hex(24) for key in keys + ['PERF_A', 'PERF_B']}
    with STATE.open('x') as f:
        json.dump(dict(project='fgbench' + secrets.token_hex(6), env=env), f)


def compose(*args, sql=None, timeout=210):
    state = json.loads(STATE.read_text())
    project = state['project']
    if not re.fullmatch('fgbench[a-f0-9]{12}', project):
        raise ValueError('Invalid lab project')
    env = dict(os.environ, **state['env'], FLOWGRID_DEMO_RETRY='false')
    cmd = ['docker','compose','--env-file','/dev/null','-p',project,'-f','infrastructure/compose.yaml',
           '-f','performance/compose.yaml','--profile','monitoring',*args]
    return subprocess.run(cmd, env=env, check=True, input=sql, text=True,
                          stdout=subprocess.PIPE, timeout=timeout).stdout.strip()


def db(sql):
    return compose('exec','-T','postgres','psql','-U','flowgrid','-XAtq','-v','ON_ERROR_STOP=1',
                   sql=sql, timeout=20)


def wait(check, seconds=90):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            if check():
                return
        except (OSError, error.URLError):
            pass
        time.sleep(.4)
    raise TimeoutError('Lab condition timed out')


def fetch(url, data=None, headers=None):
    with request.urlopen(request.Request(url, data, headers or {}), timeout=6) as response:
        return json.load(response)


def token(tenant='a'):
    secret = json.loads(STATE.read_text())['env']['PERF_' + tenant.upper()]
    data = parse.urlencode(dict(client_id='perf-' + tenant, client_secret=secret,
                                grant_type='client_credentials')).encode()
    return fetch(ISSUER + '/protocol/openid-connect/token', data)['access_token']


def api(path, body=None, tenant='a'):
    if isinstance(body, dict):
        body = json.dumps(body).encode()
    return fetch(API + path, body,
                 {'Authorization':'Bearer ' + token(tenant), 'Content-Type':'application/json'})


def workers():
    return int(compose('exec','-T','api','printenv','FLOWGRID_EXECUTION_WORKERS'))


def ready():
    wait(lambda: fetch('http://127.0.0.1:28080/actuator/health')['status'] == 'UP')


def start():
    initialize()
    if os.getenv('PERF_WORKERS','4') not in ['4','8']:
        raise ValueError('Choose 4 or 8 workers')
    compose('up','-d','--wait')
    ready()
    for tenant in ['a','b']:
        # Provision only server-created identities in this dedicated realm.
        sub = UUID(json.loads(base64.urlsafe_b64decode(token(tenant).split('.')[1]+'==='))['sub'])
        db(f"""INSERT INTO tenants VALUES ('perf-{tenant}') ON CONFLICT DO NOTHING;
            INSERT INTO tenant_memberships VALUES ('{ISSUER}', '{sub}', 'perf-{tenant}') ON CONFLICT DO NOTHING;""")
        api('/executions?limit=1', tenant=tenant)
    print('Ready: two authenticated lab tenants')


if __name__ == '__main__':
    action = sys.argv[1]
    if action == 'up':
        start()
    elif action == 'down':
        compose('down')  # keep all volumes
    elif action == 'test':
        from workload import run
        run(sys.argv[2])
    elif action == 'failures':
        from failures import experiments
        experiments()
    else:
        raise SystemExit('Use up, test SCENARIO, failures or down')
