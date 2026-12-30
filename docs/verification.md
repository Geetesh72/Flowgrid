# Build verification

Verified on macOS with OpenJDK 21.0.9 on 2026-12-30. The project uses Maven Wrapper 3.3.4 to run Maven 3.9.11.

## Milestone 0 verification

From the directory containing this project's README, run

```sh
./backend/scripts/check-workflow-graph.sh
cd backend
./mvnw clean verify
```

The standalone script passed all eight graph checks. Maven ran the same eight checks plus two HTTP integration tests. All 10 passed with zero failures, errors or skips. The build produced `backend/target/flowgrid-backend-0.1.0-SNAPSHOT.jar`.

To repeat the packaged application check from the backend directory, run

```sh
java -jar target/flowgrid-backend-0.1.0-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=0
```

Use the port reported by Tomcat for both requests. The packaged application returned HTTP 200 with `{"status":"UP"}` for `GET /actuator/health` and HTTP 404 for `GET /actuator/env`. Stop the server with Ctrl+C.

No database, broker or external service was needed. Workflow registration, execution, persistence and the dashboard remain future work.

## Milestone 1 verification

On 2026-12-30 the unchanged foundation passed all 10 tests. After implementation, both `./mvnw clean test` and `./mvnw verify` passed the same 29 tests with zero failures, errors or skips. These include 17 workflow HTTP cases, two service tests, eight graph checks and two health checks. The standalone graph script also passed.

An eight-client registration test verified one creation, seven conflicts and retrieval of the winning definition. A separate packaged JAR check verified the empty list, README registration payload, Location header, version lookup, populated list, duplicate problem response and health endpoint. The server was stopped afterward.

## Milestone 2 verification

On 2026-12-30, `./mvnw clean verify` in `backend/` passed 39 tests with zero failures, errors or skips and packaged the executable JAR. The 29 existing tests passed alongside eight execution service tests and two execution HTTP tests. The standalone graph script passed all eight checks.

The tests cover concurrent diamond joins, readiness without layer barriers, shared descendants after failure, saturation, independent runs, illegal transitions, shutdown, admission recovery and ProblemDetail errors. Four concurrent 100-task chains completed with 400 distinct invocations while snapshots were checked.

A separate packaged JAR check registered the README order workflow, started an execution with HTTP 202, followed Location and observed RUNNING then SUCCEEDED. All four tasks had one attempt. Invoice and notification overlapped after payment completed. The sample in the [execution contract](execution-api.md) uses that run. The local server was stopped afterward.

## Milestone 3 verification

On 2026-12-30, `./mvnw clean verify` in `backend/` passed **48 tests, zero failures, zero errors, zero skipped** and packaged the executable JAR. The eight standalone graph checks passed separately. The build ran with Java 21 and Testcontainers 1.21.4 using real PostgreSQL 16 on OrbStack's Docker-compatible runtime. The development Compose file passed `docker compose -f infrastructure/compose.yaml config --quiet`. Testcontainers and the restart check used isolated containers.

| Suite | Passed |
|---|---:|
| WorkflowGraphTest | 8 |
| WorkflowDefinitionServiceTest | 2 |
| WorkflowApiTest | 17 |
| ExecutionServiceTest | 8 |
| ExecutionApiTest | 2 |
| HealthEndpointTest | 2 |
| PostgresStorageTest | 2 |
| PostgresClaimTest | 7 |

The original execution tests now use the JDBC repositories. Invalid transitions are checked through rejected conditional completions. Testcontainers starts isolated databases for Spring test contexts. The storage suite has its own database because it temporarily adds a test-only constraint that forces the final graph insert to fail. The test verifies that no run, task or edge survived the rollback.

The database tests cover duplicate registration across two open PostgreSQL connections, immutable version retrieval, admission contention, competing claims, skipping a locked run, stale owner and wrong-token rejection, bounded expiry, concurrent finalization, renewal past the original lease, and a fresh scheduler recovering abandoned work. Expiry tests advance the persisted deadline into the past. The renewal test observes database time crossing the original deadline while the handler remains gated.

### Separate process restart check

1. Start an isolated PostgreSQL 16 database. Launch the packaged JAR with one worker and `--flowgrid.execution.lease-ms=1500`.
2. Register a chain of eight simulated tasks and start it once. Save the returned Location. Poll until task 1 has succeeded and task 2 is RUNNING.
3. In this isolated check the first test JVM was forcibly stopped at that point. A fresh JVM started against the same database. No registration or execution POST was repeated.
4. The definition GET matched the original response. The original execution reached SUCCEEDED with claim counts `[1, 2, 1, 1, 1, 1, 1, 1]`. The second JVM and temporary database were then stopped.

This verifies recovery of database state and an abandoned lease. It cannot establish exactly-once external side effects.

## Milestone 4A verification

On 2026-12-30, `./mvnw clean verify` in `backend/` passed **58 tests with zero failures, errors or skips** and packaged the executable JAR. The previous 48 tests ran alongside these additions on Java 21 with PostgreSQL 16 Testcontainers.

| Suite | Passed | Checks |
|---|---:|---|
| RetryPolicyTest | 2 | Invalid configuration, cap, jitter bounds and overflow |
| RetryMigrationTest | 1 | Upgrade from V1 with an active lease and prior claim count |
| PostgresRetryTest | 7 | Restart, independent branches, permanent failure, exhaustion, competing claimers, stale ownership, admission, payment races, mismatches and rollback after provider commit |

