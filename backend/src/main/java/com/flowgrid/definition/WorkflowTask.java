package com.flowgrid.definition;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A task and the IDs of tasks that must finish before it can run.
 * A null timeout means the engine default applies when a run starts.
 * A task without an HTTP call is simulated. A task whose rule, called when, is false is skipped.
 */
public record WorkflowTask(String id, List<String> dependsOn,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Long timeoutMs,
                           @JsonInclude(JsonInclude.Include.NON_NULL) HttpCall http,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, TaskInput> inputs,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String when,
                           @JsonInclude(JsonInclude.Include.NON_NULL) UndoTask undo) {
    public static final long MAX_TIMEOUT_MS = 86_400_000;

    public WorkflowTask(String id, List<String> dependsOn) {
        this(id, dependsOn, null, null, null, null, null);
    }

    public WorkflowTask(String id, List<String> dependsOn, Long timeoutMs) {
        this(id, dependsOn, timeoutMs, null, null, null, null);
    }

    public WorkflowTask(String id, List<String> dependsOn, Long timeoutMs, HttpCall http, Map<String, TaskInput> inputs) {
        this(id, dependsOn, timeoutMs, http, inputs, null, null);
    }

    public WorkflowTask(String id, List<String> dependsOn, Long timeoutMs, HttpCall http, Map<String, TaskInput> inputs, String when) {
        this(id, dependsOn, timeoutMs, http, inputs, when, null);
    }

    public WorkflowTask {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Task ID must not be blank");
        }
        dependsOn = List.copyOf(Objects.requireNonNull(dependsOn, "dependsOn"));
        inputs = inputs == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(inputs));
    }
}
