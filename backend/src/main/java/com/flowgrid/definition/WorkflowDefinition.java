package com.flowgrid.definition;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

public record WorkflowDefinition(Content content, int version, Instant createdAt) {
    /** Validated before the repository locks the identity to allocate a version. */
    public record Content(String id, String name, List<WorkflowTask> tasks) {
        public Content {
            validateId(id);
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Workflow name must not be blank");
            }
            tasks = List.copyOf(tasks);
            WorkflowGraph.executionLayers(tasks);
            for (var task : tasks) {
                Long timeout = task.timeoutMs();
                if (timeout != null && (timeout < 1 || timeout > WorkflowTask.MAX_TIMEOUT_MS)) {
                    throw new IllegalArgumentException("timeoutMs must be between 1 and "
                            + WorkflowTask.MAX_TIMEOUT_MS + " for task: " + task.id());
                }
                if (task.http() != null) task.http().validate(task.id());
            }
        }

        WorkflowDefinition atVersion(int version) {
            // Match PostgreSQL timestamp precision for identical POST and GET responses.
            return new WorkflowDefinition(this, version, Instant.now().truncatedTo(ChronoUnit.MICROS));
        }
    }

    public WorkflowDefinition {
        Objects.requireNonNull(content, "content");
        if (version < 1) throw new IllegalArgumentException("Version must be positive");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    public WorkflowDefinition(String id, String name, int version, List<WorkflowTask> tasks, Instant createdAt) {
        this(new Content(id, name, tasks), version, createdAt);
    }

    public String id() { return content.id(); }
    public String name() { return content.name(); }
    public List<WorkflowTask> tasks() { return content.tasks(); }

    public static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("Use letters, digits, underscores, hyphens or non-leading dots for workflow IDs");
        }
    }
}