Tests use barriers, bounded waits and database deadline changes. One test rolled back the engine transaction after a separately committed payment, verified the receipt remained, expired the abandoned claim and completed with the original receipt. The exhaustion test observed six claims across three business attempts with a lease recovery on each attempt. The eight standalone graph checks and Compose configuration validation also passed.

### Packaged application restart

With a disposable PostgreSQL 16 container, the packaged JAR used the README lost-acknowledgement demo with a 6000 ms initial delay and zero jitter. The HTTP snapshot showed SUCCEEDED, RETRY_WAIT, PENDING, PENDING. The JVM stopped while the retry was scheduled. A new JVM using the same database completed the original execution without another POST. SQL verified that the second payment claim started at or after the recorded deadline.

The final claim counts were 1, 2, 1 and 1. Payment history contained RETRY_SCHEDULED then SUCCEEDED. Exactly one simulated payment row remained, with the same receipt before and after restart. The temporary services were stopped. This result applies only to the local ledger.

## Milestone 4B verification

On 2026-12-30, `./mvnw clean verify` passed **65 tests with zero failures, errors or skips** and built the Java 21 executable JAR. All 58 earlier tests ran. The standalone graph script separately reported eight passing checks. Integration tests used real PostgreSQL 16 and Apache Kafka 3.9.1 containers on OrbStack. The broker pause and injected audit insert error deliberately produced error logs.

| Additional suite | Passed | Coverage |
|---|---:|---|
| OutboxTransactionTest | 2 | Atomic transition rollback, terminal and skipped events, rejected stale completions and retries, renewals and lease exhaustion |
| KafkaAuditTest | 5 | Competing publishers, history API, broker pause and recovery, acknowledgement before lost publication mark, duplicate and late delivery, malformed input, retried database error and committed offset |

The Kafka tests control relay polling while using real sends and the running consumer. One test recorded Kafka acknowledgement and deliberately omitted the publication update, advanced the lease deadline and republished the same event UUID. Another delivered the workflow terminal event first and verified that repeated messages did not multiply audit rows. A test-only trigger failed the first audit insert. The retry succeeded and the consumer group offset passed the record.

### Packaged Compose demonstration

The Compose PostgreSQL and KRaft broker health checks passed. The demonstration used an isolated project on PostgreSQL port 55439 because the default PostgreSQL port was already in use. Kafka used 19092. A packaged JVM ran the README order workflow with simulated first-payment acknowledgement loss, a one-second delay and zero jitter. Scheduled polling was enabled.

Execution `ff5f4791-3233-4c5c-8e54-16f03b4066b4` reached SUCCEEDED. The [event example](events.md#kafka-contract-v1) came from this run. There was one start, four task successes, one retry scheduling event and one workflow success.

| Observation | Result |
|---|---|
| PostgreSQL outbox | 7 PUBLISHED |
| Kafka console consumer | 7 records keyed by the execution UUID |
| Audit table and HTTP history | 7 distinct event IDs matching the Kafka records |
| Dedicated group on partition 2 | Committed offset 7, log end 7, lag 0 |
| Simulated payment ledger | 1 row |

The demonstration verifies this run only. It does not establish ordering, throughput or exactly-once delivery. The JVM, isolated containers and temporary volumes were removed. The existing development PostgreSQL instance was left untouched.

## Milestone 5A verification

On 2026-12-30, `./mvnw clean verify` passed **72 tests with zero failures, errors or skips** on Java 21. The 65 previous tests included the PostgreSQL scheduling, retry, payment, lease recovery, outbox and Kafka outage tests. All seven new DashboardApiTest cases passed against PostgreSQL 16 through HTTP. The standalone graph script passed all eight checks.

The dashboard tests cover creation and immutable retrieval, invalid requests and graphs, unknown workflows, stale edits, newest-first version pages, active and completed run pinning, execution summaries and filters, cursor validation and delayed audit delivery. Four editors submitted against the same base concurrently. One received 201 and the other three received 409. A fixture with 26 identical creation timestamps verified the UUID tie-breaker and continuation across the default 25-row page.

### Packaged application demonstration

The packaged JAR ran against isolated Compose PostgreSQL and Kafka services. PostgreSQL used port 55439 to leave the existing development service on port 55432 untouched. The order workflow ran with a simulated lost payment acknowledgement and a five-second retry delay.

1. Register order version 1 and start it. Wait for payment to reach RETRY_WAIT.
2. POST version 2 with expectedBaseVersion 1. The server returned 201 and Location `/api/v1/workflows/order/versions/2`. The version 1 run was still RUNNING. Repeating the edit returned 409. The original GET response was unchanged.
3. The latest list returned version 2. A one-row version page returned cursor 2, then the next request returned version 1.
4. Start version 2. Both versions reached SUCCEEDED. The execution summaries and PostgreSQL rows preserved their original version numbers. Audit pages with limit 2 returned seven distinct events for version 1 and four for version 2.

| Run | Version | Workflow name | Tasks |
|---|---:|---|---|
| `e1299f64-e4ba-4b37-b8df-7115479bf4d8` | 1 | Order | validate, payment, invoice, notification |
| `f34769df-2740-40e9-8151-4c9262a44d3d` | 2 | Order review | validate, review |

Version 2 finished before the version 1 payment retry completed. The [dashboard examples](dashboard-api.md) use responses from this run. The demonstration JVM, temporary Compose containers and their isolated volumes were removed afterward.
