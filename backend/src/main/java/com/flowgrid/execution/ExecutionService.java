package com.flowgrid.execution;

import com.flowgrid.monitoring.RuntimeMetrics;
import com.flowgrid.monitoring.TraceScope;
import java.util.UUID;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.definition.Rule;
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
    private final ExecutorService handlers;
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
        // Attempts run apart from the workers, so one that ignores interruption cannot hold a worker.
        // They use virtual threads because interrupting one closes the socket it is waiting on.
        handlers = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("flowgrid-handler-", 1).factory());
        pool = new ThreadPoolExecutor(workers, workers, 0, MILLISECONDS,
                new SynchronousQueue<>(), Thread.ofPlatform().name("flowgrid-worker-", 1).factory());
        for (int i = 0; i < workers; i++) pool.execute(this::work);
    }

    public UUID start(WorkflowDefinition definition) {
        return start(definition, null, null, null).executionId();
    }

    public Admission start(WorkflowDefinition definition, RetryPolicy override, JsonNode input, StartKey key) {
        if (closing) throw new CapacityExceededException();
        try (var span = traces.open("workflow.start")) {
            var admission = traces.database("admit", () -> repository.admit(definition, capacity, override, input, key));
            span.execution(admission.executionId()).logResult(admission.replayed() ? "workflow_start_replayed" : "workflow_admitted");
            return admission;
        }
    }

    public WorkflowExecution.Snapshot get(UUID id) {
        return traces.database("snapshot", () -> repository.snapshot(id).orElseThrow(ExecutionNotFoundException::new));
    }

    /** Returns the run as it is now. It may still be waiting for running attempts or undo tasks. */
    public WorkflowExecution.Snapshot cancel(UUID id) {
        traces.database("cancel", () -> {
            repository.cancel(id);
            return null;
        });
        return get(id);
    }

    /** Continues a finished run from its failed tasks. Tasks that succeeded are not repeated. */
    public WorkflowExecution.Snapshot resume(UUID id) {
        if (closing) throw new CapacityExceededException();
        traces.database("resume", () -> {
            repository.resume(id, capacity);
            return null;
        });
        return get(id);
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
            JsonNode output = null;
            boolean transientFailure = false;
            boolean timedOut = false;
            boolean skipped = false;
            var attempt = handlers.submit(() -> {
                checkInputsAndRule(claim);
                return handler.run(claim.context(), claim.task());
            });
            try {
                output = attempt.get(claim.timeoutMillis(), MILLISECONDS);
            } catch (TimeoutException expired) {
                timedOut = true;
            } catch (ExecutionException error) {
                if (error.getCause() instanceof SkipTaskException skip) {
                    failure = skip.getMessage();
                    skipped = true;
                } else if (error.getCause() instanceof TaskFailedException reported) {
                    failure = reported.getMessage();
                    transientFailure = reported.retryable();
                } else if (error.getCause() instanceof RetryableTaskException) transientFailure = true;
                else failure = error.getCause() instanceof InterruptedException ? "Handler interrupted" : "Handler failed";
            } catch (InterruptedException interrupted) {
                return; // Only shutdown interrupts a worker. Leave the claim for lease recovery.
            } finally {
                attempt.cancel(true);
            }
            if (stopping) return;
            String reason = failure;
            JsonNode result = output;
            boolean owned = skipped ? traces.database("skip", () -> repository.skip(claim, reason))
                    : timedOut ? traces.database("timeout", () -> repository.timeout(claim))
                    : transientFailure ? traces.database("retry", () -> reason == null ? repository.retry(claim) : repository.retry(claim, reason))
                    : traces.database("complete", () -> reason == null
                            ? repository.succeed(claim, result) : repository.complete(claim, reason));
            span.logResult(!owned ? "stale_completion" : skipped ? "task_skipped" : timedOut ? "task_timed_out" : transientFailure ? "transient_failure"
                    : failure == null ? "task_succeeded" : "task_failed");
        } finally {
            renewal.cancel(false);
        }
    }

    private static final class SkipTaskException extends Exception {
        SkipTaskException(String reason) {
            super(reason);
        }
    }

    // Runs inside the attempt, so its time limit also covers the rule.
    private static void checkInputsAndRule(Claim claim) throws SkipTaskException, TaskFailedException {
        if (claim.skippedSource() != null) {
            throw new SkipTaskException("Needs output of skipped task: " + claim.skippedSource());
        }
        for (String name : claim.task().inputs().keySet()) {
            if (!claim.inputs().containsKey(name)) throw new TaskFailedException("Input " + name + " was not found", false);
        }
        String rule = claim.task().when();
        if (rule == null) return;
        Boolean answer = Rule.evaluate(rule, claim.inputs());
        if (answer == null) throw new TaskFailedException("Rule has no answer for these inputs: " + rule, false);
        if (!answer) throw new SkipTaskException("Rule was false: " + rule);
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
            handlers.shutdownNow();
            heartbeats.shutdownNow();
        }
    }

    public static class CapacityExceededException extends RuntimeException {}
    /** A replayed admission refers to a run that an earlier request with the same key created. */
    public record Admission(UUID executionId, boolean replayed) {}

    public static class StartKeyReusedException extends RuntimeException {}
    /** The run is not in a state that allows the requested change. The message is safe to show to users. */
    public static class RunStateException extends RuntimeException {
        RunStateException(String reason) {
            super(reason);
        }
    }
    public static class ExecutionNotFoundException extends RuntimeException {}
}
