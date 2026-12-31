"""Read bounded, aggregate diagnostics through the provisioned dashboard data source."""
import base64
import json
import statistics
import time
from urllib.parse import urlencode

from lab import STATE, compose, db, fetch

password = json.loads(STATE.read_text())['env']['GRAFANA_ADMIN_PASSWORD']
headers = {'Authorization':'Basic '+base64.b64encode(('local-monitor:'+password).encode()).decode()}


def grafana(path):
    return fetch('http://127.0.0.1:23000/api/'+path, headers=headers)


dashboard = grafana('dashboards/uid/flowgrid-engine')['dashboard']
expr = dashboard['panels'][0]['targets'][0]['expr']
print(dashboard['title'], expr)
for query in [expr,'max(flowgrid_tasks_pending)','max(hikaricp_connections_pending)',
              'max(flowgrid_outbox_backlog)','max(flowgrid_workers_capacity)']:
    params = urlencode(dict(query=query,start=int(time.time())-180,end=int(time.time()),step=5))
    series = grafana('datasources/proxy/uid/flowgrid-prom/api/v1/query_range?'+params)['data']['result']
    values = [float(v) for s in series for _,v in s['values']]
    print(query, 'max',max(values), 'samples',len(values))

for op in ['task.execute','postgres.complete','kafka.publish','postgres.admit']:
    params = urlencode(dict(service='flowgrid',operation=op,limit=100,lookback='1h'))
    traces = fetch('http://127.0.0.1:26686/api/traces?'+params)['data']
    times = [s['duration']/1000 for t in traces for s in t['spans'] if s['operationName']==op]
    if times:
        print(op,len(times),'median ms', statistics.median(times))

print(db("""EXPLAIN (ANALYZE, BUFFERS)
    SELECT id,status FROM workflow_executions WHERE tenant_id='perf-a'
    ORDER BY created_at DESC,id DESC LIMIT 6;
    EXPLAIN (ANALYZE, BUFFERS)
    SELECT id FROM workflow_executions WHERE status IN ('QUEUED','RUNNING')
    ORDER BY created_at,id LIMIT 1;"""))

# Offset lag is a point-in-time complement to the database audit latency.
offsets = compose('exec', '-T', 'kafka', '/opt/kafka/bin/kafka-consumer-groups.sh',
                  '--bootstrap-server', 'kafka:9092', '--group', 'flowgrid-audit-v1', '--describe')
for row in offsets.splitlines():
    parts = row.split()
    if len(parts) >= 6 and parts[0] == 'flowgrid-audit-v1':
        print('Kafka partition', parts[2], 'offset lag', parts[5])
