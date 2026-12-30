package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

// This suite injects a failing constraint and therefore needs its own disposable database.
@TestPropertySource(properties = "spring.datasource.url=jdbc:tc:postgresql:16:///flowgrid_storage")
@Timeout(15)
class PostgresStorageTest extends PostgresExecutionFixture {
    @Autowired TransactionTemplate tx;

    private WorkflowDefinition definition(String id) {
        return new WorkflowDefinition(id, "Example", 1, List.of(
                new WorkflowTask("end", List.of("start")), new WorkflowTask("start", List.of())),
                Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void uniqueRegistrationAcrossTwoOpenConnections() throws Exception {
        var barrier = new CyclicBarrier(2);
        var connections = ConcurrentHashMap.<Integer>newKeySet();
        var definition = definition("race");
        Callable<Boolean> register = () -> tx.execute(status -> {
            connections.add(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
            try {
                barrier.await(4, SECONDS);
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
            return workflows.insert(definition);
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(register);
            var second = pool.submit(register);
            assertThat(List.of(first.get(6, SECONDS), second.get(6, SECONDS))).containsExactlyInAnyOrder(true, false);
        }
        assertThat(connections).hasSize(2);
        assertThat(workflows.find("race", 1)).contains(definition);
        assertThat(workflows.find("race", 2)).isEmpty();
        assertThatThrownBy(() -> jdbc.update("UPDATE workflow_versions SET name='changed' WHERE workflow_id='race'"))
                .isInstanceOf(DataAccessException.class);
        assertThat(workflows.find("race", 1)).contains(definition);
    }

    @Test
    void graphCreationIsAtomicEvenWhenLastStatementFails() {
        var definition = definition("atomic");
        workflows.insert(definition);
        jdbc.execute("ALTER TABLE task_dependencies ADD CONSTRAINT inject_failure CHECK (task_id <> 'end')");
        try {
            assertThatThrownBy(() -> executions.create(definition, 1))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("inject_failure");
            for (String table : List.of("workflow_executions", "task_executions", "task_dependencies")) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
            }
        } finally {
            jdbc.execute("ALTER TABLE task_dependencies DROP CONSTRAINT inject_failure");
        }
        var id = executions.create(definition, 1);
        var snapshot = executions.snapshot(id).orElseThrow();
        assertThat(snapshot.status()).isEqualTo(WorkflowStatus.QUEUED);
        assertThat(snapshot.tasks()).extracting(WorkflowExecution.TaskSnapshot::id).containsExactly("end", "start");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_dependencies WHERE execution_id=?", Integer.class, id))
                .isOne();
    }
}
