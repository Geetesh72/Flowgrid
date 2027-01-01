package com.flowgrid.execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class WorkflowExecution {
    private WorkflowExecution() {}

    public record Snapshot(UUID executionId, String workflowId, int version, WorkflowStatus status,
                           Instant createdAt, Instant startedAt, Instant finishedAt, String failureReason,
                           List<TaskSnapshot> tasks) {
        public Snapshot { tasks = List.copyOf(tasks); }
    }

    /** undoOf names the task that an undo task reverses, and is null for tasks in the definition. */
    public record TaskSnapshot(String id, TaskStatus status, int attemptCount, int businessAttempt, Instant nextAttemptAt,
                               Instant startedAt,
                               Instant finishedAt, String failureReason, long timeoutMs, String undoOf) {}
}
