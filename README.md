# FlowGrid

A config-driven workflow engine that runs independent tasks concurrently and recovers abandoned task claims with PostgreSQL.

## Status

Milestone 5A adds immutable version creation and paginated dashboard queries. FlowGrid records workflow transitions in a PostgreSQL transactional outbox. A separate relay publishes them to local Apache Kafka. The audit consumer stores one history entry per event UUID. PostgreSQL still schedules tasks and owns retries, leases and execution state. Kafka downtime delays audit delivery while workflows continue.

## Local development

Use Java 21 and a Docker-compatible runtime with Compose. The Maven Wrapper downloads Maven and dependencies. Start Docker before running tests. Compose runs PostgreSQL 16 and a single Apache Kafka 3.9.1 KRaft broker. Testcontainers starts separate disposable PostgreSQL and Kafka instances during verification.

Work from the inner `flowgrid/` directory containing this README, `backend/` and `infrastructure/`. Run `git rev-parse --show-toplevel` here before staging. The project does not require files from its parent directory.

**Tests only** — Run `./mvnw verify` from `backend/` with Docker running. The tests use disposable databases and brokers. Leave development datasource overrides unset. No local database password is needed for the tests.

**Local application** — `FLOWGRID_DB_PASSWORD` is required by both Compose and Spring Boot. [The template](.env.example) lists the variables. For an existing PostgreSQL volume, use the matching password or follow the [rotation instructions](infrastructure/README.md). For a new database, this one-time macOS/Linux command generates a private, ignored file. It refuses to overwrite an existing file.

```bash
(umask 077; set -C; value=$(openssl rand -hex 32) && printf 'FLOWGRID_DB_PASSWORD=%s\n' "$value" > .env)
```

In each new shell, load only your own trusted local file. Keep shell tracing off. Run the following from the project directory. Spring Boot does not automatically read a Compose environment file.

```bash
set -a
. ./.env
set +a
docker compose -f infrastructure/compose.yaml up -d --wait
cd backend
./mvnw clean verify
./mvnw spring-boot:run
```

Alternatively export the variable through your shell or IDE. PowerShell users can set it for the current process with `$env:FLOWGRID_DB_PASSWORD = [System.Net.NetworkCredential]::new("", (Read-Host -AsSecureString)).Password` and use `.\mvnw.cmd`. The optional `FLOWGRID_PG_PORT` changes the default host port for both services. Keep `.env`, credentials, database dumps and generated reports out of Git. The application and infrastructure bind to loopback by default. This local setup has no authentication on the HTTP API.

Flyway applies migrations at startup. [Local database setup](infrastructure/README.md) covers ports, overrides and shutdown. Named volumes preserve database and broker data across restarts.

Open http://localhost:8080/actuator/health. Expected response: `{"status":"UP"}`.

To build an executable JAR, run `./mvnw package` inside backend. Then run `java -jar target/flowgrid-backend-0.1.0-SNAPSHOT.jar`.

## Register a workflow

With the backend running, use a second terminal on macOS or Linux.

```bash
base=http://localhost:8080/api/v1/workflows
curl -i -H 'Content-Type: application/json' -d '{
  "id": "order",
  "name": "Order",
  "tasks": [
    {"id": "validate", "dependsOn": []},
    {"id": "payment", "dependsOn": ["validate"]},
    {"id": "invoice", "dependsOn": ["payment"]},
    {"id": "notification", "dependsOn": ["payment"]}
  ]
}' "$base"
curl -i "$base/order/versions/1"
curl -i "$base"
```

On a fresh database the first POST returns 201 with `Location: /api/v1/workflows/order/versions/1`. Both reads return 200. Repeating the POST returns 409, including after a restart. Use the existing definition or change the ID. Invoice and notification both depend on payment. No tasks run during registration.

See the [workflow API contract](docs/workflow-api.md) for validation and error examples. Run `./mvnw clean verify` in `backend/` to test and package the service.

## Run the registered workflow

Start a new execution without a request body.

```bash
curl -i -X POST http://localhost:8080/api/v1/workflows/order/versions/1/executions
```

Expect HTTP 202. Copy the returned `executionId` into the next command, or use the relative path in the Location header.

```bash
executionId=88c77970-fb40-4613-921e-2f3453d210ae
curl -i "http://localhost:8080/api/v1/executions/$executionId"
```

