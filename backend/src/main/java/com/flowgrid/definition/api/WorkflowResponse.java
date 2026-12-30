package com.flowgrid.definition.api;

import java.time.Instant;
import java.util.List;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;

record WorkflowResponse(String id, String name, int version, List<WorkflowTask> tasks, Instant createdAt) {
    WorkflowResponse {
        tasks = List.copyOf(tasks);
    }

    static WorkflowResponse from(WorkflowDefinition definition) {
        return new WorkflowResponse(definition.id(), definition.name(), definition.version(),
                definition.tasks(), definition.createdAt());
    }
}
