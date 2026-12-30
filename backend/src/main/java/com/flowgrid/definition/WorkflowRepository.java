package com.flowgrid.definition;

import java.util.List;
import java.util.Optional;

public interface WorkflowRepository {
    /** Atomically insert or return false if the ID is already registered. */
    boolean insert(WorkflowDefinition definition);
    /** Append only if the latest stored version is the immediate predecessor. */
    WorkflowDefinition append(WorkflowDefinition.Content content, int expectedBaseVersion);
    List<WorkflowVersionSummary> history(String id, Integer before, int limit);
    Optional<WorkflowDefinition> find(String id, int version);
    List<WorkflowDefinition> findAllByIdAscending();
}
