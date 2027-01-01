package com.flowgrid.execution;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.flowgrid.execution.TaskStatus.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Timeout(15)
class ExecutionServiceTest extends PostgresExecutionFixture {
    private ExecutionService service;
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void shutdown() {
        release.countDown();
        if (service != null) service.close();
    }

    private static WorkflowTask task(String id, String... dependencies) {
        return new WorkflowTask(id, List.of(dependencies));
    }

    private WorkflowDefinition definition(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Order", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return definition;
    }

    private void engine(int workers, TaskHandler handler) {
        service = new ExecutionService(metrics, traces, executions, handler, workers, 4, 10, 10000, 3);
    }

    private WorkflowExecution.Snapshot finished(UUID id, WorkflowStatus status) {
        await().atMost(5, SECONDS).until(() -> service.get(id).status() == status);
        var snapshot = service.get(id);
        assertThat(snapshot.startedAt()).isAfterOrEqualTo(snapshot.createdAt());
        assertThat(snapshot.finishedAt()).isAfterOrEqualTo(snapshot.startedAt());
        for (var t : snapshot.tasks()) {
            assertThat(t.status()).isIn(SUCCEEDED, FAILED, SKIPPED);
            assertThat(t.finishedAt()).isBeforeOrEqualTo(snapshot.finishedAt());
            if (t.status() == SKIPPED) {
                assertThat(t.startedAt()).isNull();
                assertThat(t.attemptCount()).isZero();
            } else {
                assertThat(t.attemptCount()).isOne();
                assertThat(t.finishedAt()).isAfterOrEqualTo(t.startedAt());
            }
        }
        return snapshot;
    }

    @Test
    void simultaneousDiamondCompletionsReleaseJoinExactlyOnce() {
        var siblings = new CyclicBarrier(2);
        var calls = new ConcurrentLinkedQueue<String>();
        engine(2, (id, task) -> {
            calls.add(task.id());
            if (task.id().equals("a") || task.id().equals("b")) siblings.await(4, SECONDS);
        });
        var id = service.start(definition(task("join", "a", "b"), task("a", "root"),
                task("b", "root"), task("root")));
        var tasks = finished(id, WorkflowStatus.SUCCEEDED).tasks();
        assertThat(calls).containsExactlyInAnyOrder("root", "a", "b", "join");
        assertThat(calls.peek()).isEqualTo("root");
        for (var branch : tasks.subList(1, 3)) {
            assertThat(branch.startedAt()).isAfterOrEqualTo(tasks.getLast().finishedAt());
            assertThat(tasks.getFirst().startedAt()).isAfterOrEqualTo(branch.finishedAt());
        }
    }

