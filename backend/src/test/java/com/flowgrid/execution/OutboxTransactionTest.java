package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "spring.datasource.url=jdbc:tc:postgresql:16:///outbox")
@Timeout(15)
class OutboxTransactionTest extends PostgresExecutionFixture {
    @Autowired TransactionTemplate tx;

    private double count(String change) {
        return meters.get("flowgrid.transitions").tag("change", change).counter().count();
    }

    private UUID start() {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Example", 1,
                List.of(new WorkflowTask("payment", List.of()), new WorkflowTask("invoice", List.of("payment"))),
                Instant.now());
        workflows.insert(definition);
        return executions.create(definition, 4);
    }

    private List<String> events(UUID id) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE execution_id=?", String.class, id);
    }

    @Test
    void rollbackRestoresClaimAndRemovesEventsEvenAfterFinalization() {
        UUID id = start();
        double failed = count("TASK_FAILED");
        double successes = count("TASK_SUCCEEDED");
        var payment = executions.claim("worker", 15000, 3).orElseThrow();
        assertThat(events(id)).containsExactly("WORKFLOW_STARTED");
        tx.executeWithoutResult(transaction -> {
            assertThat(executions.complete(payment, "permanent failure")).isTrue();
            assertThat(events(id)).containsExactlyInAnyOrder("WORKFLOW_STARTED", "TASK_FAILED",
                    "TASK_SKIPPED", "WORKFLOW_FAILED");
            transaction.setRollbackOnly();
        });
        assertThat(events(id)).containsExactly("WORKFLOW_STARTED");
        assertThat(count("TASK_FAILED")).isEqualTo(failed);
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(executions.complete(payment, null)).isTrue();
        var invoice = executions.claim("worker", 15000, 3).orElseThrow();
        assertThat(executions.complete(invoice, null)).isTrue();
        assertThat(executions.complete(invoice, null)).isFalse();
        assertThat(count("TASK_SUCCEEDED")).isEqualTo(successes + 2);
        assertThat(events(id)).containsExactlyInAnyOrder("WORKFLOW_STARTED", "TASK_SUCCEEDED",
                "TASK_SUCCEEDED", "WORKFLOW_SUCCEEDED");
    }

    @Test
    void leaseFencingSuppressesStaleTransitionsAndRecoveryFailureIsAudited() {
        UUID id = start();
        double retries = count("RETRY_SCHEDULED");
        double recovered = count("LEASE_RECOVERED");
        double exhausted = count("RECOVERY_EXHAUSTED");
        double failed = count("WORKFLOW_FAILED");
        var lost = executions.claim("lost", 15000, 2).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_until=clock_timestamp() WHERE claim_token=?", lost.token());
        var owner = executions.claim("owner", 15000, 2).orElseThrow();
        assertThat(executions.complete(lost, "late")).isFalse();
        assertThat(executions.retry(lost)).isFalse();
        assertThat(executions.renew(owner, 15000)).isTrue();
        assertThat(events(id)).containsExactly("WORKFLOW_STARTED");
        assertThat(executions.retry(owner)).isTrue();
        assertThat(executions.retry(owner)).isFalse();
        assertThat(events(id)).containsExactlyInAnyOrder("WORKFLOW_STARTED", "TASK_RETRY_SCHEDULED");
        jdbc.update("UPDATE task_executions SET next_attempt_at=clock_timestamp() WHERE execution_id=? AND status='RETRY_WAIT'", id);
        var last = executions.claim("last", 15000, 1).orElseThrow();
        jdbc.update("UPDATE task_executions SET lease_until=clock_timestamp() WHERE claim_token=?", last.token());
        assertThat(executions.claim("again", 15000, 1)).isEmpty();
        assertThat(count("RETRY_SCHEDULED")).isEqualTo(retries + 1);
        assertThat(count("LEASE_RECOVERED")).isEqualTo(recovered + 1);
        assertThat(count("RECOVERY_EXHAUSTED")).isEqualTo(exhausted + 1);
        assertThat(count("WORKFLOW_FAILED")).isEqualTo(failed + 1);
        assertThat(events(id)).containsExactlyInAnyOrder("WORKFLOW_STARTED", "TASK_RETRY_SCHEDULED",
                "TASK_FAILED", "TASK_SKIPPED", "WORKFLOW_FAILED");
    }
}
