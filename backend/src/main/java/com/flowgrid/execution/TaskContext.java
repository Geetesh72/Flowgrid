package com.flowgrid.execution;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/** Inputs that could not be found are absent from the map. */
public record TaskContext(UUID executionId, String taskId, int businessAttempt, Map<String, JsonNode> inputs) {
    public TaskContext(UUID executionId, String taskId, int businessAttempt) {
        this(executionId, taskId, businessAttempt, Map.of());
    }

    public String idempotencyKey() {
        return executionId + ":" + taskId;
    }
}