    @Test
    void readyChildDoesNotWaitForUnrelatedBranchAndSnapshotsStayFrozen() throws Exception {
        var slow = new CountDownLatch(1);
        var child = new CountDownLatch(1);
        engine(2, (id, task) -> {
            switch (task.id()) {
                case "slow" -> {
                    slow.countDown();
                    if (!release.await(6, SECONDS)) throw new TimeoutException();
                }
                case "fast" -> {
                    if (!slow.await(3, SECONDS)) throw new TimeoutException();
                }
                case "child" -> child.countDown();
            }
        });
        var id = service.start(definition(task("slow"), task("fast"), task("child", "fast")));
        assertThat(child.await(4, SECONDS)).isTrue();
        var before = service.get(id);
        assertThat(before.status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(before.finishedAt()).isNull();
        assertThat(before.tasks().get(1).status()).isEqualTo(SUCCEEDED);
        assertThatThrownBy(() -> before.tasks().clear()).isInstanceOf(UnsupportedOperationException.class);
        release.countDown();
        finished(id, WorkflowStatus.SUCCEEDED);
        assertThat(before.tasks().getFirst().status()).isEqualTo(RUNNING);
        assertThat(before.tasks().getFirst().finishedAt()).isNull();
    }

    @Test
    void failureSkipsSharedDescendantsAndWaitsForIndependentBranch() {
        var calls = new ConcurrentLinkedQueue<String>();
        engine(2, (id, task) -> {
            calls.add(task.id());
            if (task.id().equals("bad")) throw new IllegalStateException("private handler details");
            if (task.id().equals("other") && !release.await(7, SECONDS)) throw new TimeoutException();
        });
        var id = service.start(definition(task("bad"), task("other"), task("a", "bad"),
                task("b", "bad"), task("join", "a", "b", "other"), task("end", "other")));
        await().atMost(4, SECONDS).untilAsserted(() -> {
            var snapshot = service.get(id);
            assertThat(snapshot.status()).isEqualTo(WorkflowStatus.RUNNING);
            assertThat(snapshot.finishedAt()).isNull();
            assertThat(snapshot.tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                    .containsExactly(FAILED, RUNNING, SKIPPED, SKIPPED, SKIPPED, PENDING);
        });
        release.countDown();
        var result = finished(id, WorkflowStatus.FAILED);
        assertThat(result.failureReason()).contains("bad");
        assertThat(result.tasks().getFirst().failureReason()).isEqualTo("Handler failed");
        assertThat(result.tasks().get(4).failureReason()).contains("bad");
        assertThat(result.tasks().getLast().status()).isEqualTo(SUCCEEDED);
        assertThat(calls).containsExactlyInAnyOrder("bad", "other", "end");
    }

    @Test
    void saturationLeavesTasksPendingAndRotatesBetweenRuns() throws Exception {
        var busy = new CountDownLatch(2);
        var calls = new ConcurrentLinkedQueue<UUID>();
        var inFlight = new AtomicInteger();
        var peak = new AtomicInteger();
        engine(2, (id, task) -> {
            calls.add(id.executionId());
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            busy.countDown();
            if (!release.await(6, SECONDS)) throw new TimeoutException();
            inFlight.decrementAndGet();
        });
        var wide = definition(task("a"), task("b"), task("c"), task("d"), task("e"));
        var first = service.start(wide);
        assertThat(busy.await(3, SECONDS)).isTrue();
        var second = service.start(wide);
        assertThat(service.get(first).tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                .containsExactly(RUNNING, RUNNING, PENDING, PENDING, PENDING);
        assertThat(service.get(second).status()).isEqualTo(WorkflowStatus.QUEUED);
        assertThat(service.get(second).startedAt()).isNull();
        release.countDown();
        finished(first, WorkflowStatus.SUCCEEDED);
        finished(second, WorkflowStatus.SUCCEEDED);
        assertThat(peak.get()).isEqualTo(2);
        assertThat(Collections.frequency(calls, first)).isEqualTo(5);
        assertThat(Collections.frequency(calls, second)).isEqualTo(5);
    }

    @Test
    void separateExecutionsCanRunTheSameTaskConcurrently() {
        var rendezvous = new CyclicBarrier(2);
        engine(2, (id, task) -> rendezvous.await(4, SECONDS));
        var workflow = definition(task("same"));
        var first = service.start(workflow);
        var second = service.start(workflow);
        assertThat(first).isNotEqualTo(second);
        finished(first, WorkflowStatus.SUCCEEDED);
        finished(second, WorkflowStatus.SUCCEEDED);
    }

    @Test
    void concurrentChainsNeverExposePartialTransitionsOrDuplicateInvocations() throws Exception {
        var started = new CountDownLatch(4);
        var calls = ConcurrentHashMap.<String>newKeySet();
        engine(4, (id, task) -> {
            if (!calls.add(id.executionId() + "/" + task.id())) throw new AssertionError("Duplicate invocation");
            if (task.id().equals("0")) {
                started.countDown();
                if (!release.await(5, SECONDS)) throw new TimeoutException();
            }
        });
        var chain = new WorkflowTask[100];
        chain[0] = task("0");
        for (int i = 1; i < chain.length; i++) chain[i] = task(String.valueOf(i), String.valueOf(i - 1));
        var definition = definition(chain);
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < 4; i++) ids.add(service.start(definition));
        assertThat(started.await(3, SECONDS)).isTrue();
        release.countDown();

        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        boolean done;
        do {
            done = true;
            for (var id : ids) {
                var snapshot = service.get(id);
                boolean prefixComplete = true;
                for (var task : snapshot.tasks()) {
                    if (!prefixComplete) assertThat(task.status()).isEqualTo(PENDING);
                    if (task.status() != SUCCEEDED) prefixComplete = false;
                }
                assertThat(snapshot.status()).isEqualTo(prefixComplete
                        ? WorkflowStatus.SUCCEEDED : WorkflowStatus.RUNNING);
                assertThat(snapshot.finishedAt() != null).isEqualTo(prefixComplete);
                done &= prefixComplete;
            }
        } while (!done && System.nanoTime() < deadline);
        assertThat(done).isTrue();
        assertThat(calls).hasSize(400);
    }

    @Test
    void illegalTransitionsCannotReopenOrCompleteTasksTwice() {
        var id = executions.create(definition(task("a"), task("b", "a")), 4);
        var pending = new ExecutionRepository.Claim(id, task("b", "a"), "worker", UUID.randomUUID(), 1, 1, 1000);
        assertThat(executions.complete(pending, null)).isFalse();
        var first = executions.claim("worker", 10000, 3).orElseThrow();
        assertThat(executions.complete(first, null)).isTrue();
        assertThat(executions.complete(first, "failed")).isFalse();
        var second = executions.claim("worker", 10000, 3).orElseThrow();
        assertThat(executions.complete(second, null)).isTrue();
        assertThat(executions.complete(second, null)).isFalse();
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.SUCCEEDED);
    }

    @Test
    void shutdownDrainsAcceptedWorkAndStopsAdmission() {
        engine(1, (id, task) -> {});
        var workflow = definition(task("a"), task("b", "a"));
        var id = service.start(workflow);
        service.close();
        assertThat(service.get(id).status()).isEqualTo(WorkflowStatus.SUCCEEDED);
        assertThatThrownBy(() -> service.start(workflow))
                .isInstanceOf(ExecutionService.CapacityExceededException.class);
    }
}
