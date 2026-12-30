package com.flowgrid.definition.api;

import java.util.List;

import com.flowgrid.definition.WorkflowTask;

record WorkflowRequest(String id, String name, List<WorkflowTask> tasks) {
    WorkflowRequest {
        tasks = List.copyOf(tasks);
    }
}
