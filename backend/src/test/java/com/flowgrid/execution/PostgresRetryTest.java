package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.ExecutionRepository.Claim;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.flowgrid.execution.TaskStatus.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Import(SimulatedPaymentProvider.class)
@TestPropertySource(properties = {
        "flowgrid.execution.retry.initial-delay-ms=60000",
        "flowgrid.execution.retry.max-delay-ms=90000",
        "flowgrid.execution.retry.jitter=0"
})
@Timeout(15)
class PostgresRetryTest extends PostgresExecutionFixture {
    @Autowired SimulatedPaymentProvider payments;
    @Autowired TransactionTemplate transactions;

    private WorkflowTask task(String id, String... dependencies) {
        return new WorkflowTask(id, List.of(dependencies));
    }

    private UUID create(WorkflowTask... tasks) {
        var definition = new WorkflowDefinition(UUID.randomUUID().toString(), "Example", 1, List.of(tasks), Instant.now());
        workflows.insert(definition);
        return executions.create(definition, 1);
    }

    private Claim claim() {
        return executions.claim("worker", 15000, 2).orElseThrow();
    }

    private void due(UUID id) {
        assertThat(jdbc.update("""
                UPDATE task_executions SET next_attempt_at=clock_timestamp() - interval '1 second'
                WHERE execution_id=? AND status='RETRY_WAIT'
                """, id)).isOne();
    }

    private void expire(Claim claim) {
        assertThat(jdbc.update("""
                UPDATE task_executions SET lease_until=clock_timestamp() - interval '1 second'
                WHERE claim_token=?
                """, claim.token())).isOne();
    }

    private List<String> outcomes(UUID id) {
        return jdbc.queryForList("""
                SELECT outcome FROM task_attempts WHERE execution_id=? AND task_id='payment' ORDER BY claim_number
                """, String.class, id);
    }

    private ExecutionService scheduler(TaskHandler handler) {
        return new ExecutionService(metrics, traces, executions, handler, 1, 1, 20, 15000, 2);
    }

