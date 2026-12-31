package com.flowgrid.execution;

import com.flowgrid.monitoring.RuntimeMetrics;
import com.flowgrid.monitoring.TraceScope;
import java.util.UUID;
import java.util.concurrent.*;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.execution.ExecutionRepository.Claim;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Service;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

@Service
@DependsOnDatabaseInitialization
public class ExecutionService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ExecutionService.class);
    private final RuntimeMetrics metrics;
    private final TraceScope traces;
    private final ExecutionRepository repository;
    private final TaskHandler handler;
    private final int capacity;
    private final long pollMillis;
    private final long leaseMillis;
    private final int maxClaimsPerAttempt;
    private final ThreadPoolExecutor pool;
    private final ScheduledThreadPoolExecutor heartbeats;
    private volatile boolean closing;
    private volatile boolean stopping;

    ExecutionService(RuntimeMetrics metrics, TraceScope traces, ExecutionRepository repository, TaskHandler handler,
                     @Value("${flowgrid.execution.workers}") int workers,
                     @Value("${flowgrid.execution.max-active}") int capacity,
                     @Value("${flowgrid.execution.poll-ms}") long pollMillis,
                     @Value("${flowgrid.execution.lease-ms}") long leaseMillis,
                     @Value("${flowgrid.execution.max-attempts}") int maxClaimsPerAttempt) {
        if (workers < 1 || capacity < 1 || pollMillis < 1 || leaseMillis < 3 || maxClaimsPerAttempt < 1) {
            throw new IllegalArgumentException("Invalid execution limits");
        }
        this.metrics = metrics;
        this.traces = traces;
        this.repository = repository;
        this.handler = handler;
        this.capacity = capacity;
        this.pollMillis = pollMillis;
        this.leaseMillis = leaseMillis;
        this.maxClaimsPerAttempt = maxClaimsPerAttempt;
        heartbeats = new ScheduledThreadPoolExecutor(workers,
                Thread.ofPlatform().name("flowgrid-lease-", 1).factory());
        heartbeats.setRemoveOnCancelPolicy(true);
        pool = new ThreadPoolExecutor(workers, workers, 0, MILLISECONDS,
                new SynchronousQueue<>(), Thread.ofPlatform().name("flowgrid-worker-", 1).factory());
        for (int i = 0; i < workers; i++) pool.execute(this::work);
    }

    public UUID start(WorkflowDefinition definition) {
        return start(definition, null);
    }

    public UUID start(WorkflowDefinition definition, RetryPolicy override) {
        if (closing) throw new CapacityExceededException();
        try (var span = traces.open("workflow.start")) {
            UUID id = traces.database("admit", () -> override == null ? repository.create(definition, capacity)
                    : repository.create(definition, capacity, override));
            span.execution(id).logResult("workflow_admitted");
            return id;
        }
    }

    public WorkflowExecution.Snapshot get(UUID id) {
        return traces.database("snapshot", () -> repository.snapshot(id).orElseThrow(ExecutionNotFoundException::new));
    }

    private void work() {
        String worker = UUID.randomUUID().toString();
        while (!stopping) {
            try {
                var claim = repository.claim(worker, leaseMillis, maxClaimsPerAttempt);
                if (claim.isPresent()) {
                    var task = claim.get();
                    long started = metrics.workerStarted();
                    try (var span = traces.open("task.execute").execution(task.executionId())
                            .task(task.position(), task.businessAttempt())) {
                        invoke(task, span);
                    } finally {
                        metrics.workerFinished(started);
                    }
                    continue;
                }
            } catch (RuntimeException error) {
                // A lost commit acknowledgement is ambiguous. Let the lease protocol decide.
                log.warn("Worker {} could not process a claim", worker, error);
            }
            if (closing) return;
            try {
                Thread.sleep(pollMillis);
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }

    private void invoke(Claim claim, TraceScope.Scope span) {
        long period = leaseMillis / 3;
        var renewal = heartbeats.scheduleWithFixedDelay(() -> {
            try {
                if (!repository.renew(claim, leaseMillis)) {
                    log.debug("Lease no longer owned for execution {}", claim.executionId());
                }
            } catch (RuntimeException error) {
                log.warn("Lease renewal failed for execution {}", claim.executionId(), error);
            }
        }, period, period, MILLISECONDS);
        try {
            String failure = null;
            boolean transientFailure = false;
            try {
                handler.execute(claim.context(), claim.task());
            } catch (RetryableTaskException retryable) {
                transientFailure = true;
            } catch (InterruptedException interrupted) {
                if (stopping) return; // Leave the interrupted claim for lease recovery.
                failure = "Handler interrupted";
            } catch (Exception | AssertionError error) {
                failure = "Handler failed";
            } finally {
                Thread.interrupted();
            }
            if (stopping) return;
            String reason = failure;
            boolean owned = transientFailure
                    ? traces.database("retry", () -> repository.retry(claim))
                    : traces.database("complete", () -> repository.complete(claim, reason));
            span.logResult(!owned ? "stale_completion" : transientFailure ? "transient_failure"
                    : failure == null ? "task_succeeded" : "task_failed");
        } finally {
            renewal.cancel(false);
        }
    }

    @Override
    @PreDestroy
    public void close() {
        closing = true;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, SECONDS)) {
                stopping = true;
                pool.shutdownNow();
                pool.awaitTermination(1, SECONDS);
            }
        } catch (InterruptedException interrupted) {
            stopping = true;
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            heartbeats.shutdownNow();
        }
    }

    public static class CapacityExceededException extends RuntimeException {}
    public static class ExecutionNotFoundException extends RuntimeException {}
}
