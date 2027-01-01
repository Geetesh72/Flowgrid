package com.flowgrid.execution;

import com.flowgrid.definition.WorkflowTask;

/**
 * Runs one attempt on its own thread, which is interrupted when the task times out.
 * Implementations should stop promptly then. One that does not loses its result, but any
 * side effect it still causes may overlap the retry, so use the context's idempotency key.
 */
@FunctionalInterface
public interface TaskHandler {
    void execute(TaskContext context, WorkflowTask task) throws Exception;
}
