package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.flowgrid.execution.TaskStatus.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Timeout(15)
class TaskTimeoutTest extends PostgresExecutionFixture {
    private static final RetryPolicy TWO_ATTEMPTS = new RetryPolicy(2, 10, 1, 10, 0);

    private UUID create(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Limits", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return executions.create(definition, 4, TWO_ATTEMPTS);
    }

    // The lease is far longer than any task limit, so lease recovery cannot explain a result here.
    private ExecutionService engine(TaskHandler handler) {
        return new ExecutionService(metrics, traces, executions, handler, 1, 4, 10, 60000, 3);
    }

    private List<String> outcomes(UUID id, String task) {
        return jdbc.queryForList("SELECT outcome FROM task_attempts WHERE execution_id=? AND task_id=? ORDER BY claim_number",
                String.class, id, task);
    }

    private static void hang() throws InterruptedException {
        new CountDownLatch(1).await();
    }

    @Test
    void hungAttemptIsInterruptedAndItsRetrySucceeds() {
        var interrupted = new AtomicBoolean();
        double before = meters.counter("flowgrid.transitions", "change", "TASK_TIMED_OUT").count();
        UUID id = create(new WorkflowTask("call", List.of(), 200L), new WorkflowTask("next", List.of("call")));
        try (var engine = engine((context, task) -> {
            if (!task.id().equals("call") || context.businessAttempt() > 1) return;
            try {
                hang();
            } catch (InterruptedException stopped) {
                interrupted.set(true);
                throw stopped;
            }
        })) {
            await().atMost(5, SECONDS).until(() -> engine.get(id).status() == WorkflowStatus.SUCCEEDED);
            await().atMost(2, SECONDS).untilTrue(interrupted);
        }
        assertThat(outcomes(id, "call")).containsExactly("TIMED_OUT", "SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT next_attempt_at IS NOT NULL AND finished_at - claimed_at >= interval '200 milliseconds'
                FROM task_attempts WHERE execution_id=? AND outcome='TIMED_OUT'
                """, Boolean.class, id)).isTrue();
        assertThat(meters.counter("flowgrid.transitions", "change", "TASK_TIMED_OUT").count()).isEqualTo(before + 1);
    }

    @Test
    void taskThatAlwaysHangsFailsTheRunWhenRetriesRunOut() {
        UUID id = create(new WorkflowTask("call", List.of(), 100L), new WorkflowTask("next", List.of("call")));
        try (var engine = engine((context, task) -> hang())) {
            await().atMost(5, SECONDS).until(() -> engine.get(id).status() == WorkflowStatus.FAILED);
            var tasks = engine.get(id).tasks();
            assertThat(tasks).extracting(WorkflowExecution.TaskSnapshot::status).containsExactly(FAILED, SKIPPED);
            assertThat(tasks.getFirst().failureReason()).isEqualTo("Timed out after 100 ms: retry limit reached");
        }
        assertThat(outcomes(id, "call")).containsExactly("TIMED_OUT", "TIMED_OUT");
    }

    @Test
    void attemptThatIgnoresInterruptionNeitherHoldsTheWorkerNorChangesTheResult() throws Exception {
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        UUID id = create(new WorkflowTask("stubborn", List.of(), 100L));
        try (var engine = engine((context, task) -> {
            if (context.businessAttempt() > 1) throw new IllegalStateException("second attempt fails");
            while (true) {
                try {
                    release.await();
                    returned.countDown();
                    return; // a late success
                } catch (InterruptedException ignored) {
                    // Deliberately badly behaved.
                }
            }
        })) {
            // There is one worker, so the second attempt proves it was freed.
            await().atMost(5, SECONDS).until(() -> engine.get(id).status() == WorkflowStatus.FAILED);
            var before = engine.get(id);
            release.countDown();
            assertThat(returned.await(3, SECONDS)).isTrue();
            assertThat(engine.get(id)).isEqualTo(before);
        } finally {
            release.countDown();
        }
        assertThat(outcomes(id, "stubborn")).containsExactly("TIMED_OUT", "PERMANENT_FAILURE");
    }

    @Test
    void ownerThatLostItsLeaseCannotRecordATimeout() {
        UUID id = create(new WorkflowTask("call", List.of(), 100L));
        var old = executions.claim("old", 10000, 3).orElseThrow();
        assertThat(old.timeoutMillis()).isEqualTo(100);
        jdbc.update("UPDATE task_executions SET lease_until=clock_timestamp()-interval '1 second' WHERE claim_token=?", old.token());
        var current = executions.claim("new", 10000, 3).orElseThrow();
        assertThat(executions.timeout(old)).isFalse();
        assertThat(executions.complete(current, null)).isTrue();
        assertThat(outcomes(id, "call")).containsExactly("LEASE_EXPIRED", "SUCCEEDED");
    }
}