Repeat the GET until the status is `SUCCEEDED` or `FAILED`. Repeating the POST creates a separate run. At capacity a new start returns 503. See the [execution API](docs/execution-api.md) and [scheduler design](docs/architecture.md#claims-and-recovery) for details.

## Create version 2 and query the dashboard APIs

After registering version 1, submit the complete new graph. An existing execution stays on version 1 even if it is still running.

```bash
api=http://localhost:8080/api/v1
curl -i -H 'Content-Type: application/json' -d '{
  "expectedBaseVersion": 1,
  "name": "Order review",
  "tasks": [
    {"id":"validate","dependsOn":[]},
    {"id":"review","dependsOn":["validate"]}
  ]
}' "$api/workflows/order/versions"
curl -i "$api/workflows/order/versions/1"
curl -i "$api/workflows/order/versions/2"
curl -i "$api/workflows/order/versions?limit=1"
curl -i "$api/workflows/order/versions?limit=1&cursor=2"
curl -i -X POST "$api/workflows/order/versions/2/executions"
curl -i "$api/executions?workflowId=order&version=2&limit=10"
```

Creation returns 201 and a Location header. A stale edit returns 409. The workflow list shows the latest full definition per ID. History, execution summaries and audit events return arrays of up to 25 records by default. Pass `limit=1` through `limit=100` and follow the `X-Next-Cursor` header using `cursor`. See the [dashboard API contract](docs/dashboard-api.md) for filters, examples and errors.

## Inspect lifecycle events

Use the same execution UUID as above. The audit API is read-only and eventually consistent.

```bash
curl -i "http://localhost:8080/api/v1/executions/$executionId/events"
```

A successful order with no retries produces six events. The lost acknowledgement demo below adds a seventh event, `TASK_RETRY_SCHEDULED`. Poll the execution snapshot for current status. Relay retries can produce duplicates and out-of-order arrivals. See [the event contract and backlog queries](docs/events.md), [Kafka health and group lag](infrastructure/README.md#local-apache-kafka) and [transaction boundaries](docs/architecture.md#transactional-outbox).

## Try a lost payment acknowledgement

Stop the running backend first. With PostgreSQL running, start the packaged JAR from `backend/` with a six-second delay for this demo.

```bash
java -jar target/flowgrid-backend-0.1.0-SNAPSHOT.jar \
  --flowgrid.simulation.fail-first-payment=true \
  --flowgrid.execution.retry.initial-delay-ms=6000 \
  --flowgrid.execution.retry.jitter=0
```

Register the order workflow above if needed and start a fresh execution. The task named `payment` records a synthetic USD 10.00 charge, then simulates a lost acknowledgement. Poll the same Location to observe RETRY_WAIT. Invoice and notification remain pending. You can stop and restart the JAR during the wait. The second attempt reuses the first receipt. The four final claim counts should be 1, 2, 1 and 1.

Inspect the latest order execution in [psql](infrastructure/README.md).

```sql
SELECT a.claim_number, a.business_attempt, a.outcome, a.next_attempt_at, p.receipt_id
FROM task_attempts a
LEFT JOIN simulated_payments p ON p.idempotency_key = a.execution_id::text || ':' || a.task_id
WHERE a.task_id = 'payment' AND a.execution_id = (
    SELECT id FROM workflow_executions WHERE workflow_id = 'order' ORDER BY created_at DESC LIMIT 1
)
ORDER BY a.claim_number;
```

By default only an explicit `RetryableTaskException` triggers another business attempt. The default is three business attempts including the first, with 1 second initial delay, multiplier 2, 30 second cap and up to 20% downward jitter. Lease recoveries have a separate limit. See [retry settings and guarantees](docs/architecture.md#durable-retries). Each new execution has a distinct key. A real provider must independently support idempotency or reconciliation.

## Verify the workflow graph without Maven

On macOS or Linux, run `./backend/scripts/check-workflow-graph.sh` from the repository root. It compiles the domain code and runs eight checks using only Java 21.

## Repository

- `backend/` Spring Boot application and tests
- `frontend/` reserved for the dashboard
- `infrastructure/` local PostgreSQL Compose configuration
- `docs/` requirements, architecture and roadmap
- `AGENTS.md` project context for contributors and coding agents

See [requirements](docs/requirements.md), [architecture](docs/architecture.md) and [roadmap](docs/roadmap.md).
