package com.flowgrid.execution;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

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
class SagaUndoTest extends PostgresExecutionFixture {
    private static final RetryPolicy TWO_ATTEMPTS = new RetryPolicy(2, 10, 1, 10, 0);
    private static final UndoTask UNDO = new UndoTask(null, null);

    private static WorkflowTask undoable(String id, String... dependsOn) {
        return new WorkflowTask(id, List.of(dependsOn), null, null, null, null, UNDO);
    }

    private static WorkflowTask plain(String id, String... dependsOn) {
        return new WorkflowTask(id, List.of(dependsOn));
    }

    private UUID create(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Saga", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return executions.create(definition, 4, TWO_ATTEMPTS);
    }

    private Snapshot run(UUID id, int workers, TaskHandler handler) {
        try (var engine = new ExecutionService(metrics, traces, executions, handler, workers, 4, 10, 60000, 3)) {
            await().atMost(10, SECONDS).until(() -> engine.get(id).finishedAt() != null);
            return engine.get(id);
        }
    }

    private static TaskSnapshot task(Snapshot run, String id) {
        return run.tasks().stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow();
    }

    private static TaskHandler failing(List<String> calls, Set<String> failures) {
        return (context, task) -> {
            calls.add(task.id());
            if (failures.contains(task.id())) throw new TaskFailedException("Broken", false);
        };
    }

    @Test
    void finishedTasksAreUndoneInReverseAcrossTasksWithNothingToUndo() {
        var calls = new CopyOnWriteArrayList<String>();
        UUID id = create(undoable("reserve"), undoable("pay", "reserve"), plain("log", "pay"), undoable("pack", "log"),
                undoable("ship", "pack"), undoable("email", "ship"));
        var run = run(id, 4, failing(calls, Set.of("ship")));
        assertThat(calls).containsExactly("reserve", "pay", "log", "pack", "ship", "undo:pack", "undo:pay", "undo:reserve");
        assertThat(run.status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(run.failureReason()).isEqualTo("Task failed: ship");
        assertThat(run.tasks()).extracting(TaskSnapshot::undoOf).containsExactly(null, null, null, null, null, null, "reserve", "pay", "pack");
        assertThat(task(run, "email").status()).isEqualTo(SKIPPED);
        assertThat(run.finishedAt()).isAfterOrEqualTo(task(run, "undo:reserve").finishedAt());
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE execution_id=? AND task_id LIKE 'undo:%'", String.class, id))
                .containsOnly("TASK_SUCCEEDED").hasSize(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE execution_id=? AND event_type='WORKFLOW_FAILED'",
                Integer.class, id)).isOne();
    }

    @Test
    void successAndRunsWithNothingFinishedHaveNoUndo() {
        var calls = new CopyOnWriteArrayList<String>();
        assertThat(run(create(undoable("a"), undoable("b", "a")), 2, failing(calls, Set.of())).tasks()).hasSize(2);
        assertThat(run(create(undoable("a"), undoable("b", "a")), 2, failing(calls, Set.of("a"))).tasks()).hasSize(2);
        assertThat(calls).containsExactly("a", "b", "a");
    }

    @Test
    void failedUndoIsReportedAndStopsOnlyTheWorkBeforeIt() {
        var calls = new CopyOnWriteArrayList<String>();
        UUID id = create(undoable("pay"), undoable("pack", "pay"), undoable("book"), plain("ship", "pack", "book"));
        var run = run(id, 1, failing(calls, Set.of("ship", "undo:pack")));
        assertThat(run.failureReason()).isEqualTo("Task failed: ship. Undo failed: pack");
        assertThat(task(run, "undo:pack").status()).isEqualTo(FAILED);
        assertThat(task(run, "undo:pay").status()).isEqualTo(SKIPPED);
        assertThat(task(run, "undo:book").status()).isEqualTo(SUCCEEDED);
        assertThat(calls).doesNotContain("undo:pay");
    }

