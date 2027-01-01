# FlowGrid

FlowGrid is a local workflow orchestration engine with a Java backend and a React dashboard. Define tasks and their dependencies, run a specific workflow version, and inspect each task's progress, retries and audit history.

## Try the order workflow

What happens when a payment succeeds but the caller never receives the acknowledgement? The demo simulates that failure and retries the payment. You can check that two attempts produced one simulated charge before invoice and notification ran in parallel.

```mermaid
flowchart LR
    V[Validate order] --> P[Payment]
    P --> I[Invoice]
    P --> N[Notification]
```

[Local setup](#run-locally) · [API example](#api-example) · [Postman](#postman) · [Measured behavior](#measured-behavior) · [Troubleshooting](#limits-and-troubleshooting)

## Features

- Create and version workflows using a visual editor or JSON.
- Run independent tasks concurrently and recover interrupted work.
- Call HTTP services from tasks, with internal addresses blocked by default.
- Pass run input and task outputs into later requests.
- Run or skip tasks with rules over run input and earlier outputs.
- Undo finished work in reverse order when a run fails.
- Cancel a run and undo what it already did.
- Continue a failed run without repeating the work that succeeded.
- Repeat a start request safely without creating a second run.
- Stop tasks that exceed their time limit and retry them under the run policy.
- Follow retries, task outcomes and audit events in the console.
- Manage access with tenant isolation and role-based permissions.
- Inspect metrics and traces using local dashboards.

## Technology

| Area | Stack |
|---|---|
| Engine | Java 21, Spring Boot 3.5, Spring JDBC, Flyway, PostgreSQL 16 |
| Console | React, strict TypeScript, Vite, Tailwind CSS, React Router, TanStack Query, React Flow, Recharts |
| Identity and messaging | Keycloak, Spring Security OAuth2 Resource Server, Apache Kafka in KRaft mode |
| Operations | Actuator, Micrometer, OpenTelemetry, Prometheus, Grafana, Jaeger |
| Verification | Maven Wrapper, JUnit, Testcontainers, Vitest, Playwright, k6, GitHub Actions |

## Run locally

Use a trusted development machine with Git, a POSIX shell, Java 21, Node.js 22.12+ with npm, Docker with Compose v2.24.4+ supporting environment secrets and `!override`, curl and OpenSSL. Allow roughly 6–8 GiB for Docker and several GiB of disk. Initial downloads require internet access. The automated walkthrough also needs Google Chrome. The separate performance lab requires Python 3.9+.

Start Docker and run these commands from the repository root.

```sh
(cd backend && ./mvnw -B -ntp verify)
(cd frontend && npm ci --no-audit --no-fund)
sh demo/run.sh up
sh demo/run.sh ui
```

The demo uses the packaged jar, creates independent Compose volumes under project `flowgrid-demo`, provisions two tenants and deliberately simulates a lost first payment acknowledgement. Leave Vite running. Open [FlowGrid](http://127.0.0.1:35173) using the exact loopback origin. Sign in as `north-admin` with the value of `FLOWGRID_NORTH_ADMIN_PASSWORD` from the generated, ignored `.private/demo/demo.env`. Keep that file private and retain it with its volumes.

In a second terminal at the repository root:

```sh
sh demo/run.sh check
sh demo/run.sh proof
```

The first command drives Chrome through login, registration, versioning, execution, audit delivery, logout and a second tenant's denied lookup. The second queries the recent synthetic runs. Look for **two payment claims, one effect and seven audited events**. The overlap column comes from persisted task timestamps.

Open [Grafana](http://127.0.0.1:33000) with the demo account `local-monitor` and the generated `GRAFANA_ADMIN_PASSWORD` from the same file. Select **FlowGrid → Workflow engine** to see retry activity. In [Jaeger](http://127.0.0.1:36686), select the `flowgrid` service to explore traces.

Stop Vite with Ctrl+C and run `sh demo/run.sh down`. This preserves demo volumes. The standard Compose setup and the performance lab have separate configuration and credentials.

## API example

The following request bodies use the authenticated demo API at `http://127.0.0.1:38080/api/v1`. Send `Authorization: Bearer <access-token>` and `Content-Type: application/json`. The console obtains short-lived access tokens through Keycloak. The guided browser check exercises these calls without copying credentials into a shell.

**Register** with `POST /workflows`. A successful response is 201 with a Location ending in `/workflows/order-demo/versions/1`.

```json
{
  "id": "order-demo",
  "name": "Order pipeline",
  "tasks": [
    {"id": "validate", "dependsOn": []},
    {"id": "payment", "dependsOn": ["validate"], "timeoutMs": 5000},
    {"id": "invoice", "dependsOn": ["payment"]},
    {"id": "notification", "dependsOn": ["payment"]}
  ]
}
```

`timeoutMs` is optional and limits each attempt, from 1 ms to 24 hours. Without it, the engine default of 30 seconds applies (`flowgrid.execution.task-timeout-ms`). A run keeps the limits it started with. A timed out attempt is interrupted, recorded as `TIMED_OUT` and retried under the run policy. The simulated handler takes 100 ms, so a `timeoutMs` of 20 shows a timeout on every attempt.

A task with `http` sends a real request. A task without it stays simulated.

```json
{"id": "charge", "dependsOn": ["validate"], "timeoutMs": 5000,
 "http": {"method": "POST", "url": "https://api.example.com/charges", "body": {"amount": 1000}}}
```

- Any 2xx status succeeds. Connection errors and statuses 408, 425, 429 and 5xx are retried. Everything else fails at once, including redirects, which are never followed.
- Every attempt of a task sends the same `Idempotency-Key`, so the service can ignore repeats.
- Only public addresses are reachable. The check happens on the exact address used to connect. To reach a trusted internal service, an operator lists its `host:port` in `flowgrid.http.allowed-hosts`.
- Custom headers are not supported, and definitions are readable by every tenant member, so never put secrets in a URL or body.

### Passing data between tasks

A run can start with an `input` object, and a successful HTTP task stores its JSON response as its output. The simulated payment stores `{"receiptId": "..."}`. Later tasks name what they need and use it as `{{name}}` in the URL path, the query or the body.

```json
{"id": "invoice", "dependsOn": ["payment"],
 "inputs": {
   "order": {"path": "/orderId"},
   "receipt": {"task": "payment", "path": "/receiptId"}
 },
 "http": {"method": "POST", "url": "https://api.example.com/orders/{{order}}/invoices",
          "body": {"receipt": "{{receipt}}"}}}
```

Start it with `{"input": {"orderId": "A-100"}}`. Read stored values from `GET /executions/{id}/input` and `GET /executions/{id}/output?taskId=payment`.

- `path` is a JSON Pointer. Leave `task` out to read the run input. Otherwise it must be a task this one depends on, directly or not.
- A body value that is only `{{name}}` keeps its type, such as a number or object. URL values are encoded and can never change the host or path structure.
- A missing input fails the task without a retry, because the stored data will not change.
- Input, bodies and outputs are limited to 65,536 characters each. A response that is larger or is not JSON still succeeds, but has no output.

### Rules

Add `when` to run a task only if a condition is true. Otherwise the task is skipped and the run continues.

```json
{"id": "review", "dependsOn": ["payment"],
 "inputs": {"amount": {"path": "/amount"}},
 "when": "amount > 10000"}
```

Rules use the [Common Expression Language](https://cel.dev) and can only read the named `inputs` of their task. Other examples are `country in ["IN", "US"]`, `items.exists(i, i.price > 100)` and `has(order.coupon)`.

- A rule is part of the workflow version, so changing it creates a new version and running work keeps the old one. Syntax errors and unknown names are rejected when saving.
- Tasks that depend on a skipped task still run, so two branches can join again. A task that reads the output of a skipped task is skipped too.
- A rule that has no answer, such as comparing text with a number, fails the task without a retry.
- Rules have no clock or network access and stop after 10,000 loop steps, so a retry always gives the same answer.

### Undoing work after a failure

Add `undo` to a task whose effect must be reversed if a later task fails.

```json
{"id": "reserve", "dependsOn": ["payment"],
 "http": {"method": "POST", "url": "https://api.example.com/reservations"},
 "undo": {
   "inputs": {"id": {"task": "reserve", "path": "/id"}},
   "http": {"method": "DELETE", "url": "https://api.example.com/reservations/{{id}}"}
 }}
```

When a run fails, FlowGrid waits for running branches, then adds a task such as `undo:reserve` for each finished task that has an `undo`. Later work is undone first. The run stays `RUNNING` until this ends and then becomes `FAILED`. A simulated task uses `"undo": {}`, which refunds the simulated payment.

- Undo tasks get the same retries, time limits, crash recovery, history and audit events as other tasks.
- If an undo fails, the run reports it and leaves the work before it in place, because that work may still be needed. Other branches are still undone. Retry the run once the problem is fixed to finish the undo.
- Only tasks that succeeded are undone. A task that timed out may still have had an effect, so check those with the service.
- Undo requests can repeat after a crash. They send a stable `Idempotency-Key` that differs from the key of the original request.

**Start** with `POST /workflows/order-demo/versions/1/executions`. Omit the body to use defaults, or supply `input`, the complete run policy below, or both.

```json
{
  "retryPolicy": {
    "maxAttempts": 3,
    "initialDelayMs": 4000,
    "multiplier": 2,
    "maxDelayMs": 30000,
    "jitter": 0
  }
}
```

A 202 response contains `executionId` and a Location for polling.

Send an `Idempotency-Key` header, such as an order number or a UUID, to make a start safe to repeat after a lost response. The same key and request return the first run with `Idempotent-Replayed: true`, even if that run has finished or the engine is full. Using the key for a different request returns 422. Keys belong to the tenant, have 1 to 200 visible characters and last as long as the run. A start rejected with 503 does not use up its key. Without the header, every request creates another execution.

### Postman

Import [the collection](postman/flowgrid.postman_collection.json) to create a workflow, change it, run it with input and read the results. It also checks that stale edits, missing tokens and internal addresses are refused.

1. Start the demo with `sh demo/run.sh up`. The console does not need to run.
2. Open the collection's **Authorization** tab and choose **Get New Access Token**. Sign in as `north-admin` with the password from `.private/demo/demo.env`, then choose **Use Token**.
3. Choose **Run** to send everything in order, or send requests one at a time.

Tokens last five minutes. The collection contains no credentials, so remove any token before exporting it again. Placeholders such as `{{order}}` belong to FlowGrid, so do not create Postman variables with the same names.

For the standard local setup, change the ports in the collection variables to 8080, 8180 and 5173. The HTTP task in the example also needs its target listed in `flowgrid.http.allowed-hosts`, which the demo already does.

### Cancelling a run

`POST /executions/{id}/cancel` stops a run. The caller needs the operator or admin role, and the console has a **Cancel run** button.

- Tasks that have not started are skipped, and nothing is retried.
- An attempt that is already running may finish, within its time limit, so FlowGrid knows its result. Interrupting a payment would leave nobody sure whether it happened.
- Finished tasks that define `undo` are then undone, and the run becomes `CANCELLED`. Until then it stays `RUNNING`.
- Cancelling twice changes nothing. A run that has finished, or is already being undone after a failure, returns 409.

### Retrying a failed run

`POST /executions/{id}/retry` continues a failed run after the cause is fixed. The caller needs the operator or admin role, and the console shows a button when a retry is possible.

- Failed tasks and the tasks skipped because of them run again with a full set of attempts. Tasks that succeeded keep their output and are not repeated, and rule decisions stand.
- The run keeps its workflow version and input. To change either, start a new run.
- Once a run has been undone it cannot continue, because its earlier work no longer stands. If an undo task failed, retrying finishes the undo instead.
- A run that is active, succeeded, cancelled or fully undone returns 409. A retry needs free capacity, like a start, and otherwise returns 503.
- Attempts keep counting up in the history, and requests keep their `Idempotency-Key`.

## Measured behavior

In a local [k6 test series](performance/workflows.js), all 1,637 accepted four-task workflows completed. A 30-second, eight-user run completed 9.14 workflows/s with an 8.36 ms mixed HTTP P95. Server-side workflow P95 was 887 ms. During a separate spike, 262 of 392 starts were rejected at capacity. These measurements use a synthetic 100 ms task handler and a single machine.

## Limits and troubleshooting

FlowGrid is a local engineering project. It runs simulated and basic HTTP tasks, uses single-node infrastructure and assumes a trusted Docker host. At-least-once execution requires provider-specific deduplication or reconciliation. A timeout cannot undo work the task already caused, and a handler that ignores interruption may still be running when its retry starts. The demo is unsuitable for public exposure or real payments.

| Symptom | First check |
|---|---|
| Port in use | Check `docker ps` and local listeners. The demo needs 35173, 38080, 38180, 33000, 39090 and 36686. Stop only the conflicting service you own. |
| Login fails | Use the exact origin `http://127.0.0.1:35173`. Check [API health](http://127.0.0.1:38080/actuator/health) and use the credentials that initialized this demo volume. |
| npm reports ENOTEMPTY | Stop the relevant Vite process and retry `npm ci` in a clean checkout with the lockfile intact. |
| Timeline trails a successful run | Refresh from the start. Inspect the outbox and Kafka panels before starting another execution. |
| Empty or unstable charts | Check [Prometheus targets](http://127.0.0.1:39090/targets) and allow multiple five-second scrapes. Short tasks can finish between samples. |
