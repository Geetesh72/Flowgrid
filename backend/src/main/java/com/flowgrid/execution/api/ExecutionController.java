package com.flowgrid.execution.api;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.definition.StoredJson;
import com.flowgrid.api.PageQuery;
import com.flowgrid.events.AuditHistory;
import com.flowgrid.execution.ExecutionQueries;
import com.flowgrid.execution.RetryPolicy;
import com.flowgrid.execution.StartKey;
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
    ResponseEntity<AcceptedExecution> start(@PathVariable String id, @PathVariable int version,
                                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                             @RequestBody(required = false) StartRequest options) {
        var definition = definitions.get(id, version);
        var policy = options == null ? null : options.policy();
        var input = options == null ? null : options.checkedInput();
        var admission = executions.start(definition, policy, input, StartKey.of(key, definition, policy, input));
        UUID executionId = admission.executionId();
        var response = ResponseEntity.accepted().location(URI.create("/api/v1/executions/" + executionId));
        if (admission.replayed()) response.header("Idempotent-Replayed", "true");
        return response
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
                throw new IllegalArgumentException("status must be QUEUED, RUNNING, SUCCEEDED, FAILED or CANCELLED");
            }
        }
        var rows = queries.list(params.getFirst("workflowId"), version, status, page.uuidCursor(), page.limit() + 1);
        return page.response(rows, row -> row.executionId().toString());
    }

    @GetMapping("/executions/{executionId}")
    WorkflowExecution.Snapshot get(@PathVariable UUID executionId) {
        return executions.get(executionId);
    }

    @PostMapping("/executions/{executionId}/cancel")
    ResponseEntity<WorkflowExecution.Snapshot> cancel(@PathVariable UUID executionId) {
        return ResponseEntity.accepted().body(executions.cancel(executionId));
    }

    @PostMapping("/executions/{executionId}/retry")
    ResponseEntity<WorkflowExecution.Snapshot> retry(@PathVariable UUID executionId) {
        return ResponseEntity.accepted().body(executions.resume(executionId));
    }

    // Separate from the snapshot, which the dashboard polls, because values can be large.
    @GetMapping("/executions/{executionId}/input")
    Value input(@PathVariable UUID executionId) {
        return new Value(queries.input(executionId));
    }

    @GetMapping("/executions/{executionId}/output")
    Value output(@PathVariable UUID executionId, @RequestParam MultiValueMap<String, String> params) {
        String task = params.getFirst("taskId");
        if (task == null || params.size() != 1) throw new IllegalArgumentException("taskId is required");
        return new Value(queries.output(executionId, task));
    }

    record Value(@JsonRawValue String value) {}

    @GetMapping("/executions/{executionId}/events")
    ResponseEntity<List<JsonNode>> events(@PathVariable UUID executionId,
                                          @RequestParam MultiValueMap<String, String> params) {
        var page = PageQuery.parse(params);
        var rows = history.events(executionId, page.uuidCursor(), page.limit() + 1);
        return page.response(rows, row -> row.path("eventId").asText());
    }

    // Reject partial policies and numeric coercions before applying the domain bounds.
    record StartRequest(JsonNode retryPolicy, JsonNode input) {
        JsonNode checkedInput() {
            if (input != null && (!input.isObject() || !StoredJson.accepts(input))) {
                throw new IllegalArgumentException("input must be a JSON object of at most " + StoredJson.MAX_LENGTH + " characters.");
            }
            return input;
        }

        RetryPolicy policy() {
            if (retryPolicy == null && input != null) return null;
            if (retryPolicy == null || !retryPolicy.isObject() || retryPolicy.size() != 5
                    || !integer("maxAttempts") || !integer("initialDelayMs") || !integer("maxDelayMs")
                    || !retryPolicy.path("multiplier").isNumber() || !retryPolicy.path("jitter").isNumber()) {
                throw new IllegalArgumentException("Supply all five numeric retryPolicy settings.");
            }
            return new RetryPolicy(retryPolicy.get("maxAttempts").intValue(),
                    retryPolicy.get("initialDelayMs").longValue(), retryPolicy.get("multiplier").doubleValue(),
                    retryPolicy.get("maxDelayMs").longValue(), retryPolicy.get("jitter").doubleValue());
        }

        private boolean integer(String key) {
            return retryPolicy.path(key).isIntegralNumber() && retryPolicy.get(key).canConvertToInt();
        }
    }

    @GetMapping("/executions/{executionId}/attempts")
    ResponseEntity<List<ExecutionQueries.Attempt>> attempts(@PathVariable UUID executionId,
                                                           @RequestParam MultiValueMap<String, String> params) {
        var page = PageQuery.parse(params, "taskId");
        String task = params.getFirst("taskId");
        if (task == null) throw new IllegalArgumentException("taskId is required");
        int after = page.cursor() == null ? 0 : PageQuery.positive(page.cursor(), "cursor");
        var rows = queries.attempts(executionId, task, after, page.limit() + 1);
        return page.response(rows, row -> Integer.toString(row.claimNumber()));
    }

    record AcceptedExecution(UUID executionId) {}
}