    @Test
    void undoIsRetriedWithTheSameKeyAndCanReadTheOutputOfItsTask() {
        var keys = new CopyOnWriteArrayList<String>();
        var receipt = Map.of("receipt", new TaskInput("pay", "/id"));
        UUID id = create(new WorkflowTask("pay", List.of(), null, null, null, null, new UndoTask(null, receipt)), plain("ship", "pay"));
        var run = run(id, 2, new TaskHandler() {
            @Override public void execute(TaskContext context, WorkflowTask task) {}

            @Override public com.fasterxml.jackson.databind.JsonNode run(TaskContext context, WorkflowTask task) throws Exception {
                if (task.id().equals("ship")) throw new TaskFailedException("Broken", false);
                if (task.id().equals("pay")) return JsonNodeFactory.instance.objectNode().put("id", "r-1");
                keys.add(context.idempotencyKey() + " " + context.inputs().get("receipt").asText());
                if (context.businessAttempt() == 1) throw new TaskFailedException("Busy", true);
                return null;
            }
        });
        assertThat(task(run, "undo:pay").status()).isEqualTo(SUCCEEDED);
        assertThat(keys).containsExactly(id + ":undo:pay r-1", id + ":undo:pay r-1");
    }

    @Test
    void crashedUndoIsRecoveredByAnotherWorker() {
        UUID id = create(undoable("pay"), plain("ship", "pay"));
        assertThat(executions.complete(executions.claim("a", 10000, 3).orElseThrow(), null)).isTrue();
        assertThat(executions.complete(executions.claim("a", 10000, 3).orElseThrow(), "Broken")).isTrue();
        var crashed = executions.claim("a", 10000, 3).orElseThrow();
        assertThat(crashed.task().id()).isEqualTo("undo:pay");
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.RUNNING);
        jdbc.update("UPDATE task_executions SET lease_until=clock_timestamp()-interval '1 second' WHERE claim_token=?", crashed.token());
        var recovered = executions.claim("b", 10000, 3).orElseThrow();
        assertThat(recovered.context().idempotencyKey()).isEqualTo(crashed.context().idempotencyKey());
        assertThat(executions.complete(crashed, null)).isFalse();
        assertThat(executions.complete(recovered, null)).isTrue();
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(executions.claim("b", 10000, 3)).isEmpty();
    }

    @Test
    void randomGraphsNeverUndoATaskBeforeTheWorkThatFollowedIt() {
        for (int seed = 0; seed < 15; seed++) {
            var random = new Random(seed);
            var tasks = new ArrayList<WorkflowTask>();
            for (int i = 0; i < 8; i++) {
                var parents = new ArrayList<String>();
                for (int p = 0; p < i; p++) if (random.nextInt(3) == 0) parents.add("t" + p);
                tasks.add(random.nextInt(4) == 0 ? plain("t" + i, parents.toArray(String[]::new))
                        : undoable("t" + i, parents.toArray(String[]::new)));
            }
            tasks.add(plain("end", "t0", "t1", "t2", "t3", "t4", "t5", "t6", "t7"));
            var run = run(create(tasks.toArray(WorkflowTask[]::new)), 4, failing(new CopyOnWriteArrayList<>(), Set.of("end")));
            var undos = run.tasks().stream().filter(t -> t.undoOf() != null).toList();
            assertThat(undos).hasSize((int) tasks.stream().filter(t -> t.undo() != null).count());
            assertThat(undos).allMatch(t -> t.status() == SUCCEEDED);
            for (var earlier : undos) {
                for (var later : undos) {
                    if (follows(tasks, later.undoOf(), earlier.undoOf())) {
                        assertThat(earlier.startedAt()).as("seed " + seed).isAfterOrEqualTo(later.finishedAt());
                    }
                }
            }
        }
    }

    private static boolean follows(List<WorkflowTask> tasks, String task, String ancestor) {
        var parents = tasks.stream().filter(t -> t.id().equals(task)).findFirst().orElseThrow().dependsOn();
        return parents.contains(ancestor) || parents.stream().anyMatch(parent -> follows(tasks, parent, ancestor));
    }

    @Test
    void invalidUndoIsRejected() {
        var http = new com.flowgrid.definition.HttpCall("POST", "https://a.example/{{id}}", null);
        for (var tasks : List.of(
                List.of(undoable("a"), plain("undo:a")),
                List.of(new WorkflowTask("a", List.of(), null, new com.flowgrid.definition.HttpCall("GET", "https://a.example", null), null, null, UNDO)),
                List.of(new WorkflowTask("a", List.of(), null, null, null, null, new UndoTask(http, null))),
                List.of(new WorkflowTask("a", List.of(), null, null, null, null, new UndoTask(http, Map.of("id", new TaskInput("b", "/id")))),
                        plain("b", "a")))) {
            assertThatIllegalArgumentException().isThrownBy(() -> new WorkflowDefinition.Content("id", "name", tasks));
        }
    }
}
