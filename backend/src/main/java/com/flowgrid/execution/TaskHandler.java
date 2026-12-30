package com.flowgrid.execution;

import com.flowgrid.definition.WorkflowTask;

@FunctionalInterface
public interface TaskHandler {
    void execute(TaskContext context, WorkflowTask task) throws Exception;
}
