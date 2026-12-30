# Execution API

First [register the order workflow](../README.md#register-a-workflow). Its definition still uses the field `id`. The execution response uses `workflowId` to distinguish that ID from the run UUID.

## List executions

GET `/api/v1/executions` returns [paginated execution summaries](dashboard-api.md#execution-summaries). Optional filters include `workflowId`, `version` and `status`. Each summary joins the exact immutable definition used at startup. Creating another workflow version never migrates a run.

## Start

```bash
curl -i -X POST http://localhost:8080/api/v1/workflows/order/versions/1/executions
```

POST `/api/v1/workflows/{id}/versions/{version}/executions` takes no body. Each accepted request creates a new execution bound to that immutable definition version. Acceptance does not imply completion.

```http
HTTP/1.1 202 Accepted
Location: /api/v1/executions/88c77970-fb40-4613-921e-2f3453d210ae
Content-Type: application/json

{"executionId":"88c77970-fb40-4613-921e-2f3453d210ae"}
```

## Read a snapshot

GET `/api/v1/executions/{executionId}` returns 200 with a point-in-time snapshot. Use the UUID from your own POST. The example below shows a completed run.

```bash
curl -i http://localhost:8080/api/v1/executions/88c77970-fb40-4613-921e-2f3453d210ae
```

```json
{
  "executionId": "88c77970-fb40-4613-921e-2f3453d210ae",
  "workflowId": "order",
  "version": 1,
  "status": "SUCCEEDED",
  "createdAt": "2026-12-30T10:44:19.801772Z",
  "startedAt": "2026-12-30T10:44:19.802029Z",
  "finishedAt": "2026-12-30T10:44:20.112648Z",
  "failureReason": null,
  "tasks": [
    {"id":"validate","status":"SUCCEEDED","attemptCount":1,"businessAttempt":1,"nextAttemptAt":null,"startedAt":"2026-12-30T10:44:19.802029Z","finishedAt":"2026-12-30T10:44:19.906938Z","failureReason":null},
    {"id":"payment","status":"SUCCEEDED","attemptCount":1,"businessAttempt":1,"nextAttemptAt":null,"startedAt":"2026-12-30T10:44:19.906981Z","finishedAt":"2026-12-30T10:44:20.007607Z","failureReason":null},
    {"id":"invoice","status":"SUCCEEDED","attemptCount":1,"businessAttempt":1,"nextAttemptAt":null,"startedAt":"2026-12-30T10:44:20.007628Z","finishedAt":"2026-12-30T10:44:20.112648Z","failureReason":null},
    {"id":"notification","status":"SUCCEEDED","attemptCount":1,"businessAttempt":1,"nextAttemptAt":null,"startedAt":"2026-12-30T10:44:20.007643Z","finishedAt":"2026-12-30T10:44:20.108796Z","failureReason":null}
  ]
}
```

Tasks appear in definition order. Timestamps use UTC. Unset times and reasons are null.

- A workflow moves from QUEUED to RUNNING on its first claim. Once every task is terminal it becomes SUCCEEDED if all succeeded, otherwise FAILED. The first failed task ID appears in the workflow failure reason even while independent work continues.
- A task starts PENDING. A claim moves it to RUNNING. Outcomes are SUCCEEDED, FAILED or RETRY_WAIT. A failed ancestor instead moves a pending task directly to SKIPPED with a reason and finish time. The first claim sets the start time. Each claim increments attemptCount, including recovery of an expired lease. Unclaimed tasks have count 0. Lease recovery keeps the same business attempt.
- The default handler simulates 100 ms of local work. The request cannot supply code or choose a handler. Failure reasons omit raw exception details.

## Scheduled retries

Existing request bodies and status codes are unchanged. Each task in a GET snapshot includes two additional fields, `businessAttempt` and `nextAttemptAt`. Clients should accept the new nonterminal status RETRY_WAIT. For example, a payment waiting after a transient failure looks like this.

```json
{
  "id": "payment",
  "status": "RETRY_WAIT",
  "attemptCount": 1,
  "businessAttempt": 1,
  "nextAttemptAt": "2026-12-30T11:17:15.069871Z",
  "startedAt": "2026-12-30T11:17:08.957357Z",
  "finishedAt": null,
  "failureReason": "Transient handler failure"
}
```

- `attemptCount` is the lifetime claim count. `businessAttempt` starts at 0, becomes 1 on first claim, and advances only when a scheduled retry is claimed. Both remain 0 for skipped tasks.
- `nextAttemptAt` is the earliest database time for another attempt. It is null outside RETRY_WAIT. Worker availability and polling may delay the actual start. The first start timestamp is retained. A new claim clears the previous transient failure from the snapshot. History remains in PostgreSQL.
- The workflow stays RUNNING and keeps its admission slot while a retry waits. Independent work can proceed. A permanent error or exhausted limit fails the task and skips downstream tasks. A transient failure with budget left leaves them pending.
- Only `RetryableTaskException` requests a business retry. The [policy](architecture.md#durable-retries) is captured at execution creation. Start POSTs are independent. Poll the original Location to follow a retry.
- A task named `payment` uses a local synthetic provider. The idempotency key and receipt are internal. There is no payment API or attempt history endpoint.

## Errors

Errors follow the [ProblemDetail contract](workflow-api.md#errors). Invalid path values return 400. An unknown workflow, version or execution returns 404. An exhausted or closing scheduler rejects a start with 503 and creates no run. A task failure remains visible through a successful GET.

PostgreSQL retains this UUID and its state across restarts. Poll the original Location after restarting. A task may run again after lease expiry, even if a previous handler produced an effect. See [resource limits](architecture.md#resource-limits) for configuration and shutdown behavior.

## Read audit history

`GET /api/v1/executions/{executionId}/events` returns the [v1 lifecycle envelopes](events.md) recorded so far, ordered by occurrence time and event UUID. Use [limit and cursor](dashboard-api.md#pagination) to follow the bounded pages. This endpoint can lag or temporarily return an empty array while a workflow is already complete. Use the existing execution GET for authoritative task state. Unknown execution IDs return 404 and invalid UUIDs return 400.
