package com.flowgrid.definition;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class WorkflowDefinitionService {
    private final WorkflowRepository repository;

    public WorkflowDefinitionService(WorkflowRepository repository) {
        this.repository = repository;
    }

    public WorkflowDefinition register(String id, String name, List<WorkflowTask> tasks) {
        var definition = new WorkflowDefinition.Content(id, name, tasks).atVersion(1);
        if (!repository.insert(definition)) {
            throw new DuplicateWorkflowException();
        }
        return definition;
    }

    public WorkflowDefinition newVersion(String id, String name, List<WorkflowTask> tasks, int expectedBaseVersion) {
        if (expectedBaseVersion < 1) throw new IllegalArgumentException("expectedBaseVersion must be positive");
        return repository.append(new WorkflowDefinition.Content(id, name, tasks), expectedBaseVersion);
    }

    public List<WorkflowVersionSummary> history(String id, Integer before, int limit) {
        WorkflowDefinition.validateId(id);
        return repository.history(id, before, limit);
    }

    public WorkflowDefinition get(String id, int version) {
        WorkflowDefinition.validateId(id);
        if (version < 1) {
            throw new IllegalArgumentException("Version must be positive");
        }
        return repository.find(id, version).orElseThrow(WorkflowNotFoundException::new);
    }

    public List<WorkflowDefinition> list() {
        return repository.findAllByIdAscending();
    }

    public static class StaleVersionException extends RuntimeException {}
    public static class DuplicateWorkflowException extends RuntimeException {}
    public static class WorkflowNotFoundException extends RuntimeException {}
}
