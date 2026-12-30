# FlowGrid architecture

FlowGrid is a Spring Boot modular monolith. One process serves the definition and execution APIs, exposes Actuator health and runs a bounded set of workers. Multiple instances can share one PostgreSQL 16 database. Spring JDBC exposes the locking predicates directly and Flyway owns [schema changes](../backend/src/main/resources/db/migration/).

## Workflow and task data model

```mermaid
erDiagram
    workflows ||--|{ workflow_versions : has
    workflow_versions ||--o{ workflow_executions : binds
    workflow_executions ||--|{ task_executions : contains
    task_executions ||--o{ task_dependencies : requires
    task_executions ||--o{ task_dependencies : prerequisite
    task_executions ||--o{ task_attempts : records
    task_attempts {
        uuid claim_token PK
        uuid execution_id FK
        text task_id FK
        int claim_number
        int business_attempt
        int claim_in_attempt
        text worker_id
        timestamptz claimed_at
        timestamptz finished_at
        text outcome
        text failure_reason
        timestamptz next_attempt_at
    }
    simulated_payments {
        text idempotency_key PK
        text request_fingerprint
        uuid receipt_id UK
        bigint amount_cents
        timestamptz created_at
    }
    workflows {
        text id PK
    }
    workflow_versions {
        text workflow_id PK,FK
        int version PK
        text name
        jsonb tasks
        timestamptz created_at
    }
    workflow_executions {
        uuid id PK
        text workflow_id FK
        int version FK
        int retry_limit
        bigint initial_delay_ms
        float multiplier
        bigint max_delay_ms
        float jitter
        text status
        timestamptz created_at
        timestamptz started_at
        timestamptz finished_at
        text failure_reason
    }
    task_executions {
        uuid execution_id PK,FK
        text task_id PK
        int position
        text status
        int business_attempt
        int claim_in_attempt
        timestamptz next_attempt_at
        int attempt_count
        text worker_id
        uuid claim_token UK
        timestamptz lease_until
        timestamptz started_at
        timestamptz finished_at
        text failure_reason
    }
    task_dependencies {
        uuid execution_id PK,FK
        text task_id PK,FK
        text prerequisite_id PK,FK
        int position
    }
```

The version foreign key is the pair (workflow_id, version). Both dependency endpoints reference (execution_id, task_id), preventing cross-run edges. JSONB preserves the ordered task and dependency arrays for a definition. Each execution materializes its own tasks and edges from that version. This costs O(V + E) storage per run and allows indexed relational dependency checks without reparsing JSON on every poll. The immutable definition trigger rejects updates and deletes. Registration creates version 1. A separate append operation creates each later version.

## Immutable versions and dashboard queries

A version edit supplies the complete proposed content and a required expectedBaseVersion. The domain validates immutable content using the existing WorkflowGraph before locking. The repository opens a short READ COMMITTED transaction and locks the workflow identity with `SELECT id FROM workflows WHERE id=? FOR UPDATE`. It then reads the highest stored version in a separate statement. This obtains a fresh statement snapshot after any competing writer commits. An unknown identity returns 404. A mismatched base returns 409. The server allocates current + 1, inserts a new version and commits. Writers for different identities do not need a shared application lock. The composite primary key and immutable version trigger remain the final storage constraints.

No active or completed run is migrated. Existing execution creation reads the exact version and copies its tasks and edges atomically. Summary queries join by both workflow ID and version, preserving historical names. Kafka consumers continue to record audit history without changing execution state.

The legacy workflow list uses PostgreSQL DISTINCT ON to return the latest full graph per ID. It remains unbounded for compatibility. The [dashboard contract](dashboard-api.md) uses separate summary projections and exclusive keyset cursors. Each query fetches one extra record to determine whether to emit X-Next-Cursor. There is no COUNT query or deep page offset.

- Version history uses the existing composite key in descending version order. Contiguous append-only numbering lets the repository validate the cursor against the latest version.
- Execution pages resolve the cursor UUID to its immutable creation time. The query compares (created_at, id) in descending order. Optional workflow ID and version constrain the anchor. Status is deliberately excluded from anchor validation because it can change between requests.
- Audit pages use the V3 index on (execution_id, occurred_at, event_id) in ascending order. The cursor must belong to that execution. Delivery can lag or insert earlier events. Reload from the beginning to reconcile late arrivals.

[Flyway V4](../backend/src/main/resources/db/migration/V4__execution_dashboard_indexes.sql) adds indexes for global recency, workflow recency, workflow plus version, and status recency. The scheduler's partial active index cannot cover completed runs. Extra indexes cost disk space and write maintenance, particularly on status changes. A version-only filter can scan the recency index and filter rows. There is no dedicated index for every possible filter combination. Pages use live reads, without a cross-request snapshot.

