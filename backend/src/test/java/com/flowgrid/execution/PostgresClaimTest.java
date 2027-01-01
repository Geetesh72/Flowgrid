package com.flowgrid.execution;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.ExecutionRepository.Claim;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Timeout(20)
class PostgresClaimTest extends PostgresExecutionFixture {
    @Autowired TransactionTemplate transactions;

    private WorkflowDefinition register(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Test", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return definition;
    }

    private WorkflowTask task(String id, String... dependencies) {
        return new WorkflowTask(id, List.of(dependencies));
    }

    private <T> List<T> race(IntFunction<T> operation) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                gate.await(3, SECONDS);
                return operation.apply(0);
            });
            var second = pool.submit(() -> {
                gate.await(3, SECONDS);
                return operation.apply(1);
            });
            return List.of(first.get(6, SECONDS), second.get(6, SECONDS));
        }
    }

    private void expire(Claim claim) {
        assertThat(jdbc.update("""
                UPDATE task_executions SET lease_until=clock_timestamp()-interval '1 second'
                WHERE claim_token=?
                """, claim.token())).isOne();
    }

    @Test
    void clusterAdmissionAndSingleTaskContention() throws Exception {
        var workflow = register(task("only"));
        var ids = new CopyOnWriteArrayList<UUID>();
        assertThat(race(i -> {
            try {
                ids.add(executions.create(workflow, 1));
                return true;
            } catch (ExecutionService.CapacityExceededException rejected) {
                return false;
            }
        })).containsExactlyInAnyOrder(true, false);
        var results = race(i -> executions.claim("worker-" + i, 10000, 3));
        var winners = results.stream().flatMap(java.util.Optional::stream).toList();
        assertThat(winners).hasSize(1);
        assertThat(winners.getFirst().executionId()).isEqualTo(ids.getFirst());
        assertThat(executions.complete(winners.getFirst(), null)).isTrue();
    }

    @Test
    void lockedExecutionDoesNotBlockAnotherWorkflow() throws Exception {
        var first = executions.create(register(task("first")), 2);
        var second = executions.create(register(task("second")), 2);
        var locked = new CountDownLatch(1);
        var unlock = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var holder = pool.submit(() -> transactions.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM workflow_executions WHERE id=? FOR UPDATE", UUID.class, first);
                locked.countDown();
                try {
                    if (!unlock.await(6, SECONDS)) throw new IllegalStateException("Lock was not skipped");
                } catch (InterruptedException error) {
                    throw new IllegalStateException(error);
                }
            }));
            try {
                assertThat(locked.await(3, SECONDS)).isTrue();
                var claim = executions.claim("other", 10000, 3).orElseThrow();
                assertThat(claim.executionId()).isEqualTo(second);
                assertThat(executions.complete(claim, null)).isTrue();
            } finally {
                unlock.countDown();
            }
            holder.get(3, SECONDS);
        }
        var remaining = executions.claim("next", 10000, 3).orElseThrow();
        assertThat(remaining.executionId()).isEqualTo(first);
        assertThat(executions.complete(remaining, null)).isTrue();
    }

    @Test
    void expiredOwnerCannotRenewOrOverwriteANewerAttempt() {
        UUID id = executions.create(register(task("one"), task("next", "one")), 1);
        var old = executions.claim("old", 10000, 3).orElseThrow();
        assertThat(executions.claim("other", 10000, 3)).isEmpty();
        expire(old);
        assertThat(executions.renew(old, 10000)).isFalse();
        assertThat(executions.complete(old, null)).isFalse();
        var current = executions.claim("replacement", 10000, 3).orElseThrow();
        assertThat(current.token()).isNotEqualTo(old.token());
        var wrongToken = new Claim(id, current.task(), current.worker(), old.token(), current.businessAttempt(), current.position(),
                current.timeoutMillis());
        assertThat(executions.complete(wrongToken, "late failure")).isFalse();
        assertThat(executions.renew(wrongToken, 10000)).isFalse();
        assertThat(executions.renew(old, 10000)).isFalse();
        assertThat(executions.complete(old, "late failure")).isFalse();
        assertThat(executions.snapshot(id).orElseThrow().tasks().getFirst().attemptCount()).isEqualTo(2);
        assertThat(executions.complete(current, null)).isTrue();
        var next = executions.claim("replacement", 10000, 3).orElseThrow();
        assertThat(next.task()).isEqualTo(task("next", "one"));
        assertThat(executions.complete(next, null)).isTrue();
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.SUCCEEDED);
    }

    @Test
    void boundedRecoveryExhaustionSkipsDescendants() {
        UUID id = executions.create(register(task("root"), task("child", "root"), task("leaf", "child")), 1);
        for (int i = 0; i < 2; i++) expire(executions.claim("worker", 10000, 2).orElseThrow());
        assertThat(executions.claim("worker", 10000, 2)).isEmpty();
        var snapshot = executions.snapshot(id).orElseThrow();
        assertThat(snapshot.status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(snapshot.tasks().getFirst().attemptCount()).isEqualTo(2);
        assertThat(snapshot.tasks().getFirst().failureReason()).contains("limit");
        assertThat(snapshot.tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                .containsExactly(TaskStatus.FAILED, TaskStatus.SKIPPED, TaskStatus.SKIPPED);
    }

    @Test
    void concurrentFinalCompletionsSerializeFailureAndSkips() throws Exception {
        UUID id = executions.create(register(task("left"), task("right"), task("join", "left", "right")), 1);
        var claims = List.of(executions.claim("a", 10000, 3).orElseThrow(),
                executions.claim("b", 10000, 3).orElseThrow());
        assertThat(executions.snapshot(id).orElseThrow().tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                .containsExactly(TaskStatus.RUNNING, TaskStatus.RUNNING, TaskStatus.PENDING);
        assertThat(race(i -> executions.complete(claims.get(i), i == 0 ? "failure" : null))).containsOnly(true);
        var snapshot = executions.snapshot(id).orElseThrow();
        assertThat(snapshot.status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(snapshot.tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                .containsExactly(TaskStatus.FAILED, TaskStatus.SUCCEEDED, TaskStatus.SKIPPED);
        assertThat(snapshot.finishedAt()).isNotNull();
    }

    @Test
    void twoSchedulersRenewWhileHandlerRunsOutsideTheTransaction() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        TaskHandler handler = (id, task) -> {
            calls.incrementAndGet();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            if (!release.await(8, SECONDS)) throw new TimeoutException();
        };
        try (var first = new ExecutionService(metrics, traces, executions, handler, 1, 2, 20, 1200, 3);
             var second = new ExecutionService(metrics, traces, executions, handler, 1, 2, 20, 1200, 3)) {
            UUID id = first.start(register(task("slow")));
            try {
                assertThat(entered.await(3, SECONDS)).isTrue();
                var initial = jdbc.queryForObject("SELECT lease_until FROM task_executions WHERE execution_id=?",
                        Timestamp.class, id);
                await().atMost(5, SECONDS).until(() -> jdbc.queryForObject("""
                        SELECT clock_timestamp() > ? AND lease_until > clock_timestamp() AND attempt_count=1
                        FROM task_executions WHERE execution_id=?
                        """, Boolean.class, initial, id));
                assertThat(second.get(id).status()).isEqualTo(WorkflowStatus.RUNNING);
            } finally {
                release.countDown();
            }
            await().atMost(3, SECONDS).until(() -> first.get(id).status() == WorkflowStatus.SUCCEEDED);
            assertThat(calls.get()).isOne();
        }
    }

    @Test
    void freshSchedulerRecoversAbandonedRunWithoutResubmission() {
        UUID id = executions.create(register(task("done"), task("abandoned", "done")), 1);
        executions.complete(executions.claim("lost", 10000, 3).orElseThrow(), null);
        expire(executions.claim("lost", 10000, 3).orElseThrow());
        var calls = new ConcurrentLinkedQueue<String>();
        try (var restarted = new ExecutionService(metrics, traces, executions, (run, task) -> calls.add(task.id()),
                1, 1, 20, 10000, 3)) {
            await().atMost(4, SECONDS).until(() -> restarted.get(id).status() == WorkflowStatus.SUCCEEDED);
            assertThat(calls).containsExactly("abandoned");
            assertThat(restarted.get(id).tasks()).extracting(WorkflowExecution.TaskSnapshot::attemptCount)
                    .containsExactly(1, 2);
        }
    }
}
