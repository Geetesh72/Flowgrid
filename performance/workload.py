import json
import os
import secrets
import subprocess
import time

from lab import PRIVATE, STATE, db, token, wait, ready, workers


def run(mode):
    if mode not in ('baseline','load','stress','spike','soak'):
        raise ValueError('Unknown scenario')
    ready()
    capacity = workers()
    prefix = 'bench-' + secrets.token_hex(6)
    project = json.loads(STATE.read_text())['project']
    env = dict(os.environ, TOKEN_A=token(), TOKEN_B=token('b'), SCENARIO=mode, RUN=prefix)
    cmd = ['docker','run','--rm','-i','--network',project+'_default']
    for name in ('TOKEN_A','TOKEN_B','SCENARIO','RUN'):
        cmd.extend(['-e',name])
    cmd.extend(['grafana/k6:1.4.2','run','--quiet','-'])
    with open('performance/workflows.js') as script:
        process = subprocess.Popen(cmd, env=env, stdin=script, stdout=subprocess.PIPE, text=True)
    peak = [0]*4
    deadline = time.monotonic()+165
    while process.poll() is None:
        if time.monotonic()>deadline:
            process.terminate()
            raise TimeoutError(mode)
        sample = db("""SELECT
            (SELECT count(*) FROM task_executions WHERE status='PENDING'),
            (SELECT count(*) FROM task_executions WHERE status='RUNNING'),
            (SELECT count(*) FROM outbox_events WHERE status<>'PUBLISHED'),
            (SELECT count(*) FROM outbox_events o LEFT JOIN audit_events a USING(event_id)
             WHERE o.status='PUBLISHED' AND a.event_id IS NULL)""")
        peak = list(map(max,peak,map(int,sample.split('|'))))
        time.sleep(.7)
    report = json.loads(process.stdout.read())
    report.update(prefix=prefix, peak_pending_running_unpublished_unaudited=peak)
    wait(lambda: db("SELECT count(*) FROM workflow_executions WHERE status IN ('QUEUED','RUNNING')")=='0')
    wait(lambda: db("""SELECT count(*) FROM outbox_events o LEFT JOIN audit_events a USING(event_id)
                       WHERE o.status<>'PUBLISHED' OR a.event_id IS NULL""")=='0', 150)
    where = f"WHERE e.workflow_id LIKE '{prefix}-%'"
    stats = db(f"""SELECT count(*), count(*) FILTER (WHERE status='SUCCEEDED'),
        percentile_cont(.95) within group (order by extract(epoch from finished_at-created_at))
        FROM workflow_executions e {where};
        SELECT count(*),percentile_cont(.95) within group (order by extract(epoch from a.recorded_at-o.occurred_at))
        FROM outbox_events o JOIN audit_events a USING(event_id)
        JOIN workflow_executions e ON e.id=o.execution_id {where};
        SELECT sum(extract(epoch from t.finished_at-t.claimed_at)) FROM task_attempts t
        JOIN workflow_executions e ON e.id=t.execution_id {where};""").splitlines()
    runs, successes, p95 = stats[0].split('|')
    audits, lag = stats[1].split('|')
    report.update(runs=int(runs), successes=int(successes), server_p95_s=float(p95),
                  audits=int(audits), audit_p95_s=float(lag), busy_slot_seconds=float(stats[2]))
    report.update(workers=capacity, slot_utilization=float(stats[2])/capacity/report['seconds'])
    print(json.dumps(report), flush=True)
    (PRIVATE / (prefix+'.json')).write_text(json.dumps(report,indent=2))
    if (process.returncode or report['accepted']['count'] != int(runs) or runs != successes
            or int(audits) != int(runs)*6 or report['completed']['count'] != int(successes)):
        raise RuntimeError('k6 or durable reconciliation failed')