    @Test
    void restartResumesTransientFailureWithoutBlockingIndependentWork() {
        var keys = new ConcurrentLinkedQueue<String>();
        UUID id = create(task("payment"), task("invoice", "payment"), task("audit"));
        TaskHandler handler = (context, task) -> {
            if (task.id().equals("payment")) {
                keys.add(context.idempotencyKey());
                if (context.businessAttempt() == 1) throw new RetryableTaskException("private details");
            }
        };
        try (var first = scheduler(handler)) {
            await().atMost(4, SECONDS).until(() -> first.get(id).tasks().getLast().status() == SUCCEEDED);
            var snapshot = first.get(id);
            assertThat(snapshot.status()).isEqualTo(WorkflowStatus.RUNNING);
            assertThat(snapshot.failureReason()).isNull();
            assertThat(snapshot.tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                    .containsExactly(RETRY_WAIT, PENDING, SUCCEEDED);
            var waiting = snapshot.tasks().getFirst();
            assertThat(waiting.nextAttemptAt()).isNotNull();
            assertThat(waiting.finishedAt()).isNull();
            assertThat(waiting.failureReason()).doesNotContain("private");
        }
        assertThat(executions.claim("early", 15000, 2)).isEmpty();
        try (var second = scheduler(handler)) {
            due(id);
            await().atMost(4, SECONDS).until(() -> second.get(id).status() == WorkflowStatus.SUCCEEDED);
            var payment = second.get(id).tasks().getFirst();
            assertThat(payment.businessAttempt()).isEqualTo(2);
            assertThat(payment.attemptCount()).isEqualTo(2);
            assertThat(payment.nextAttemptAt()).isNull();
            assertThat(payment.failureReason()).isNull();
        }
        assertThat(keys).containsExactly(id + ":payment", id + ":payment");
        assertThat(outcomes(id)).containsExactly("RETRY_SCHEDULED", "SUCCEEDED");
    }

    @Test
    void waitingTaskAlonePreventsFinalizationAndKeepsAdmissionSlot() {
        UUID id = create(task("payment"), task("independent"));
        var payment = claim();
        var independent = claim();
        assertThat(executions.retry(payment)).isTrue();
        assertThat(executions.complete(independent, null)).isTrue();
        var snapshot = executions.snapshot(id).orElseThrow();
        assertThat(snapshot.status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(snapshot.finishedAt()).isNull();
        assertThatThrownBy(() -> create(task("rejected")))
                .isInstanceOf(ExecutionService.CapacityExceededException.class);
        due(id);
        assertThat(executions.complete(claim(), null)).isTrue();
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.SUCCEEDED);
    }

    @Test
    void permanentExceptionSkipsImmediately() {
        var id = create(task("payment"), task("invoice", "payment"));
        try (var service = scheduler((context, task) -> { throw new IllegalArgumentException("bad input"); })) {
            await().atMost(4, SECONDS).until(() -> service.get(id).status() == WorkflowStatus.FAILED);
            assertThat(service.get(id).tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                    .containsExactly(FAILED, SKIPPED);
        }
        assertThat(outcomes(id)).containsExactly("PERMANENT_FAILURE");
    }

    @Test
    void expiryDoesNotConsumeBusinessRetriesAndExhaustionPropagatesOnlyAtLimit() {
        var id = create(task("payment"), task("invoice", "payment"), task("notify", "invoice"));
        for (int attempt = 1; attempt <= 3; attempt++) {
            var lost = claim();
            expire(lost);
            var owner = claim();
            assertThat(owner.businessAttempt()).isEqualTo(attempt);
            assertThat(executions.retry(lost)).isFalse();
            assertThat(executions.retry(owner)).isTrue();
            assertThat(executions.retry(owner)).isFalse();
            if (attempt < 3) {
                var snapshot = executions.snapshot(id).orElseThrow();
                assertThat(snapshot.status()).isEqualTo(WorkflowStatus.RUNNING);
                assertThat(snapshot.tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                        .containsExactly(RETRY_WAIT, PENDING, PENDING);
                assertThat(jdbc.queryForObject("""
                        SELECT round(extract(epoch FROM next_attempt_at - finished_at))
                        FROM task_attempts WHERE claim_token=?
                        """, Integer.class, owner.token())).isEqualTo(attempt == 1 ? 60 : 90);
                due(id);
            }
        }
        var result = executions.snapshot(id).orElseThrow();
        assertThat(result.status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(result.tasks()).extracting(WorkflowExecution.TaskSnapshot::status)
                .containsExactly(FAILED, SKIPPED, SKIPPED);
        assertThat(result.tasks().getFirst().attemptCount()).isEqualTo(6);
        assertThat(outcomes(id)).containsExactly("LEASE_EXPIRED", "RETRY_SCHEDULED",
                "LEASE_EXPIRED", "RETRY_SCHEDULED", "LEASE_EXPIRED", "RETRIES_EXHAUSTED");
    }

    @Test
    void onlyOneWorkerClaimsADueRetry() throws Exception {
        var id = create(task("payment"));
        var original = claim();
        assertThat(executions.retry(original)).isTrue();
        assertThat(executions.claim("early", 15000, 2)).isEmpty();
        due(id);
        var gate = new CyclicBarrier(2);
        Callable<java.util.Optional<Claim>> race = () -> {
            gate.await(3, SECONDS);
            return executions.claim(UUID.randomUUID().toString(), 15000, 2);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(race);
            var second = pool.submit(race);
            var winners = List.of(first.get(5, SECONDS), second.get(5, SECONDS)).stream()
                    .flatMap(java.util.Optional::stream).toList();
            assertThat(winners).hasSize(1);
            assertThat(executions.complete(original, "late")).isFalse();
            assertThat(executions.complete(winners.getFirst(), null)).isTrue();
        }
        assertThat(outcomes(id)).containsExactly("RETRY_SCHEDULED", "SUCCEEDED");
    }

    @Test
    void concurrentProviderCallsReturnOriginalReceiptAndRejectDifferentAmount() throws Exception {
        String key = UUID.randomUUID() + ":payment";
        var gate = new CyclicBarrier(2);
        Callable<UUID> charge = () -> {
            gate.await(3, SECONDS);
            return payments.charge(key, 1000);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(charge);
            var second = pool.submit(charge);
            assertThat(first.get(5, SECONDS)).isEqualTo(second.get(5, SECONDS));
        }
        assertThatThrownBy(() -> payments.charge(key, 2000))
                .isInstanceOf(SimulatedPaymentProvider.InputMismatchException.class);
        assertThat(jdbc.queryForObject("SELECT sum(amount_cents) FROM simulated_payments WHERE idempotency_key=?",
                Long.class, key)).isEqualTo(1000);
    }

    @Test
    void providerCommitSurvivesLostCompletionAndRecoveredClaimReusesReceipt() {
        var id = create(task("payment"));
        var first = claim();
        String key = first.context().idempotencyKey();
        // Initial transient failure before contacting the provider.
        assertThat(executions.retry(first)).isTrue();
        due(id);
        var interrupted = claim();
        assertThat(interrupted.context().idempotencyKey()).isEqualTo(key);
        // Roll back the surrounding engine transaction. The provider insert must still be visible.
        UUID receipt = transactions.execute(tx -> {
            UUID original = payments.charge(interrupted.context().idempotencyKey(), 1000);
            assertThat(executions.complete(interrupted, null)).isTrue();
            tx.setRollbackOnly();
            return original;
        });
        assertThat(jdbc.queryForObject("SELECT receipt_id FROM simulated_payments WHERE idempotency_key=?",
                UUID.class, key)).isEqualTo(receipt);
        assertThat(executions.snapshot(id).orElseThrow().status()).isEqualTo(WorkflowStatus.RUNNING);
        expire(interrupted);
        var recovered = claim();
        assertThat(recovered.businessAttempt()).isEqualTo(2);
        assertThat(recovered.context().idempotencyKey()).isEqualTo(key);
        assertThat(payments.charge(recovered.context().idempotencyKey(), 1000)).isEqualTo(receipt);
        assertThat(executions.complete(interrupted, "stale")).isFalse();
        assertThat(executions.complete(recovered, null)).isTrue();
        assertThat(outcomes(id)).containsExactly("RETRY_SCHEDULED", "LEASE_EXPIRED", "SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_payments WHERE idempotency_key=?",
                Integer.class, key)).isOne();
    }
}