## Transaction boundaries

All instances use PostgreSQL READ COMMITTED. The transaction boundary is the Spring repository call. Handler work and worker sleeps occur outside transactions.

| Operation | Consistency and locks |
|---|---|
| Register | Validate the DAG using Kahn's algorithm. In one transaction insert the ID with `ON CONFLICT DO NOTHING` then insert version 1. Zero inserted IDs maps to 409. Timestamps use microsecond precision for identical POST and GET results. |
| Admit | Take transaction advisory lock (476321, 1). A subsequent statement counts QUEUED and RUNNING runs. At capacity return 503. Otherwise insert the run, tasks and edges atomically using `jsonb_array_elements` with ordinality. This serializes starts, including large graphs, across cooperating instances. |
| Claim | Lock one eligible execution then one eligible task, rechecking readiness after the parent lock. Set ownership and lease, increment attempt count and start the workflow on first claim. Commit before returning the claim. |
| Renew | One conditional update locks only the task. A heartbeat never requests the parent lock. |
| Complete | Lock the parent, conditionally finish the owned task, propagate failure if needed, then check finality in the same transaction. |
| Read | One ordered join gives the workflow and tasks one PostgreSQL MVCC snapshot. No application lock or multi-query read skew. |

## Claims and recovery

A worker polls for an active execution with a runnable task, preferring older runs. Both selection steps use `FOR UPDATE SKIP LOCKED`. Mutations that affect readiness or terminal status always lock the execution before the task. This serializes short decisions per run while allowing independent handlers to run concurrently. A second statement after the parent lock observes committed changes and checks for concurrent lease renewal. A locked parent does not block another run.

The core eligibility predicate in [JdbcExecutionRepository](../backend/src/main/java/com/flowgrid/execution/JdbcExecutionRepository.java) is equivalent to the following SQL.

```sql
SELECT t.task_id
FROM task_executions t
WHERE t.execution_id = :execution_id
  AND (
    (t.status = 'RUNNING' AND t.lease_until <= statement_timestamp())
    OR ((t.status = 'PENDING' OR
         (t.status = 'RETRY_WAIT' AND t.next_attempt_at <= statement_timestamp()))
        AND NOT EXISTS (
      SELECT 1 FROM task_dependencies d
      JOIN task_executions p
        ON p.execution_id = d.execution_id AND p.task_id = d.prerequisite_id
      WHERE d.execution_id = t.execution_id AND d.task_id = t.task_id
        AND p.status <> 'SUCCEEDED'
    ))
  )
ORDER BY t.lease_until NULLS LAST, t.position
LIMIT 1 FOR UPDATE SKIP LOCKED;
```

A root has no unmet dependencies. A join waits for every prerequisite. Dependency depth never imposes a layer barrier. Workers acquire claims only when free. A worker has a UUID identity for its loop and generates a fresh UUID token on each claim. The first start time remains stable. The attempt count counts committed claims even if a process exits before invoking a handler.

Renewal and completion require the matching execution, task, RUNNING state, worker, token and `lease_until > clock_timestamp()`. PostgreSQL supplies the time for comparisons and new deadlines. The independent heartbeat scheduler renews every third of a lease. A zero-row update cannot revive expired ownership. If the process stops or loses connectivity, another worker can reclaim the expired task. Once the claim budget is exhausted, the next poll fails the task instead of invoking it again. Lease expiry never advances the business attempt number.

Failure uses a recursive CTE with UNION to deduplicate shared descendants. Only PENDING descendants become SKIPPED. The first failed task identifies the workflow failure while independent work finishes. Under the parent lock, the final update requires no PENDING, RUNNING or RETRY_WAIT task. Concurrent finishers cannot both miss the last completion or publish a terminal workflow with unfinished tasks.

## Durable retries

[Flyway V2](../backend/src/main/resources/db/migration/V2__durable_retries_and_simulated_payments.sql) adds the policy snapshot, task counters, deadline, partial due-retry index, attempt history and provider ledger. Stop V1 workers before upgrading. They do not recognize RETRY_WAIT. Existing executions retain one business attempt. V2 seeds the active V1 claim with the original task start time, the only timestamp available. Completed historical claims cannot be reconstructed.

The settings below live under `flowgrid.execution.retry`. The application validates them at startup and copies them into each new execution. Changing the defaults affects future runs. Policy is shared by all tasks in a run.

