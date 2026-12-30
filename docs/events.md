# Lifecycle events and audit API

## Read an execution's history

`GET /api/v1/executions/{executionId}/events` returns HTTP 200 and an array of the versioned envelopes recorded by the audit consumer. The existing array response is now bounded to 25 records by default, with a maximum limit of 100. If present, pass the X-Next-Cursor response header as the next cursor. See [pagination](dashboard-api.md#pagination). Results are ordered by PostgreSQL `occurred_at`, then `event_id` for ties. A known execution can have an empty array or partial history. An invalid UUID returns 400 and an unknown execution returns 404 using the existing ProblemDetail convention.

```bash
curl -i "http://localhost:8080/api/v1/executions/$executionId/events"
```

**Audit is eventually consistent.** Use [the execution snapshot](execution-api.md) for current state. A terminal event can arrive before its task events. Multiple relays, delayed retries and process recovery can reorder messages. Even a key shared by all events of a run only selects a partition. Neither broker arrival order nor the display sort is a causal sequence. Consumers must tolerate gaps, duplicates and late arrivals.

## Kafka contract v1

Topic `flowgrid.lifecycle.v1` carries a UTF-8 string key containing the execution UUID and a UTF-8 JSON value. The example below is one element from the local retry demonstration.

```json
{
  "eventId": "9b22a9e1-3c2d-44cd-9f4f-0cef2a7783b9",
  "schemaVersion": 1,
  "executionId": "ff5f4791-3233-4c5c-8e54-16f03b4066b4",
  "taskId": "payment",
  "eventType": "TASK_RETRY_SCHEDULED",
  "occurredAt": "2026-12-30T11:28:09.994816+00:00",
  "data": {
    "status": "RETRY_WAIT",
    "attemptCount": 1,
    "businessAttempt": 1,
    "nextAttemptAt": "2026-12-30T11:28:10.994549+00:00",
    "failureReason": "Transient handler failure"
  }
}
```

The event UUID is stable across publication attempts. The database timestamps each transition in UTC. All data objects carry the resulting status and a nullable failureReason. Workflow events have a null taskId and include workflowId and definition version. Task events include the task ID, total claim count, business attempt number and nullable retry deadline. No ownership tokens, handler credentials or payment inputs are sent.

| Event | Trigger |
|---|---|
| WORKFLOW_STARTED | First task claim moves the run from QUEUED to RUNNING |
| TASK_SUCCEEDED | A task completes successfully |
| TASK_RETRY_SCHEDULED | A transient failure enters RETRY_WAIT |
| TASK_FAILED | Permanent failure, business exhaustion or exhausted lease recovery |
| TASK_SKIPPED | A failed prerequisite makes a descendant unreachable |
| WORKFLOW_SUCCEEDED | All tasks have completed successfully |
| WORKFLOW_FAILED | Every task is terminal and at least one failed |

There is no event for registration, admission, individual task claims, renewals or stale updates. V3 emits future transitions only. Existing executions have no backfilled history.

## Operations

Use [the local setup](../infrastructure/README.md) to inspect Kafka group lag and connect to psql. The first query separates publication backlog from audit lag. The next two identify failed or expired work and rejected Kafka input.

```sql
SELECT o.status, count(*) AS events, min(o.occurred_at) AS oldest,
       count(*) FILTER (WHERE a.event_id IS NULL) AS missing_audit
FROM outbox_events o LEFT JOIN audit_events a USING (event_id)
GROUP BY o.status ORDER BY o.status;

SELECT event_id, execution_id, attempts, last_error, next_attempt_at, lease_until
FROM outbox_events
WHERE status='FAILED' OR (status='CLAIMED' AND lease_until <= clock_timestamp())
ORDER BY occurred_at, event_id;

SELECT * FROM audit_rejections ORDER BY recorded_at DESC LIMIT 20;
```

- The relay retries FAILED rows indefinitely after delays of 1, 2, 4, 8, 16, 32 and then 60 seconds. It logs failures with the event ID. Inspect recurring errors and restore connectivity or fix the producer or topic configuration. Overdue claims can be reclaimed after 30 seconds.
- A PUBLISHED row means the broker acknowledged a send. The audit consumer may still be catching up. Conversely, an audit row can exist before the producer records publication. Compare the two tables by event UUID.
- The dedicated `flowgrid-audit-v1` group uses earliest for a missing offset and commits after the database transaction. The listener parses a bounded byte array as a JSON tree without selecting Java types from headers. It validates the key and complete v1 envelope against the retained outbox row. Malformed, oversized (over 1 MiB), unknown or mismatched records are quarantined by topic, partition and offset with a reason. Raw input is not retained. A database failure retries the record and can delay subsequent consumption.
- Keep the outbox available to this consumer, including published rows. There is no automated pruning or replay after Kafka retention expires. Monitor database disk space and audit lag. A lost broker volume or expired topic records may require a controlled replay from the retained envelopes with their original IDs.
- `flowgrid.events.enabled=false` disables Kafka relay and consumption on that instance. PostgreSQL continues collecting events. `spring.kafka.bootstrap-servers`, `spring.kafka.consumer.group-id` and `flowgrid.events.topic` configure connectivity and routing. Keep the database, topic and audit group paired across instances.
