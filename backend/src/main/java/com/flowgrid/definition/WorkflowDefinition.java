package com.flowgrid.definition;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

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
            validateInputs(tasks);
        }

        private static void validateInputs(List<WorkflowTask> tasks) {
            var byId = tasks.stream().collect(Collectors.toMap(WorkflowTask::id, task -> task));
            for (var task : tasks) {
                var earlier = new HashSet<String>();
                if (!task.inputs().isEmpty()) {
                    var queue = new ArrayDeque<>(task.dependsOn());
                    while (!queue.isEmpty()) {
                        String id = queue.remove();
                        if (earlier.add(id)) queue.addAll(byId.get(id).dependsOn());
                    }
                }
                task.inputs().forEach((name, input) -> {
                    if (!name.matches(Template.NAME)) {
                        throw new IllegalArgumentException("Input names need a letter, then letters, digits or underscores, in task: " + task.id());
                    }
                    if (input == null || !input.validPath()) {
                        throw new IllegalArgumentException("Input " + name + " needs a path that is empty or starts with / in task: " + task.id());
                    }
                    // Only an earlier task has finished for certain when this one starts.
                    if (input.task() != null && !earlier.contains(input.task())) {
                        throw new IllegalArgumentException("Input " + name + " must come from a task that " + task.id() + " depends on");
                    }
                });
                if (task.when() != null) Rule.validate(task.id(), task.when(), task.inputs().keySet());
                if (task.http() != null) {
                    for (String name : Template.names(task.http())) {
                        if (!task.inputs().containsKey(name)) {
                            throw new IllegalArgumentException("Undefined input {{" + name + "}} in task: " + task.id());
                        }
                    }
                }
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