| Key | Default | Accepted values |
|---|---:|---|
| max-attempts | 3 | 1–1000 including the initial attempt. Set 1 to disable business retries. |
| initial-delay-ms | 1000 | Positive integer up to max-delay-ms |
| multiplier | 2 | Finite number at least 1 |
| max-delay-ms | 30000 | Integer from initial-delay-ms through 86400000 |
| jitter | 0.2 | Fraction from 0 to 1. Zero disables jitter. |

For failed business attempt n, compute `base = min(maxDelay, initialDelay × multiplier^(n−1))`. Sample u uniformly in [0,1) and persist a deadline using PostgreSQL clock time plus `max(1, round(base × (1 − jitter × u)))` milliseconds. Downward jitter preserves the cap. With defaults the first two delays are 800–1000 ms and 1600–2000 ms. Restarts never resample a scheduled deadline.

```mermaid
stateDiagram-v2
    PENDING --> RUNNING : first claim
    PENDING --> SKIPPED : failed ancestor
    RUNNING --> RUNNING : expired lease recovered
    RUNNING --> RETRY_WAIT : transient failure with budget
    RETRY_WAIT --> RUNNING : deadline reached and claimed
    RUNNING --> SUCCEEDED : completed
    RUNNING --> FAILED : permanent error or exhausted budget
```

Only a handler throwing `RetryableTaskException` schedules a business retry. Other handler exceptions are permanent. A forced shutdown interrupt leaves the claim for lease recovery. Failures communicating with the scheduler database are handled by the existing polling and lease protocol.

The retry transaction locks the execution, validates worker, token, business attempt, RUNNING state and live lease, then clears ownership and writes the deadline and history together. A rejected stale update changes neither history nor task state. The worker is free to claim other work immediately. No retry timer, sleeping handler or open transaction is needed during backoff. Terminal completion and recursive skipping use the same parent lock. A waiting task keeps the run active and its dependents pending.

Each committed claim creates a task_attempts row. Its outcome becomes SUCCEEDED, RETRY_SCHEDULED, RETRIES_EXHAUSTED, PERMANENT_FAILURE, LEASE_EXPIRED or RECOVERY_EXHAUSTED. A recovered claim keeps the business attempt number and increments claim_in_attempt. A due retry increments the business attempt and resets claim_in_attempt to 1. With both limits at 3, at most nine claims are possible. Reaching the lease limit fails the task immediately even if business attempts remain. Keep the lease limit consistent across workers.

## Simulated payment idempotency

The handler receives a TaskContext. Its key is the execution UUID, a colon and the exact task ID. The fixed UUID prefix makes this unambiguous. Business attempts, worker identities and claim tokens never enter the key. The default handler uses the provider only for the exact task ID `payment`. It simulates 1000 USD cents. The opt-in switch `flowgrid.simulation.fail-first-payment=true` raises a transient error after the first business attempt commits the payment.

The provider owns an independent table and a REQUIRES_NEW transaction. Its canonical fingerprint is `charge:v1:USD:<amountCents>`, covering the operation, format version, currency and only variable input. PostgreSQL arbitrates concurrent inserts through the key primary key and ON CONFLICT DO NOTHING. A fresh READ COMMITTED statement loads the winner. Matching requests return its UUID receipt. Different input raises a permanent mismatch. No scheduler transaction spans provider work.

If a process stops between provider commit and engine completion, a replacement worker reuses the key. One retained ledger row represents one simulated charge. New execution POSTs create new keys. Real external services need durable provider idempotency or reconciliation. A local database token cannot prevent duplicate external effects.

## Resource limits

Set the following keys under `flowgrid.execution` in [application.yml](../backend/src/main/resources/application.yml). Keep admission and recovery limits consistent across instances.

| Key | Default | Scope |
|---|---:|---|
| workers | 4 | Handler loops per JVM. At most one scheduled heartbeat per active local claim. |
| max-active | 32 | Queued and running workflows across one database. Existing work still runs when admission is full. |
| poll-ms | 100 | Delay after no claim or database error. More frequent polls cost more idle queries. |
| lease-ms | 15000 | Lease duration. Allow headroom for database latency, connection pool contention and JVM pauses. |
| max-attempts | 3 | Initial claim plus up to two lease recoveries per business attempt. |

Shutdown closes local admission and permits up to five seconds of draining. Workers exit on an empty poll during shutdown. After the grace period workers are interrupted and renewal stops. Unfinished claims expire and become recoverable. Handlers must cooperate with interruption. There is no handler timeout. A hung handler with a functioning heartbeat can keep renewing.

## SQL and index trade-offs

