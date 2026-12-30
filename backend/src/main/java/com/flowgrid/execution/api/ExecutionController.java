package com.flowgrid.execution.api;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.api.PageQuery;
import com.flowgrid.events.AuditHistory;
import com.flowgrid.execution.ExecutionQueries;
import com.flowgrid.execution.WorkflowStatus;
import com.flowgrid.definition.WorkflowDefinitionService;
import com.flowgrid.execution.ExecutionService;
import com.flowgrid.execution.WorkflowExecution;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class ExecutionController {
    private final WorkflowDefinitionService definitions;
    private final ExecutionService executions;
    private final ExecutionQueries queries;
    private final AuditHistory history;

    ExecutionController(WorkflowDefinitionService definitions, ExecutionService executions,
                        AuditHistory history, ExecutionQueries queries) {
        this.queries = queries;
        this.history = history;
        this.definitions = definitions;
        this.executions = executions;
    }

    @PostMapping("/workflows/{id}/versions/{version}/executions")
    ResponseEntity<AcceptedExecution> start(@PathVariable String id, @PathVariable int version) {
        UUID executionId = executions.start(definitions.get(id, version));
        return ResponseEntity.accepted().location(URI.create("/api/v1/executions/" + executionId))
                .body(new AcceptedExecution(executionId));
    }

    @GetMapping("/executions")
    ResponseEntity<List<ExecutionQueries.Summary>> list(@RequestParam MultiValueMap<String, String> params) {
        var page = PageQuery.parse(params, "workflowId", "version", "status");
        Integer version = params.containsKey("version") ? PageQuery.positive(params.getFirst("version"), "version") : null;
        WorkflowStatus status = null;
        if (params.containsKey("status")) {
            try {
                status = WorkflowStatus.valueOf(params.getFirst("status"));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("status must be QUEUED, RUNNING, SUCCEEDED or FAILED");
            }
        }
        var rows = queries.list(params.getFirst("workflowId"), version, status, page.uuidCursor(), page.limit() + 1);
        return page.response(rows, row -> row.executionId().toString());
    }

    @GetMapping("/executions/{executionId}")
    WorkflowExecution.Snapshot get(@PathVariable UUID executionId) {
        return executions.get(executionId);
    }

    @GetMapping("/executions/{executionId}/events")
    ResponseEntity<List<JsonNode>> events(@PathVariable UUID executionId,
                                          @RequestParam MultiValueMap<String, String> params) {
        var page = PageQuery.parse(params);
        var rows = history.events(executionId, page.uuidCursor(), page.limit() + 1);
        return page.response(rows, row -> row.path("eventId").asText());
    }

    record AcceptedExecution(UUID executionId) {}
}
