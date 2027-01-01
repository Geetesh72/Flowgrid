package com.flowgrid.definition;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A task and the IDs of tasks that must finish before it can run.
 * A null timeout means the engine default applies when a run starts.
 * A task without an HTTP call is simulated.
 */
public record WorkflowTask(String id, List<String> dependsOn,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Long timeoutMs,
                           @JsonInclude(JsonInclude.Include.NON_NULL) HttpCall http) {
    public static final long MAX_TIMEOUT_MS = 86_400_000;

    public WorkflowTask(String id, List<String> dependsOn) {
        this(id, dependsOn, null, null);
    }

    public WorkflowTask(String id, List<String> dependsOn, Long timeoutMs) {
        this(id, dependsOn, timeoutMs, null);
    }

    public WorkflowTask {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Task ID must not be blank");
        }
        dependsOn = List.copyOf(Objects.requireNonNull(dependsOn, "dependsOn"));
    }
}
