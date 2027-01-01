package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import com.flowgrid.definition.UndoTask;
import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.ExecutionRepository.Claim;
import com.flowgrid.execution.WorkflowExecution.Snapshot;
import com.flowgrid.execution.WorkflowExecution.TaskSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.flowgrid.execution.TaskStatus.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Timeout(30)
class CancelTest extends PostgresExecutionFixture {
    private static final RetryPolicy POLICY = new RetryPolicy(3, 10, 1, 10, 0);

    private static WorkflowTask undoable(String id, String... dependsOn) {
        return new WorkflowTask(id, List.of(dependsOn), null, null, null, null, new UndoTask(null, null));
    }

    private UUID create(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Cancel", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return executions.create(definition, 4, POLICY);
    }

    private Claim claim() {
        return executions.claim("worker", 10000, 3).orElseThrow();
    }

    private Snapshot get(UUID id) {
        return executions.snapshot(id).orElseThrow();
    }

    private List<TaskStatus> statuses(UUID id) {
        return get(id).tasks().stream().map(TaskSnapshot::status).toList();
    }

    @Test
    void queuedRunIsCancelledAtOnceAndOnlyOnce() {
        UUID id = create(undoable("a"), undoable("b", "a"));
        executions.cancel(id);
        var run = get(id);
        assertThat(run.status()).isEqualTo(WorkflowStatus.CANCELLED);
        assertThat(run.startedAt()).isNull();
        assertThat(run.failureReason()).isEqualTo("Cancelled");
        assertThat(statuses(id)).containsExactly(SKIPPED, SKIPPED);
        executions.cancel(id);
        assertThat(get(id)).isEqualTo(run);
        assertThat(executions.claim("worker", 10000, 3)).isEmpty();
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE execution_id=? AND task_id IS NULL", String.class, id))
                .containsExactly("WORKFLOW_CANCELLED");
    }

    @Test
    void runningTaskFinishesAndIsThenUndoneWithTheEarlierWork() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        UUID id = create(undoable("pay"), undoable("pack", "pay"), undoable("ship", "pack"));
        try (var engine = new ExecutionService(metrics, traces, executions, (context, task) -> {
            calls.add(task.id());
            if (!task.id().equals("pack")) return;
            entered.countDown();
            release.await();
        }, 2, 4, 10, 60000, 3)) {
            assertThat(entered.await(5, SECONDS)).isTrue();
            var cancelling = engine.cancel(id);
            assertThat(cancelling.status()).isEqualTo(WorkflowStatus.RUNNING);
            assertThat(cancelling.tasks()).extracting(TaskSnapshot::status).containsExactly(SUCCEEDED, RUNNING, SKIPPED);
            release.countDown();
            await().atMost(5, SECONDS).until(() -> engine.get(id).status() == WorkflowStatus.CANCELLED);
        } finally {
            release.countDown();
        }
        assertThat(calls).containsExactly("pay", "pack", "undo:pack", "undo:pay");
    }

    @Test
    void cancelledTaskIsNotRetriedButItsUndoTasksAre() {
        UUID id = create(undoable("pay"), undoable("call", "pay"), undoable("slow", "pay"));
        executions.complete(claim(), null);
        var call = claim();
        var slow = claim();
        executions.cancel(id);
        assertThat(executions.retry(call, "HTTP 503")).isTrue();
        assertThat(executions.timeout(slow)).isTrue();
        assertThat(get(id).tasks()).extracting(TaskSnapshot::failureReason)
                .startsWith(null, "HTTP 503: run cancelled", "Timed out after 30000 ms: run cancelled");
        var undo = claim();
        assertThat(undo.task().id()).isEqualTo("undo:pay");
        assertThat(executions.retry(undo, "HTTP 503")).isTrue();
        assertThat(get(id).tasks().getLast().status()).isEqualTo(RETRY_WAIT);
        await().atMost(3, SECONDS).until(() -> executions.claim("worker", 10000, 3).map(c -> executions.complete(c, null)).orElse(false));
        assertThat(get(id).status()).isEqualTo(WorkflowStatus.CANCELLED);
    }

    @Test
    void taskWaitingForARetryIsStopped() {
        UUID id = create(undoable("call"));
        executions.retry(claim(), "HTTP 503");
        executions.cancel(id);
        assertThat(get(id).status()).isEqualTo(WorkflowStatus.CANCELLED);
        assertThat(get(id).tasks().getFirst().failureReason()).isEqualTo("HTTP 503: run cancelled");
        assertThat(statuses(id)).containsExactly(FAILED);
    }

    @Test
    void crashedAttemptIsRecoveredAfterACancelSoItsResultIsKnown() {
        UUID id = create(undoable("pay"));
        var crashed = claim();
        executions.cancel(id);
        jdbc.update("UPDATE task_executions SET lease_until=clock_timestamp()-interval '1 second' WHERE claim_token=?", crashed.token());
        executions.complete(claim(), null);
        var undo = claim();
        assertThat(undo.task().id()).isEqualTo("undo:pay");
        executions.complete(undo, null);
        assertThat(get(id).status()).isEqualTo(WorkflowStatus.CANCELLED);
    }

    @Test
    void finishedAndUndoingRunsCannotBeCancelled() {
        UUID done = create(undoable("a"));
        executions.complete(claim(), null);
        assertThatThrownBy(() -> executions.cancel(done)).hasMessageContaining("already finished");
        UUID undoing = create(undoable("a"), undoable("b", "a"));
        executions.complete(claim(), null);
        executions.complete(claim(), "Broken");
        assertThatThrownBy(() -> executions.cancel(undoing)).hasMessageContaining("already being undone");
        executions.complete(claim(), null);
        assertThat(get(undoing).status()).isEqualTo(WorkflowStatus.FAILED);
        assertThatThrownBy(() -> executions.cancel(UUID.randomUUID())).isInstanceOf(ExecutionService.ExecutionNotFoundException.class);
    }

    @Test
    void cancelRacingWithTheLastCompletionEndsInOneOfTwoCleanStates() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 30; i++) {
                UUID id = create(undoable("a"));
                var last = claim();
                var gate = new CyclicBarrier(2);
                var cancel = pool.submit(() -> {
                    gate.await(5, SECONDS);
                    try {
                        executions.cancel(id);
                        return true;
                    } catch (ExecutionService.CannotCancelException finished) {
                        return false;
                    }
                });
                var complete = pool.submit(() -> {
                    gate.await(5, SECONDS);
                    return executions.complete(last, null);
                });
                assertThat(complete.get(5, SECONDS)).isTrue();
                if (cancel.get(5, SECONDS)) {
                    executions.complete(claim(), null); // the undo
                    assertThat(get(id).status()).isEqualTo(WorkflowStatus.CANCELLED);
                    assertThat(statuses(id)).containsExactly(SUCCEEDED, SUCCEEDED);
                } else {
                    assertThat(get(id).status()).isEqualTo(WorkflowStatus.SUCCEEDED);
                    assertThat(statuses(id)).containsExactly(SUCCEEDED);
                }
            }
        }
    }
}
