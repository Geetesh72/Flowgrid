package com.flowgrid.definition;

import org.junit.jupiter.api.Test;

class WorkflowGraphTest {
    @Test void orderProcessing() { WorkflowGraphChecks.orderProcessingHasParallelBranches(); }
    @Test void independentTasks() { WorkflowGraphChecks.disconnectedTasksAreEligibleTogether(); }
    @Test void missingDependency() { WorkflowGraphChecks.rejectsMissingDependency(); }
    @Test void duplicateTask() { WorkflowGraphChecks.rejectsDuplicateTask(); }
    @Test void duplicateDependency() { WorkflowGraphChecks.rejectsDuplicateDependency(); }
    @Test void cycle() { WorkflowGraphChecks.rejectsCycle(); }
    @Test void selfCycle() { WorkflowGraphChecks.rejectsSelfCycle(); }
    @Test void emptyWorkflow() { WorkflowGraphChecks.rejectsEmptyWorkflow(); }
}
