# Workflow definition API

The [registration example](../README.md#register-a-workflow) runs against the local Spring Boot server. A new PostgreSQL database starts empty. Registrations survive application restarts and are shared across instances.

| Method and path | Success | Client errors |
|---|---|---|
| POST `/api/v1/workflows` | 201 with the definition and a relative Location pointing to its version | 400 invalid input, 409 ID already registered |
| GET `/api/v1/workflows/{id}/versions/{version}` | 200 with the definition | 400 invalid ID or version, 404 unknown ID or absent version |
| GET `/api/v1/workflows` | 200 with the latest full definition per workflow sorted by ascending case-sensitive ID, initially `[]` | |
| POST `/api/v1/workflows/{id}/versions` | 201 with immutable new definition and Location | 400 invalid graph or base, 404 unknown ID, 409 stale base |
| GET `/api/v1/workflows/{id}/versions` | 200 with a page of newest-first summaries | 400 invalid pagination, 404 unknown ID |

## Initial registration request and response

Send `application/json`. The POST body contains only `id`, `name` and `tasks`. All fields are required. Unknown fields, repeated JSON keys, nulls and incorrect types are invalid.

- Choose a case-sensitive workflow ID matching `[A-Za-z0-9_-][A-Za-z0-9._-]*` so it fits in one URL segment.
- Supply a nonblank string name and at least one task.
- Each task has a unique nonblank string `id` and a required `dependsOn` array of distinct task IDs. Use `[]` for roots. References can point forward. Missing references, self-dependencies and cycles are invalid.

The server adds version 1 and a UTC creation timestamp. Treat the timestamp below as illustrative. GET preserves task order and returns the same definition.

```json
{
  "id": "order",
  "name": "Order",
  "version": 1,
  "tasks": [
    {"id": "validate", "dependsOn": []},
    {"id": "payment", "dependsOn": ["validate"]},
    {"id": "invoice", "dependsOn": ["payment"]},
    {"id": "notification", "dependsOn": ["payment"]}
  ],
  "createdAt": "2026-12-30T10:45:00Z"
}
```

Lookup versions must be positive 32-bit integers. Initial registration creates version 1. Later versions use the [append and history contract](dashboard-api.md). Concurrent valid submissions for the same new ID yield one 201 and a 409 for each other request. A list read uses one database statement snapshot.

The validator computes dependency depth internally. These layers impose no scheduling barriers and are omitted from responses.

## Errors

For example, submitting the same valid definition again returns HTTP 409 with `application/problem+json`.

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Workflow ID already registered.",
  "instance": "/api/v1/workflows"
}
```

HTTP 400 and 404 use the same fields. Use the status for program logic. The detail is intended for people.

## Retry configuration

Milestone 4A keeps this request schema unchanged. Retry settings come from [application configuration](architecture.md#durable-retries) and are captured when an execution starts. Do not add retry or provider fields to definition JSON. The default local handler recognizes the exact task ID `payment` for a synthetic effect only.
