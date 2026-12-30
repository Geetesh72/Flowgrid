# Product requirements

## Goal

Execute configurable workflows made up of dependent tasks, track their state, recover from failures and give operators a clear execution history.

## Initial use case

Simulated order processing: validate the order, reserve inventory, process a simulated payment, generate an invoice and notify the customer. Invoice and notification can run independently after the payment task succeeds.

## MVP requirements

| ID | Requirement | Acceptance criteria |
|---|---|---|
| FR-01 | Register a workflow definition | Reject duplicate task IDs, unknown dependencies and cycles. Valid definitions receive an ID and version. |
| FR-02 | Start an execution | Each execution has a unique ID and is bound to the requested immutable definition version. |
| FR-03 | Resolve dependencies | A task is eligible only after all its prerequisites succeed. Independent tasks may run concurrently within configured limits. |
| FR-04 | Record execution state | An execution and each task expose status, attempt count, timestamps and failure reason when applicable. |
| FR-05 | Retry transient failures | Retry according to a bounded policy; exhausted attempts fail the task and prevent downstream execution. |
| FR-06 | Recover after process failure | Persist execution progress and recover expired task claims. Repeated delivery must be safe for simulated side effects. |
| FR-07 | Observe execution | Inspect workflow and task states through API and eventual dashboard. |

## Quality requirements

- Correctness: no task may start before all prerequisites have succeeded.
- Reliability: eventual recovery of interrupted eligible work, with bounded retries and clear failure outcomes.
- Security: use simulated services and avoid exposing credentials, arbitrary code execution or sensitive actuator endpoints.
- Performance: establish reproducible load tests before assigning throughput or latency targets.
- Cost: local runnable development without paid infrastructure.

## Deferred features

Multi-tenancy, arbitrary task plugins, a visual editor, compensation workflows, hosted deployment and advanced rule evaluation require separate design decisions.
