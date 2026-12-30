package com.flowgrid.execution;

import java.util.UUID;

public record TaskContext(UUID executionId, String taskId, int businessAttempt) {
    public String idempotencyKey() {
        return executionId + ":" + taskId;
    }
}
