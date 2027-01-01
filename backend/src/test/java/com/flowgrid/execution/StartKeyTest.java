package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.ExecutionService.Admission;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

@Timeout(20)
class StartKeyTest extends PostgresExecutionFixture {
    private final String key = UUID.randomUUID().toString();
    private final ObjectMapper json = new ObjectMapper();

    private WorkflowDefinition definition() {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Keys", 1,
                List.of(new WorkflowTask("one", List.of()), new WorkflowTask("two", List.of("one"))), Instant.now());
        workflows.insert(definition);
        return definition;
    }

    private Admission admit(WorkflowDefinition definition, int capacity, String input) throws Exception {
        var value = json.readTree(input);
        return executions.admit(definition, capacity, null, value, StartKey.of(key, definition, null, value));
    }

    private int active() {
        return jdbc.queryForObject("SELECT count(*) FROM workflow_executions WHERE status IN ('QUEUED','RUNNING')", Integer.class);
    }

    // Other test classes may share this database and expect free capacity.
    @AfterEach
    void finishRuns() {
        for (var claim = executions.claim("cleanup", 10000, 3); claim.isPresent(); claim = executions.claim("cleanup", 10000, 3)) {
            executions.complete(claim.get(), null);
        }
    }

    @Test
    void simultaneousRepeatsCreateOneRun() throws Exception {
        var definition = definition();
        int before = active();
        var gate = new CyclicBarrier(8);
        Callable<Admission> start = () -> {
            gate.await(5, SECONDS);
            return admit(definition, before + 8, "{\"amount\":1}");
        };
        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = pool.invokeAll(IntStream.range(0, 8).mapToObj(i -> start).toList());
            var admissions = new java.util.ArrayList<Admission>();
            for (var result : results) admissions.add(result.get());
            assertThat(admissions).extracting(Admission::executionId).containsOnly(admissions.getFirst().executionId());
            assertThat(admissions).filteredOn(a -> !a.replayed()).hasSize(1);
        }
        assertThat(active()).isEqualTo(before + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_executions t JOIN workflow_executions e ON e.id=t.execution_id WHERE e.start_key=?",
                Integer.class, key)).isEqualTo(2);
    }

    @Test
    void repeatWorksAtFullCapacityAndAfterTheRunHasFinished() throws Exception {
        var definition = definition();
        int full = active() + 1;
        var first = admit(definition, full, "{}");
        assertThatThrownBy(() -> executions.create(definition, full)).isInstanceOf(ExecutionService.CapacityExceededException.class);
        assertThat(admit(definition, full, "{}")).isEqualTo(new Admission(first.executionId(), true));
        finishRuns();
        assertThat(admit(definition, full, "{}")).isEqualTo(new Admission(first.executionId(), true));
    }

    @Test
    void rejectedStartDoesNotUseUpItsKey() throws Exception {
        var definition = definition();
        int full = active();
        assertThatThrownBy(() -> admit(definition, full, "{}")).isInstanceOf(ExecutionService.CapacityExceededException.class);
        assertThat(admit(definition, full + 1, "{}").replayed()).isFalse();
    }

    @Test
    void fingerprintIgnoresFieldOrderButNotContent() throws Exception {
        var definition = definition();
        var policy = new RetryPolicy(2, 10, 1, 10, 0);
        String original = StartKey.of(key, definition, null, json.readTree("{\"a\":1,\"b\":{\"c\":[1,2],\"d\":null}}")).fingerprint();
        assertThat(StartKey.of(key, definition, null, json.readTree("{\"b\":{\"d\":null,\"c\":[1,2]},\"a\":1}")).fingerprint()).isEqualTo(original);
        for (String other : List.of("{\"a\":2,\"b\":{\"c\":[1,2],\"d\":null}}", "{\"a\":1,\"b\":{\"c\":[2,1],\"d\":null}}", "{\"a\":1,\"b\":{\"c\":[1,2]}}", "{}")) {
            assertThat(StartKey.of(key, definition, null, json.readTree(other)).fingerprint()).isNotEqualTo(original);
        }
        assertThat(StartKey.of(key, definition, policy, null).fingerprint()).isNotEqualTo(StartKey.of(key, definition, null, null).fingerprint());
        assertThat(StartKey.of(key, definition(), null, null).fingerprint()).isNotEqualTo(StartKey.of(key, definition, null, null).fingerprint());
        for (String bad : List.of("", "a b", "ü", "x".repeat(201))) {
            assertThatIllegalArgumentException().isThrownBy(() -> StartKey.of(bad, definition, null, null));
        }
    }
}
