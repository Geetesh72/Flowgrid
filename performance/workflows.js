import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate, Counter, Trend } from 'k6/metrics';

const scenarios = {
  baseline: { vus: 1, duration: '15s' },
  load: { vus: 8, duration: '30s' },
  stress: { stages: [[10, 8], [15, 24], [10, 40], [5, 0]] },
  spike: { stages: [[5, 2], [1, 48], [8, 48], [1, 2], [5, 0]] },
  soak: { vus: 4, duration: '120s' },
};
const mode = __ENV.SCENARIO;
const spec = scenarios[mode];
if (!spec || !__ENV.TOKEN_A || !__ENV.TOKEN_B) throw Error('Use lab.py test SCENARIO');
const ramp = spec.stages;
export const options = {
  scenarios: { workflows: {
    ...(ramp ? {executor:'ramping-vus', startVUs:1, gracefulRampDown:'20s',
      stages:ramp.map(([s,target]) => ({duration:s+'s',target}))}
      : {executor:'constant-vus', ...spec}),
    gracefulStop:'20s',
  }},
  systemTags:['name','status','method'],
  summaryTrendStats:['med','p(95)','p(99)'],
  thresholds:{ checks:['rate==1'], completed:['count>0'] },
};

const errors = new Rate('acceptance_errors');
const accepted = new Counter('accepted');
const completed = new Counter('completed');
const duration = new Trend('completion_ms', true);
const base = 'http://api:8080/api/v1';
const tasks = [
  {id:'validate', dependsOn:[]}, {id:'payment', dependsOn:['validate']},
  {id:'invoice', dependsOn:['payment']}, {id:'notification', dependsOn:['payment']},
];

export default function () {
  const id = __ENV.RUN + '-' + __VU + '-' + __ITER;
  const token = (__VU + __ITER) % 2 ? __ENV.TOKEN_A : __ENV.TOKEN_B;
  function call(name, path, body) {
    const params = {headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},
      tags:{name}, timeout:'5s', redirects:0};
    return body === undefined ? http.get(base+path,params) : http.post(base+path,body,params);
  }
  const reg = call('register','/workflows',JSON.stringify({id,name:'Synthetic order',tasks}));
  if (!check(reg, {registered:r=>r.status===201})) return;
  const start = Date.now();
  const result = call('admit','/workflows/'+id+'/versions/1/executions','');
  errors.add(result.status !== 202);
  if (!check(result, {admission:r=>r.status===202 || r.status===503})) return;
  if (result.status === 503) { sleep(0.5); return; }
  accepted.add(1);
  const path = '/executions/'+result.json('executionId');
  let page = '/executions?limit=5';
  for (let n=0; n<2; n++) {
    const res = call('list',page);
    if (!check(res,{listed:r=>r.status===200 && Array.isArray(r.json())})) break;
    const cursor = res.headers['X-Next-Cursor'];
    if (!cursor) break;
    page = '/executions?limit=5&cursor='+encodeURIComponent(cursor);
  }
  while (Date.now()-start < 15000) {
    sleep(0.25);
    const res = call('status',path);
    if (!check(res,{retrieved:r=>r.status===200})) return;
    const status = res.json('status');
    if (status==='SUCCEEDED') {
      completed.add(1);
      duration.add(Date.now()-start);
      check(true,{success:Boolean});
      return;
    }
    if (status==='FAILED') break;
  }
  check(false,{success:Boolean});
}

export function handleSummary(data) {
  const names = ['http_reqs','http_req_duration','acceptance_errors','accepted','completed','completion_ms','checks'];
  const report = {scenario:mode, seconds:data.state.testRunDurationMs/1000};
  for (const n of names) report[n] = data.metrics[n]?.values;
  return {stdout:JSON.stringify(report)+'\n'};
}
