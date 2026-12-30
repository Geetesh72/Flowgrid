package com.flowgrid.definition;

import java.util.List;

/** Also executable directly with Java 21, without Maven dependencies. */
public final class WorkflowGraphChecks {

    public static void main(String[] args) {
        orderProcessingHasParallelBranches();
        disconnectedTasksAreEligibleTogether();
        rejectsMissingDependency();
        rejectsDuplicateTask();
        rejectsDuplicateDependency();
        rejectsCycle();
        rejectsSelfCycle();
        rejectsEmptyWorkflow();
        System.out.println("8 workflow graph checks passed.");
    }

    static void orderProcessingHasParallelBranches() {
        var tasks = List.of(
                task("notification", "payment"),
                task("validate"),
                task("inventory", "validate"),
                task("payment", "inventory"),
                task("invoice", "payment"));
        expect(List.of(List.of("validate"), List.of("inventory"),
                       List.of("payment"), List.of("notification", "invoice")),
                WorkflowGraph.executionLayers(tasks));
    }

    static void disconnectedTasksAreEligibleTogether() {
        expect(List.of(List.of("a", "b"), List.of("c")),
                WorkflowGraph.executionLayers(List.of(task("a"), task("b"), task("c", "a", "b"))));
    }

    static void rejectsMissingDependency() {
        rejects(List.of(task("a", "missing")), "Unknown dependency");
    }

    static void rejectsDuplicateTask() {
        rejects(List.of(task("a"), task("a")), "Duplicate task ID");
    }

    static void rejectsDuplicateDependency() {
        rejects(List.of(task("a"), task("b", "a", "a")), "Duplicate dependency");
    }

    static void rejectsCycle() {
        rejects(List.of(task("a", "b"), task("b", "a")), "dependency cycle");
    }

    static void rejectsSelfCycle() {
        rejects(List.of(task("a", "a")), "dependency cycle");
    }

    static void rejectsEmptyWorkflow() {
        rejects(List.of(), "at least one task");
    }

    private static WorkflowTask task(String id, String... dependsOn) {
        return new WorkflowTask(id, List.of(dependsOn));
    }

    private static void expect(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + " but got " + actual);
        }
    }

    private static void rejects(List<WorkflowTask> tasks, String message) {
        try {
            WorkflowGraph.executionLayers(tasks);
        } catch (IllegalArgumentException exception) {
            if (!exception.getMessage().contains(message)) {
                throw new AssertionError("Unexpected validation failure", exception);
            }
            return;
        }
        throw new AssertionError("Expected invalid workflow to be rejected");
    }
}
