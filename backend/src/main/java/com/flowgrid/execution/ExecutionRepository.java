package com.flowgrid.execution;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;

interface ExecutionRepository {
    record Claim(UUID executionId, WorkflowTask task, String worker, UUID token, int businessAttempt, int position,
                 long timeoutMillis, Map<String, JsonNode> inputs, String skippedSource) {
        Claim(UUID executionId, WorkflowTask task, String worker, UUID token, int businessAttempt, int position,
              long timeoutMillis) {
            this(executionId, task, worker, token, businessAttempt, position, timeoutMillis, Map.of(), null);
        }

        TaskContext context() {
            return new TaskContext(executionId, task.id(), businessAttempt, inputs);
        }
    }

    UUID create(WorkflowDefinition definition, int capacity);
    UUID create(WorkflowDefinition definition, int capacity, RetryPolicy policy);
    /**
     * A null policy means the engine default, a null input means none, and a null key means always create a run.
     * Repeating a request with its key returns the first run, even when there is no capacity for a new one.
     */
    ExecutionService.Admission admit(WorkflowDefinition definition, int capacity, RetryPolicy policy, JsonNode input, StartKey key);
    Optional<WorkflowExecution.Snapshot> snapshot(UUID id);
    /**
     * Stops new work in a run. Attempts that are already running may finish, so their result is known and can be undone.
     * Cancelling again changes nothing.
     */
    void cancel(UUID id);
    Optional<Claim> claim(String worker, long leaseMillis, int maxClaimsPerAttempt);
    boolean renew(Claim claim, long leaseMillis);
    boolean retry(Claim claim);
    boolean retry(Claim claim, String reason);
    boolean timeout(Claim claim);
    boolean complete(Claim claim, String failure);
    boolean succeed(Claim claim, JsonNode output);
    /** Ends the task without running it. Tasks after it can still run. */
    boolean skip(Claim claim, String reason);
}
