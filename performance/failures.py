"""Faults target only the uniquely named lab. No volume deletion or schema changes."""
from concurrent.futures import ThreadPoolExecutor
import secrets
from time import monotonic
from urllib.error import HTTPError
from uuid import UUID

from lab import fetch, api, compose, db, ready, wait, workers


def require(value, message):
    if not value:
        raise RuntimeError(message)


def launch(tasks):
    name = 'fault-' + secrets.token_hex(6)
    api('/workflows', dict(id=name, name='Synthetic fault',
                           tasks=[dict(id=t, dependsOn=[]) for t in tasks]))
    reply = api('/workflows/'+name+'/versions/1/executions', b'')
    return str(UUID(reply['executionId']))


def done(run):
    wait(lambda: api('/executions/'+run)['status']=='SUCCEEDED', 75)


def delivered(run, count):
    wait(lambda: db(f"""SELECT count(*) FROM outbox_events o JOIN audit_events USING(event_id)
        WHERE o.execution_id='{run}' AND status='PUBLISHED'""")==str(count), 120)


def worker():
    # Gate the simulated provider until an owned claim is visible. The lock expires
    # independently of the application process, even if the harness disconnects.
    with ThreadPoolExecutor(1) as pool:
        gate = pool.submit(db, 'BEGIN; LOCK TABLE simulated_payments IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(9); COMMIT;')
        wait(lambda: db("SELECT count(*) FROM pg_locks WHERE relation='simulated_payments'::regclass AND mode='AccessExclusiveLock' AND granted")=='1',5)
        run = launch(['payment'])
        wait(lambda: db(f"SELECT status FROM task_executions WHERE execution_id='{run}'")=='RUNNING',5)
        start = monotonic()
        try:
            compose('kill','-s','SIGKILL','api')
        finally:
            compose('start','api')
        gate.result()
    ready()
    done(run)
    elapsed = monotonic()-start
    history = db(f"SELECT outcome FROM task_attempts WHERE execution_id='{run}' ORDER BY claim_number")
    require(history.splitlines()==['LEASE_EXPIRED','SUCCEEDED'], 'Expected one lease recovery')
    require(db(f"SELECT count(*) FROM simulated_payments WHERE idempotency_key='{run}:payment'")=='1', 'Payment count')
    delivered(run,3)
    print('Worker kill to success, seconds',round(elapsed,2),'one expired claim, one effect')


def broker():
    try:
        compose('stop','kafka')
        run = launch(['payment'])
        done(run)
        queued = db(f"SELECT count(*) FROM outbox_events WHERE execution_id='{run}' AND status<>'PUBLISHED'")
        require(queued=='3' and db(f"SELECT count(*) FROM audit_events WHERE execution_id='{run}'")=='0',
                'Expected three durable events awaiting publication')
    finally:
        start = monotonic()
        compose('start','kafka')
    delivered(run,3)
    print('Kafka start to three audited events, seconds',round(monotonic()-start,2))


def database():
    run = launch(['db-'+str(i) for i in range(80)])
    wait(lambda: db(f"SELECT count(*) FROM task_executions WHERE execution_id='{run}' AND status='PENDING'") not in ('0',''), 3)
    try:
        compose('stop','postgres')
        try:
            fetch('http://127.0.0.1:28080/actuator/health')
        except HTTPError as exc:
            require(exc.code == 503, 'Expected unhealthy API during outage')
        else:
            raise RuntimeError('Health stayed UP')
        try:
            api('/executions/'+run)
        except HTTPError as exc:
            require(exc.code in (401, 403, 500, 503), 'Unexpected read failure')
            print('Unavailable database, HTTP',exc.code)
        else:
            raise RuntimeError('Database read unexpectedly succeeded')
    finally:
        start = monotonic()
        compose('start','postgres')
    ready()
    done(run)
    elapsed = monotonic()-start
    delivered(run,82)
    print('Database start to recovered 80-task execution, seconds',round(elapsed,2))


def saturation():
    capacity = workers()
    start = monotonic()
    run = launch(['parallel-'+str(i) for i in range(96)])
    def saturated():
        counts = db(f"""SELECT count(*) FILTER (WHERE status='RUNNING'),
            count(*) FILTER (WHERE status='PENDING')
            FROM task_executions WHERE execution_id='{run}'""")
        running, pending = map(int, counts.split('|'))
        require(running <= capacity, 'Worker capacity exceeded')
        if running == capacity and pending:
            print('Full worker pool', running, 'pending', pending)
            return True
        return False
    wait(saturated, 5)
    done(run)
    elapsed = monotonic()-start
    require(db(f"SELECT count(*) FROM task_attempts WHERE execution_id='{run}'")=='96','Unexpected invocation count')
    delivered(run,98)
    print('96 successes in seconds',round(elapsed,2))


def experiments():
    ready()
    require(db("SELECT count(*) FROM workflow_executions WHERE status IN ('QUEUED','RUNNING')")=='0',
            'Run experiments alone')
    for experiment in (worker, broker, database, saturation):
        experiment()
