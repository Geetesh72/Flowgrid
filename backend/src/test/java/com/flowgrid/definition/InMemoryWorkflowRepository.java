package com.flowgrid.definition;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;

class InMemoryWorkflowRepository implements WorkflowRepository {
    private final ConcurrentSkipListMap<String, List<WorkflowDefinition>> definitions = new ConcurrentSkipListMap<>();

    @Override
    public boolean insert(WorkflowDefinition definition) {
        return definitions.putIfAbsent(definition.id(), List.of(definition)) == null;
    }

    @Override
    public WorkflowDefinition append(WorkflowDefinition.Content content, int expectedBaseVersion) {
        return definitions.compute(content.id(), (id, versions) -> {
            if (versions == null) throw new WorkflowDefinitionService.WorkflowNotFoundException();
            if (versions.size() != expectedBaseVersion) throw new WorkflowDefinitionService.StaleVersionException();
            var updated = new java.util.ArrayList<>(versions);
            updated.add(content.atVersion(versions.size() + 1));
            return List.copyOf(updated);
        }).getLast();
    }

    @Override
    public List<WorkflowVersionSummary> history(String id, Integer before, int limit) {
        var versions = definitions.get(id);
        if (versions == null) throw new WorkflowDefinitionService.WorkflowNotFoundException();
        if (before != null && before > versions.size()) throw new IllegalArgumentException("Unknown version cursor");
        return versions.reversed().stream().filter(v -> before == null || v.version() < before).limit(limit)
                .map(v -> new WorkflowVersionSummary(id, v.name(), v.version(), v.createdAt(), v.tasks().size()))
                .toList();
    }

    @Override
    public Optional<WorkflowDefinition> find(String id, int version) {
        return definitions.getOrDefault(id, List.of()).stream().filter(v -> v.version() == version).findFirst();
    }

    @Override
    public List<WorkflowDefinition> findAllByIdAscending() {
        return definitions.values().stream().map(List::getLast).toList();
    }
}
