package com.flowgrid.execution;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/** The engine only runs a handler when every named input was found. */
public record TaskContext(UUID executionId, String taskId, int businessAttempt, Map<String, JsonNode> inputs) {
    public TaskContext(UUID executionId, String taskId, int businessAttempt) {
        this(executionId, taskId, businessAttempt, Map.of());
    }

    public String idempotencyKey() {
        return executionId + ":" + taskId;
    }
}
