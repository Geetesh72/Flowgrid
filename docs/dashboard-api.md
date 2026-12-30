# Dashboard query contract

The examples use the local `order` workflow. All reads return JSON. Use [workflow registration](workflow-api.md) to create version 1. Use the exact version returned by the server when starting an execution.

## Create a version

`POST /api/v1/workflows/{id}/versions` appends a complete replacement name and task graph to an existing workflow. It does not modify the base. Send a JSON integer `expectedBaseVersion` matching the latest version you edited. Omit `id`, `version` and `createdAt`. All three request fields below are required. Task validation is identical to registration.

```json
{
  "expectedBaseVersion": 1,
  "name": "Order review",
  "tasks": [
    {"id":"validate","dependsOn":[]},
    {"id":"review","dependsOn":["validate"]}
  ]
}
```

HTTP 201 includes `Location: /api/v1/workflows/order/versions/2` and the same full representation returned by GET on that path.

```json
{
  "id": "order",
  "name": "Order review",
  "version": 2,
  "tasks": [
    {"id":"validate","dependsOn":[]},
    {"id":"review","dependsOn":["validate"]}
  ],
  "createdAt": "2026-12-30T11:42:38.601065Z"
}
```

GET `/api/v1/workflows` remains an unpaginated array of full definitions with exactly one latest version per ID, sorted by case-sensitive ID ascending. GET `/api/v1/workflows/order/versions/1` still returns the original graph. Earlier versions remain executable.

## Pagination

All three collection endpoints below return JSON arrays. Read `X-Next-Cursor` from the HTTP response headers. If present, pass that value as the next request's `cursor`, preserving filters. Its absence means the current page is the last. Omit the cursor on the first request. The boundary row is excluded. There is no total count.

| GET path | Order | Cursor |
|---|---|---|
| `/api/v1/workflows/{id}/versions` | Version descending | Positive version number in this workflow |
| `/api/v1/executions` | Creation time descending, UUID descending | Execution UUID matching workflow and version filters |
| `/api/v1/executions/{executionId}/events` | Occurrence time ascending, event UUID ascending | Recorded event UUID belonging to this execution |

Each accepts `limit` from 1 to 100, default 25. Supply each parameter once. Use positive decimal integers without leading zeros and canonical hyphenated UUIDs. Unknown, repeated or empty parameters return 400. Cursors are positions, not credentials. Changing any filter should restart pagination. An execution anchor remains valid when the run changes status.

Pages are live reads. Start again at page one to see new versions, newly created runs, status changes or late events sorting before your cursor. Deduplicate appended results by version within a workflow, executionId or eventId as appropriate. For a same-origin browser client, read the continuation using `response.headers.get("X-Next-Cursor")`. Cross-origin hosting and CORS configuration are outside this milestone.

## Version history

`GET /api/v1/workflows/order/versions?limit=1` returns 200 with `X-Next-Cursor: 2` when versions 1 and 2 exist.

```json
[
  {"id":"order","name":"Order review","version":2,"createdAt":"2026-12-30T11:42:38.601065Z","taskCount":2}
]
```

`GET /api/v1/workflows/order/versions?limit=1&cursor=2` returns version 1 with no continuation header. Fetch a full definition by its version to load the tasks.

## Execution summaries

`GET /api/v1/executions?workflowId=order&status=SUCCEEDED&limit=1` returns the newest matching execution. Optional filters combine with AND. `workflowId` matches the exact case-sensitive ID, `version` matches a positive 32-bit version number, and `status` accepts QUEUED, RUNNING, SUCCEEDED or FAILED. Each filter can be used alone. RETRY_WAIT is a task state. A valid filter with no matches returns 200 and `[]`.

```json
[
  {
    "executionId":"f34769df-2740-40e9-8151-4c9262a44d3d",
    "workflowId":"order",
    "version":2,
    "workflowName":"Order review",
    "status":"SUCCEEDED",
    "createdAt":"2026-12-30T11:42:38.711806Z",
    "startedAt":"2026-12-30T11:42:38.765356Z",
    "finishedAt":"2026-12-30T11:42:39.006118Z",
    "failureReason":null
  }
]
```

The name belongs to the pinned version. Times are UTC. Start and finish times are null until set. Failure reason can be populated while independent work finishes. Use [execution detail](execution-api.md) for tasks and attempts. PostgreSQL determines the displayed status.

## Audit history

`GET /api/v1/executions/{executionId}/events?limit=10` returns the existing [v1 envelopes](events.md) in an array with the pagination headers above. An empty or incomplete result is possible until Kafka delivery catches up. Events may arrive out of order. Never derive the execution status from the last event.

## Errors

| Status | Cause | Client action |
|---|---|---|
| 400 | Invalid DAG, body, ID, filter, limit or cursor | Correct the input or restart pagination |
| 404 | Unknown workflow for append/history, missing definition version or unknown execution for audit | Refresh available resources |
| 409 | Stale base, including another writer winning a race | Preserve edits, fetch the latest version and reconcile before resubmission |

Errors use `application/problem+json`. For competing edits, do not silently replace the base number and replay the old graph. A stale request from the demonstration returned the following response.

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Workflow version conflict. Reload the latest definition before editing.",
  "instance": "/api/v1/workflows/order/versions"
}
```
