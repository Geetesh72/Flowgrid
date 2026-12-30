# Local PostgreSQL 16

From the FlowGrid project directory, [load the local environment](../README.md#local-development) in the current shell first. Compose uses the exported variables for all commands, including status and shutdown. Then run

```bash
docker compose -f infrastructure/compose.yaml up -d --wait
docker compose -f infrastructure/compose.yaml ps
docker compose -f infrastructure/compose.yaml exec postgres psql -U flowgrid -d flowgrid
```

Use `\q` to exit psql. Start the backend with `./mvnw spring-boot:run` in `backend/`. A fresh database has no application tables until Flyway runs. The image initializes the database and role named `flowgrid`. Compose binds only to 127.0.0.1 on port 55432. Set a unique `FLOWGRID_DB_PASSWORD` before initializing the volume. Compose rejects missing or empty values. Spring Boot reads the same variable. The default role and database names are local identifiers. Keep secrets out of the JDBC URL and command-line arguments.

**Existing volume** — PostgreSQL applies the initialization password only to a new database. Use the existing local password in the ignored environment file, or rotate the role password deliberately. To rotate, first load your chosen new environment value for Compose interpolation, connect to the running database using the container-local psql command above and enter `\password flowgrid` at its prompt. Enter the matching new password interactively. Restart the backend after rotation. Do not remove the data volume to change a password.

For an existing local PostgreSQL 16 installation, use a dedicated empty database and a role that can create tables, indexes, functions and triggers. Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `FLOWGRID_DB_PASSWORD` for the application. The default URL is `jdbc:postgresql://127.0.0.1:55432/flowgrid`. Tests require a Docker-compatible runtime and use Testcontainers. Run them without datasource overrides.

Inspect the database after starting a workflow.

```sql
SELECT version, success FROM flyway_schema_history;
SELECT id, workflow_id, version, status FROM workflow_executions;
SELECT execution_id, task_id, status, attempt_count, worker_id, lease_until
FROM task_executions ORDER BY execution_id, position;
```

Stop the application with Ctrl+C. Running the following command preserves the named volume for the next start.

```bash
docker compose -f infrastructure/compose.yaml down
```

## Local Apache Kafka

The same Compose command starts Apache Kafka 3.9.1 alongside PostgreSQL. Kafka uses a single combined KRaft controller and broker. No ZooKeeper or hosted services are required. The image runs with a 256–512 MiB JVM heap. As a starting point allow 2 CPUs, 4 GiB RAM and several GiB of free disk for Docker. The test suite creates additional temporary containers. These are development estimates, not benchmark results.

The backend uses `127.0.0.1:19092`. Containers use `kafka:9092`. Both listeners are plaintext for local development. Keep the host bindings on loopback. If port 55432 is occupied, export `FLOWGRID_PG_PORT` for both Compose and Spring Boot. An explicit `SPRING_DATASOURCE_URL` takes precedence.

From the project root, start and inspect the services.

```bash
docker compose -f infrastructure/compose.yaml up -d --wait
docker compose -f infrastructure/compose.yaml ps
docker compose -f infrastructure/compose.yaml logs --tail 40 kafka
```

The broker health check lists topics via the internal listener. PostgreSQL uses pg_isready. The backend Actuator health check does not establish audit freshness.

The local broker automatically creates `flowgrid.lifecycle.v1` on first use with three partitions, replication factor one and seven-day time-based retention. To provision it explicitly before launching the application, run the following commands in a POSIX shell.

```bash
docker compose -f infrastructure/compose.yaml exec kafka /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server kafka:9092 --create --if-not-exists --topic flowgrid.lifecycle.v1 \
  --partitions 3 --replication-factor 1
docker compose -f infrastructure/compose.yaml exec kafka /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server kafka:9092 --describe --topic flowgrid.lifecycle.v1
```

Inspect records with an independent console consumer. Stop it with Ctrl+C. Check the dedicated audit group's committed offsets and lag separately.

```bash
docker compose -f infrastructure/compose.yaml exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server kafka:9092 --topic flowgrid.lifecycle.v1 --from-beginning --property print.key=true
docker compose -f infrastructure/compose.yaml exec kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server kafka:9092 --describe --group flowgrid-audit-v1
```

To exercise downtime locally, stop only Kafka, execute a workflow and inspect [the backlog](../docs/events.md#operations). Restart the broker and observe recovery.

```bash
docker compose -f infrastructure/compose.yaml stop kafka
docker compose -f infrastructure/compose.yaml start kafka
```

Stop the backend before `docker compose -f infrastructure/compose.yaml down`. The two named volumes preserve PostgreSQL data and Kafka logs. Single-node replication offers no protection against volume loss. Keep the database and broker paired when restoring data.
