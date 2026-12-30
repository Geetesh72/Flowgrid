# FlowGrid development context

FlowGrid is a portfolio project for an SDE-1 targeting product-engineering roles. Build a config-driven workflow orchestration engine with durable execution and observable failure recovery.

## Engineering principles

- Use Java 21, Spring Boot and Maven for the backend. Start with a modular monolith; extract processes only when justified by an explicit use case.
- Use React and TypeScript for the management dashboard when the backend contract stabilizes.
- Keep local development free. PostgreSQL, Kafka, Redis and open-source monitoring are candidates for future milestones, not current dependencies.
- Keep business logic independent of transport and persistence. Document significant choices and trade-offs.
- Treat workflow definitions as versioned and executions as bound to immutable versions.
- Require tests for state transitions, dependency validation, concurrency and failure handling as those features arrive.
- Use synthetic demo data and simulated external services. Never use real payment credentials or customer data.
- Report verified test results accurately. Keep benchmarks reproducible with environment and workload information.
- Update the roadmap and README when features are implemented. Do not claim planned capabilities are complete.
