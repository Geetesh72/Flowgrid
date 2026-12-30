package com.flowgrid.definition;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Validates a workflow and returns dependency-ordered batches of tasks. */
public final class WorkflowGraph {

    private WorkflowGraph() {}

    public static List<List<String>> executionLayers(List<WorkflowTask> tasks) {
        Objects.requireNonNull(tasks, "tasks");
        if (tasks.isEmpty()) {
            throw new IllegalArgumentException("Workflow must have at least one task");
        }

        Map<String, WorkflowTask> byId = new LinkedHashMap<>();
        Map<String, Integer> indegree = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();

        for (WorkflowTask task : tasks) {
            Objects.requireNonNull(task, "task");
            if (byId.putIfAbsent(task.id(), task) != null) {
                throw new IllegalArgumentException("Duplicate task ID: " + task.id());
            }
            indegree.put(task.id(), 0);
            dependents.put(task.id(), new ArrayList<>());
        }

        for (WorkflowTask task : byId.values()) {
            var seen = new HashSet<String>();
            for (String dependency : task.dependsOn()) {
                if (!byId.containsKey(dependency)) {
                    throw new IllegalArgumentException("Unknown dependency: " + dependency);
                }
                if (!seen.add(dependency)) {
                    throw new IllegalArgumentException("Duplicate dependency: " + dependency);
                }
                dependents.get(dependency).add(task.id());
                indegree.merge(task.id(), 1, Integer::sum);
            }
        }

        var ready = new ArrayDeque<String>();
        indegree.forEach((id, degree) -> {
            if (degree == 0) {
                ready.add(id);
            }
        });

        List<List<String>> layers = new ArrayList<>();
        int processed = 0;
        while (!ready.isEmpty()) {
            int size = ready.size();
            List<String> layer = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                String task = ready.remove();
                layer.add(task);
                processed++;
                for (String dependent : dependents.get(task)) {
                    if (indegree.merge(dependent, -1, Integer::sum) == 0) {
                        ready.add(dependent);
                    }
                }
            }
            layers.add(List.copyOf(layer));
        }

        if (processed != tasks.size()) {
            throw new IllegalArgumentException("Workflow contains a dependency cycle");
        }
        return List.copyOf(layers);
    }
}
