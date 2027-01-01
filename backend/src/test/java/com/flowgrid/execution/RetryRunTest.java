package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.flowgrid.definition.TaskInput;
import com.flowgrid.definition.UndoTask;
import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.WorkflowExecution.Snapshot;
import com.flowgrid.execution.WorkflowExecution.TaskSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.flowgrid.execution.TaskStatus.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Timeout(30)
class RetryRunTest extends PostgresExecutionFixture {
    private static final RetryPolicy TWO_ATTEMPTS = new RetryPolicy(2, 10, 1, 10, 0);
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final Set<String> broken = new ConcurrentSkipListSet<>();

    private static WorkflowTask plain(String id, String... dependsOn) {
        return new WorkflowTask(id, List.of(dependsOn));
    }

    private static WorkflowTask undoable(String id, String... dependsOn) {
        return new WorkflowTask(id, List.of(dependsOn), null, null, null, null, new UndoTask(null, null));
    }

    private UUID create(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Retry", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return executions.admit(definition, 4, TWO_ATTEMPTS, JsonNodeFactory.instance.objectNode().put("amount", 1), null).executionId();
    }

    private ExecutionService engine() {
        return new ExecutionService(metrics, traces, executions, (context, task) -> {
            calls.add(task.id());
            if (broken.contains(task.id())) throw new TaskFailedException("HTTP 503", true);
        }, 2, 4, 10, 60000, 3);
    }

    private static Snapshot finish(ExecutionService engine, UUID id) {
        await().atMost(10, SECONDS).until(() -> engine.get(id).finishedAt() != null);
        return engine.get(id);
    }

    private static List<TaskStatus> statuses(Snapshot run) {
        return run.tasks().stream().map(TaskSnapshot::status).toList();
    }

    @Test
    void onlyFailedAndBlockedTasksRunAgainWithFreshAttempts() {
        broken.add("ship");
        UUID id = create(plain("pay"), new WorkflowTask("review", List.of("pay"), null, null, Map.of("amount", new TaskInput(null, "/amount")), "amount > 10"),
                plain("ship", "review"), plain("email", "ship"));
        try (var engine = engine()) {
            assertThat(statuses(finish(engine, id))).containsExactly(SUCCEEDED, SKIPPED, FAILED, SKIPPED);
            // Still broken, so the second set of attempts runs out as well.
            assertThat(engine.resume(id).failureReason()).isNull();
            assertThat(finish(engine, id).status()).isEqualTo(WorkflowStatus.FAILED);
            broken.clear();
            engine.resume(id);
            var run = finish(engine, id);
            assertThat(run.status()).isEqualTo(WorkflowStatus.SUCCEEDED);
            assertThat(run.failureReason()).isNull();
            assertThat(statuses(run)).containsExactly(SUCCEEDED, SKIPPED, SUCCEEDED, SUCCEEDED);
            assertThat(run.tasks().get(2).businessAttempt()).isEqualTo(5);
        }
        assertThat(calls).containsExactly("pay", "ship", "ship", "ship", "ship", "ship", "email");
        assertThat(jdbc.queryForList("SELECT outcome FROM task_attempts WHERE execution_id=? AND task_id='ship' ORDER BY claim_number", String.class, id))
                .containsExactly("RETRY_SCHEDULED", "RETRIES_EXHAUSTED", "RETRY_SCHEDULED", "RETRIES_EXHAUSTED", "SUCCEEDED");
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE execution_id=? AND task_id IS NULL ORDER BY occurred_at", String.class, id))
                .containsExactly("WORKFLOW_STARTED", "WORKFLOW_FAILED", "WORKFLOW_RESUMED", "WORKFLOW_FAILED", "WORKFLOW_RESUMED", "WORKFLOW_SUCCEEDED");
    }

    @Test
    void failedUndoCanBeFinishedButUndoneWorkIsNeverContinued() {
        broken.addAll(List.of("ship", "undo:pack"));
        UUID id = create(undoable("pay"), undoable("pack", "pay"), plain("ship", "pack"));
        try (var engine = engine()) {
            var failed = finish(engine, id);
            assertThat(failed.failureReason()).isEqualTo("Task failed: ship. Undo failed: pack");
            assertThat(statuses(failed)).containsExactly(SUCCEEDED, SUCCEEDED, FAILED, SKIPPED, FAILED);
            broken.clear();
            calls.clear();
            assertThat(engine.resume(id).failureReason()).isEqualTo("Task failed: ship");
            var undone = finish(engine, id);
            assertThat(undone.status()).isEqualTo(WorkflowStatus.FAILED);
            assertThat(undone.failureReason()).isEqualTo("Task failed: ship");
            assertThat(statuses(undone)).containsExactly(SUCCEEDED, SUCCEEDED, FAILED, SUCCEEDED, SUCCEEDED);
            assertThat(calls).containsExactly("undo:pack", "undo:pay");
            assertThatThrownBy(() -> engine.resume(id)).hasMessageContaining("already been undone");
            assertThat(engine.get(id)).isEqualTo(undone);
        }
    }

    @Test
    void undoThatFailedAfterACancelEndsCancelledWhenRetried() {
        UUID id = create(undoable("pay"), plain("ship", "pay"));
        executions.complete(executions.claim("w", 10000, 3).orElseThrow(), null);
        executions.cancel(id);
        executions.complete(executions.claim("w", 10000, 3).orElseThrow(), "Broken");
        assertThat(executions.snapshot(id).orElseThrow().failureReason()).isEqualTo("Cancelled. Undo failed: pay");
        executions.resume(id, 4);
        executions.complete(executions.claim("w", 10000, 3).orElseThrow(), null);
        var run = executions.snapshot(id).orElseThrow();
        assertThat(run.status()).isEqualTo(WorkflowStatus.CANCELLED);
        assertThat(run.failureReason()).isEqualTo("Cancelled");
    }

    @Test
    void otherStatesAreRefusedAndCapacityIsRespected() {
        UUID id = create(plain("one"));
        assertThatThrownBy(() -> executions.resume(id, 4)).hasMessageContaining("still active");
        executions.complete(executions.claim("w", 10000, 3).orElseThrow(), "Broken");
        assertThatThrownBy(() -> executions.resume(id, 0)).isInstanceOf(ExecutionService.CapacityExceededException.class);
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.FAILED);
        executions.resume(id, 4);
        executions.complete(executions.claim("w", 10000, 3).orElseThrow(), null);
        assertThatThrownBy(() -> executions.resume(id, 4)).hasMessageContaining("succeeded");
        UUID cancelled = create(plain("one"));
        executions.cancel(cancelled);
        assertThatThrownBy(() -> executions.resume(cancelled, 4)).hasMessageContaining("was cancelled");
        assertThatThrownBy(() -> executions.resume(UUID.randomUUID(), 4)).isInstanceOf(ExecutionService.ExecutionNotFoundException.class);
    }

    @Test
    void simultaneousRetriesRestartTheRunOnce() throws Exception {
        UUID id = create(plain("one"));
        executions.complete(executions.claim("w", 10000, 3).orElseThrow(), "Broken");
        var gate = new CyclicBarrier(6);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var results = IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
                gate.await(5, SECONDS);
                try {
                    executions.resume(id, 4);
                    return true;
                } catch (ExecutionService.RunStateException active) {
                    return false;
                }
            })).toList();
            int accepted = 0;
            for (var result : results) if (result.get(5, SECONDS)) accepted++;
            assertThat(accepted).isOne();
        }
        var claim = executions.claim("w", 10000, 3).orElseThrow();
        assertThat(executions.claim("w", 10000, 3)).isEmpty();
        executions.complete(claim, null);
    }
}