- The active execution partial index supports the capacity count and oldest-first scan. A very wide older workflow can delay younger ones. Polling and lock skipping provide no strict fairness.
- The task primary key supports prerequisite lookup. Position uniqueness preserves snapshot order. Partial indexes for pending tasks and running lease deadlines reduce searches over terminal history at the cost of writes during transitions and renewal.
- The dependency primary key supports readiness checks. The reverse index supports transitive skips. The anti-join may revisit many blocked tasks on large DAGs. Parent locking and recursive updates can limit throughput for very wide runs.
- The due-retry index covers only waiting tasks. History adds one row per claim. No automatic retention or execution size limit exists. Keep ledger records for as long as a key could be replayed.

## Delivery guarantees and evolution

Lease recovery provides **at-least-once delivery semantics with a bounded recovery budget**. A worker can produce an effect and crash before committing success. A paused worker may also continue after another worker takes over. Tokens protect database updates only. External effects can occur more than once and require separate idempotency support. Repeated start requests create separate runs.

Milestones 0–2 established the single deployable process, health-only Actuator exposure, transport-independent DAG validation and the original in-memory scheduler. PostgreSQL now replaces both production memory stores. The outbox and Kafka audit path arrived in Milestone 4B. Dashboard and authentication remain deferred.

## Transactional outbox

[Flyway V3](../backend/src/main/resources/db/migration/V3__outbox_and_audit.sql) adds transition triggers, the outbox, an audit inbox and a rejection log. Kafka is a delivery boundary for observation. It has no authority to dispatch tasks, grant leases or finalize workflows.

```mermaid
flowchart LR
    W[Execution workers] --> T[PostgreSQL state transaction]
    T --> S[Execution and task state]
    T --> O[Outbox events]
    O -->|Claim and commit| R[Relay]
    R -->|Execution UUID key| K[Kafka]
    K -->|Broker acknowledgement| R
    R -->|Conditional publication mark| O
    K --> C[Audit group]
    C -->|Commit before offset| A[PostgreSQL audit history]
    A --> G[Events GET]
```

### State transaction

PostgreSQL AFTER UPDATE triggers compare old and new status and insert a v1 JSONB envelope inside the same transaction. This covers normal completion, scheduled retries, lease exhaustion and recursive descendant skips. Fenced writes matching zero rows cannot fire a row trigger. Same-state writes and task claims generate no duplicate lifecycle events. A rollback removes the transition and its events together. An outbox insert error aborts that transaction. This deliberately couples event capture to the schema and requires reviewing the trigger when statuses change.

### Relay transactions

1. One atomic CTE selects a due PENDING or FAILED row, or an expired CLAIMED row, using FOR UPDATE SKIP LOCKED. It increments the publication attempt count, assigns a random ownership token and sets a 30-second database-time lease. Partial indexes target due work and expired claims. A separate index supports per-execution inspection.
2. After commit the scheduled relay sends the retained envelope to Kafka and waits for acknowledgement outside PostgreSQL. The relay handles up to 32 sequential sends per poll and waits 200 ms by default between polls. The worker pool is separate. Metadata blocking is limited to 3 seconds, producer delivery to 8 seconds and the future wait to 10 seconds.
3. A second short write marks PUBLISHED only on acknowledgement with a matching unexpired token. Failure records FAILED, an error class and the next database deadline using exponential backoff capped at 60 seconds. An interrupted send or lost update leaves an expiring claim. Attempts have no terminal cutoff. Prolonged outages increase database storage and can delay backlog draining.
4. The producer explicitly enables idempotence, acks=all and at most five in-flight requests per connection. Producer idempotence handles client protocol retries within its supported session. A crash between acknowledgement and marking PUBLISHED can cause a fresh send of the same UUID. This is an **at-least-once** handoff under recovery and availability assumptions. A single broker has no replica redundancy.

### Consumer transaction

The dedicated audit group validates each v1 JSON envelope against the corresponding outbox UUID and key in the same PostgreSQL database. It accepts a matching committed envelope even before publication is marked. A single audit insert uses ON CONFLICT DO NOTHING on event_id. Spring Kafka RECORD acknowledgement with auto-commit disabled advances the offset after the listener's database call commits. Replay after a lost offset commit is harmless to this audit insert. A rejection is committed separately for invalid records. Infrastructure exceptions are retried with a one-second pause. A persistent database failure can stall the listener.

The audit table is append-only by application convention. Its index on (execution_id, occurred_at, event_id) supports deterministic display. Multiple relays can send events out of causal order even when they use the same execution key. Never infer task state from arrival order. Audit history is eventually consistent. No cross-system exactly-once or strict per-execution ordering guarantee is provided.

See [event examples, rejection handling and backlog checks](events.md). The relay and consumer assume retained outbox rows, adequate disk space and a broker retention window longer than consumer lag. No pruning or automated replay beyond retention is implemented.
