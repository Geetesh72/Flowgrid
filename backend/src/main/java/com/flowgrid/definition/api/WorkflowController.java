package com.flowgrid.definition.api;

import com.flowgrid.monitoring.TraceScope;
import java.net.URI;
import java.util.List;

import com.flowgrid.api.PageQuery;
import com.flowgrid.definition.WorkflowDefinitionService;
import com.flowgrid.definition.WorkflowVersionSummary;
import org.springframework.util.MultiValueMap;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(WorkflowController.BASE)
public class WorkflowController {
    static final String BASE = "/api/v1/workflows";
    private final WorkflowDefinitionService service;

    private final TraceScope traces;

    public WorkflowController(WorkflowDefinitionService service, TraceScope traces) {
        this.traces = traces;
        this.service = service;
    }

    @PostMapping
    ResponseEntity<WorkflowResponse> register(@RequestBody WorkflowRequest request) {
        var definition = traces.database("workflow.register", () -> service.register(request.id(), request.name(), request.tasks()));
        var location = URI.create(BASE + "/" + definition.id() + "/versions/" + definition.version());
        return ResponseEntity.created(location).body(WorkflowResponse.from(definition));
    }

    @PostMapping("/{id}/versions")
    ResponseEntity<WorkflowResponse> newVersion(@PathVariable String id, @RequestBody VersionRequest request) {
        var definition = traces.database("workflow.append", () -> service.newVersion(id, request.name(), request.tasks(), request.base()));
        var location = URI.create(BASE + "/" + id + "/versions/" + definition.version());
        return ResponseEntity.created(location).body(WorkflowResponse.from(definition));
    }

    @GetMapping("/{id}/versions")
    ResponseEntity<List<WorkflowVersionSummary>> history(@PathVariable String id,
                                                         @RequestParam MultiValueMap<String, String> params) {
        var page = PageQuery.parse(params);
        Integer before = page.cursor() == null ? null : PageQuery.positive(page.cursor(), "cursor");
        return page.response(service.history(id, before, page.limit() + 1), row -> Integer.toString(row.version()));
    }

    @GetMapping("/{id}/versions/{version}")
    WorkflowResponse get(@PathVariable String id, @PathVariable int version) {
        return WorkflowResponse.from(service.get(id, version));
    }

    @GetMapping
    List<WorkflowResponse> list() {
        return service.list().stream().map(WorkflowResponse::from).toList();
    }
}
