# Development roadmap

| Milestone | Deliverable | Verification |
|---|---|---|
| 0 (complete) | Java backend, configuration, health and documentation | Maven integration tests and executable build |
| 1 (complete) | Definition API, graph validation and domain model | 29 tests passed across the project, including graph validation, immutable definitions and concurrent HTTP registration. [API contract](workflow-api.md) |
| 2 (complete) | In-process execution and bounded worker pool | 39 tests passed overall, including joins, failure propagation, saturation and HTTP admission. [Execution API](execution-api.md) |
| 3 (complete) | PostgreSQL persistence and leased task claims | 48 tests passed. [Restart verification](verification.md#milestone-3-verification) and [claim protocol](architecture.md#claims-and-recovery) |
| 4A (complete) | Durable retries and simulated payment idempotency | [58 tests and packaged restart check](verification.md#milestone-4a-verification) |
| 4B (complete) | Transactional outbox, Kafka relay and audit consumer | [65 tests and seven-event local demonstration](verification.md#milestone-4b-verification) |
| 5A (complete) | Immutable workflow versions and dashboard query APIs | [72 tests and version pinning demonstration](verification.md#milestone-5a-verification) |
| 5B (planned) | Management dashboard | End-to-end workflow and execution views |
| 6 | Observability, benchmarks and failure simulations | Reproducible metrics and documented trade-offs |

Each milestone must be independently runnable. Introduce infrastructure only when the corresponding requirements need it.
