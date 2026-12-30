package com.flowgrid.definition;

import java.util.List;
import java.util.Objects;

/** A task and the IDs of tasks that must finish before it can run. */
public record WorkflowTask(String id, List<String> dependsOn) {

    public WorkflowTask {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Task ID must not be blank");
        }
        dependsOn = List.copyOf(Objects.requireNonNull(dependsOn, "dependsOn"));
    }
}
