package com.flowgrid;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.events.AuditHistory;
import com.flowgrid.execution.TaskHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Timeout(25)
class DashboardApiTest extends com.flowgrid.AuthenticatedApi {
    private static final String WORKFLOWS = "/api/v1/workflows";
    private static final String RUNS = "/api/v1/executions";
    private static final String NEXT = "X-Next-Cursor";

    @TestConfiguration(proxyBeanMethods = false)
    static class Controls {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Bean @Primary
        TaskHandler handler() {
            return (context, task) -> {
                if (task.id().equals("retry") && context.businessAttempt() == 1) {
                    throw new com.flowgrid.execution.RetryableTaskException("temporary");
                }
                if (task.id().equals("hang")) new CountDownLatch(1).await();
                if (task.id().equals("hold")) {
                    entered.countDown();
                    if (!release.await(12, SECONDS)) throw new TimeoutException();
                }
            };
        }
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuditHistory audit;
    @Autowired Controls controls;

    private ResponseEntity<JsonNode> post(String path, String json) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(json, headers), JsonNode.class);
    }

    private String register(String id, String task) {
        var created = post(WORKFLOWS, """
                {"id":"%s","name":"Original","tasks":[{"id":"%s","dependsOn":[]}]}
                """.formatted(id, task));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return WORKFLOWS + "/" + id + "/versions";
    }

    private String edit(int base) {
        return """
                {"name":"Revision %d","expectedBaseVersion":%d,"tasks":[
                  {"id":"start","dependsOn":[]},{"id":"end","dependsOn":["start"]}]}
                """.formatted(base + 1, base);
    }

    private ResponseEntity<JsonNode> get(String path) {
        var response = http.getForEntity(path, JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response;
    }

    private void problem(ResponseEntity<JsonNode> response, HttpStatus status) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        var body = response.getBody();
        assertThat(body.path("status").asInt()).isEqualTo(status.value());
        assertThat(body.path("title").asText()).isEqualTo(status.getReasonPhrase());
        assertThat(body.path("instance").asText()).startsWith("/api/v1/");
        assertThat(body.path("detail").asText()).isNotBlank();
        assertThat(body.has("trace")).isFalse();
        assertThat(body.has("exception")).isFalse();
    }

    @Test
    void appendLeavesOlderVersionsReadableAndListShowsOnlyLatest() {
        String path = register("history", "old");
        var original = get(path + "/1").getBody();
        var second = post(path, edit(1));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getHeaders().getLocation()).hasToString(path + "/2");
        assertThat(second.getBody().path("version").asInt()).isEqualTo(2);
        assertThat(get(path + "/2").getBody()).isEqualTo(second.getBody());
        problem(post(path, edit(1)), HttpStatus.CONFLICT);
        var third = post(path, edit(2));
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(get(path + "/1").getBody()).isEqualTo(original);
        assertThat(get(path + "/2").getBody()).isEqualTo(second.getBody());
        assertThat(get(WORKFLOWS).getBody()).filteredOn(row -> row.path("id").asText().equals("history"))
                .containsExactly(third.getBody());

        var page = get(path + "?limit=2");
        assertThat(page.getBody().findValuesAsText("version")).containsExactly("3", "2");
        assertThat(page.getBody().at("/0/taskCount").asInt()).isEqualTo(2);
        assertThat(page.getHeaders().getFirst(NEXT)).isEqualTo("2");
        var last = get(path + "?limit=2&cursor=2");
        assertThat(last.getBody().findValuesAsText("version")).containsExactly("1");
        assertThat(last.getHeaders().getFirst(NEXT)).isNull();
        assertThat(get(path + "?cursor=1").getBody().size()).isZero();
        assertThat(get(path + "?limit=3").getHeaders().getFirst(NEXT)).isNull();
    }

    @Test
    void rejectsInvalidGraphsAndBaseVersionsWithoutAllocatingANumber() {
        String path = register("validation", "old");
        String missing = WORKFLOWS + "/unknown/versions";
        problem(post(missing, edit(1)), HttpStatus.NOT_FOUND);
        problem(http.getForEntity(missing, JsonNode.class), HttpStatus.NOT_FOUND);
        for (var base : List.of("0", "-2", "null", "1.5", "\"1\"", "true", "2147483648")) {
            problem(post(path, edit(1).replace("Version\":1", "Version\":" + base)), HttpStatus.BAD_REQUEST);
        }
        for (var invalid : List.of(edit(1).replace("\"expectedBaseVersion\":1,", ""),
                edit(1).replace("Revision 2", " "), edit(1).replace("[]", "[\"end\"]"),
                edit(1).replace("[\"start\"]", "[\"unknown\"]"),
                edit(1).replace("\"end\"", "\"start\""),
                edit(1).replace("\"name\"", "\"id\":\"override\",\"name\""))) {
            problem(post(path, invalid), HttpStatus.BAD_REQUEST);
        }
        problem(post(path, edit(9)), HttpStatus.CONFLICT);
        assertThat(post(path, edit(1)).getBody().path("version").asInt()).isEqualTo(2);
    }

    @Test
    void competingEditsHaveExactlyOneWinner() throws Exception {
        String path = register("race-edit", "old");
        var barrier = new CyclicBarrier(4);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var results = IntStream.range(0, 4).mapToObj(i -> pool.submit(() -> {
                barrier.await(5, SECONDS);
                return post(path, edit(1).replace("Revision 2", "Editor " + i));
            })).toList();
            int created = 0;
            for (var future : results) {
                var response = future.get(10, SECONDS);
                if (response.getStatusCode() == HttpStatus.CREATED) {
                    created++;
                    assertThat(get(path + "/2").getBody()).isEqualTo(response.getBody());
                } else {
                    problem(response, HttpStatus.CONFLICT);
                }
            }
            assertThat(created).isOne();
        }
        assertThat(get(path).getBody().findValuesAsText("version")).containsExactly("2", "1");
    }

    private String start(String path) {
        var result = http.postForEntity(path + "/executions", null, JsonNode.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return result.getHeaders().getLocation().getPath();
    }

    private JsonNode completed(String run) {
        await().atMost(6, SECONDS).until(() -> get(run).getBody().path("status").asText().equals("SUCCEEDED"));
        return get(run).getBody();
    }

    @Test
    void runningAndCompletedExecutionsKeepTheirDefinitionAndTaskGraph() throws Exception {
        String path = register("pin", "hold");
        String first = start(path + "/1");
        try {
            assertThat(controls.entered.await(5, SECONDS)).isTrue();
            assertThat(post(path, edit(1)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            var running = get(RUNS + "?workflowId=pin&version=1&status=RUNNING").getBody();
            assertThat(running.at("/0/workflowName").asText()).isEqualTo("Original");
            assertThat(running.at("/0/executionId").asText()).isEqualTo(first.substring(RUNS.length() + 1));
            assertThat(get(first).getBody().at("/tasks/0/id").asText()).isEqualTo("hold");
        } finally {
            controls.release.countDown();
        }
        var v1 = completed(first);
        assertThat(v1.path("version").asInt()).isOne();
        assertThat(v1.path("tasks").findValuesAsText("id")).containsExactly("hold");
        var v2 = completed(start(path + "/2"));
        assertThat(v2.path("tasks").findValuesAsText("id")).containsExactly("start", "end");
        assertThat(post(path, edit(2)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(get(first).getBody()).isEqualTo(v1);
        assertThat(completed(start(path + "/1")).path("version").asInt()).isOne();
        var summaries = get(RUNS + "?workflowId=pin&status=SUCCEEDED").getBody();
        assertThat(summaries.findValuesAsText("workflowName")).containsExactlyInAnyOrder("Original", "Revision 2", "Original");
    }

    @Test
    void executionCursorBreaksTiesAndFiltersAreAppliedBeforeLimiting() {
        String path = register("tied", "old");
        post(path, edit(1));
        for (int i = 1; i <= 26; i++) {
            jdbc.update("""
                    INSERT INTO workflow_executions(tenant_id,id,workflow_id,version,status,created_at,started_at,finished_at)
                    VALUES ('demo-north',?,'tied',?,?,'2025-01-01T00:00:00Z','2025-01-01T00:00:00Z','2025-01-01T00:00:01Z')
                    """, new UUID(0, i), i == 26 ? 2 : 1, i == 25 ? "FAILED" : "SUCCEEDED");
        }
        String query = RUNS + "?workflowId=tied";
        var page = get(query);
        assertThat(page.getBody().size()).isEqualTo(25);
        assertThat(page.getBody().at("/0/executionId").asText()).isEqualTo(new UUID(0, 26).toString());
        assertThat(page.getHeaders().getFirst(NEXT)).isEqualTo(new UUID(0, 2).toString());
        var last = get(query + "&cursor=" + page.getHeaders().getFirst(NEXT));
        assertThat(last.getBody().findValuesAsText("executionId")).containsExactly(new UUID(0, 1).toString());
        assertThat(last.getHeaders().getFirst(NEXT)).isNull();
        var filtered = get(query + "&status=SUCCEEDED&version=1&limit=1");
        assertThat(filtered.getBody().at("/0/executionId").asText()).isEqualTo(new UUID(0, 24).toString());
        assertThat(filtered.getBody().at("/0/tasks").isMissingNode()).isTrue();
        assertThat(get(query + "&version=2&status=FAILED").getBody().size()).isZero();
        assertThat(get(query + "&limit=100").getBody().size()).isEqualTo(26);
        assertThat(get(RUNS + "?workflowId=absent").getBody().size()).isZero();
        problem(http.getForEntity(query + "&version=1&cursor=" + new UUID(0, 26), JsonNode.class), HttpStatus.BAD_REQUEST);
    }

    @Test
    void auditReadsOnlyDeliveredRecordsAndPaginatesInOccurrenceOrder() {
        String path = register("audit-pages", "old");
        String run = start(path + "/1");
        var snapshot = completed(run);
        String id = snapshot.path("executionId").asText();
        assertThat(get(run + "/events").getBody().size()).isZero();
        List<String> payloads = jdbc.queryForList("""
                SELECT payload::text FROM outbox_events WHERE execution_id=? ORDER BY occurred_at DESC,event_id DESC
                """, String.class, UUID.fromString(id));
        assertThat(payloads).hasSize(3);
        for (int i = 0; i < payloads.size(); i++) {
            audit.record(id, payloads.get(i).getBytes(StandardCharsets.UTF_8), "test", 0, i);
        }
        var page = get(run + "/events?limit=2");
        assertThat(page.getBody().findValuesAsText("eventType")).containsExactly("WORKFLOW_STARTED", "TASK_SUCCEEDED");
        String cursor = page.getHeaders().getFirst(NEXT);
        assertThat(cursor).isEqualTo(page.getBody().at("/1/eventId").asText());
        var last = get(run + "/events?cursor=" + cursor);
        assertThat(last.getBody().findValuesAsText("eventType")).containsExactly("WORKFLOW_SUCCEEDED");
        assertThat(last.getHeaders().getFirst(NEXT)).isNull();
        var other = start(path + "/1");
        problem(http.getForEntity(other + "/events?cursor=" + cursor, JsonNode.class), HttpStatus.BAD_REQUEST);
        assertThat(get(run).getBody()).isEqualTo(snapshot);
    }

    @Test
    void rejectsMalformedQueriesAndUnknownCursors() {
        String path = register("bad-query", "old");
        String run = start(path + "/1");
        for (var endpoint : List.of(path, RUNS, run + "/events")) {
            for (var query : List.of("limit=0", "limit=101", "limit=x", "cursor=", "cursor=bad",
                    "limit=1&limit=2", "unknown=true", "cursor=" + UUID.randomUUID())) {
                problem(http.getForEntity(endpoint + "?" + query, JsonNode.class), HttpStatus.BAD_REQUEST);
            }
        }
        for (var query : List.of("status=done", "status=RETRY_WAIT", "workflowId=bad!", "version=-1", "version=")) {
            problem(http.getForEntity(RUNS + "?" + query, JsonNode.class), HttpStatus.BAD_REQUEST);
        }
        problem(http.getForEntity(path + "?cursor=2", JsonNode.class), HttpStatus.BAD_REQUEST);
    }

    @Test
    void runPolicyAndPagedAttemptHistory() {
        String start = register("policy", "retry") + "/1/executions";
        String policy = """
                {"retryPolicy":{"maxAttempts":2,"initialDelayMs":10,"maxDelayMs":20,"multiplier":1.5,"jitter":0}}
                """;
        problem(post(start, policy.replace(":2,", ":0,")), HttpStatus.BAD_REQUEST);
        problem(post(start, policy.replace(":2,", ":1.5,")), HttpStatus.BAD_REQUEST);
        problem(post(start, "{}"), HttpStatus.BAD_REQUEST);
        var response = post(start, policy);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String path = response.getHeaders().getLocation().toString();
        await().atMost(5, SECONDS).until(() -> get(path).getBody().path("status").asText().equals("SUCCEEDED"));
        String attempts = path + "/attempts?taskId=retry&limit=1";
        var first = get(attempts);
        assertThat(first.getHeaders().getFirst(NEXT)).isEqualTo("1");
        assertThat(first.getBody().at("/0/outcome").asText()).isEqualTo("RETRY_SCHEDULED");
        assertThat(first.getBody().get(0).size()).isEqualTo(8);
        var last = get(attempts + "&cursor=1");
        assertThat(last.getHeaders().getFirst(NEXT)).isNull();
        assertThat(last.getBody().at("/0/businessAttempt").asInt()).isEqualTo(2);
        assertThat(last.getBody().at("/0/outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT retry_limit FROM workflow_executions WHERE id=?",
                Integer.class, UUID.fromString(response.getBody().path("executionId").asText()))).isEqualTo(2);
        problem(http.getForEntity(path + "/attempts", JsonNode.class), HttpStatus.BAD_REQUEST);
        problem(http.getForEntity(RUNS + "/" + UUID.randomUUID() + "/attempts?taskId=a",
                JsonNode.class), HttpStatus.NOT_FOUND);
    }

    @Test
    void taskTimeoutIsValidatedStoredAndEnforced() {
        String body = """
                {"id":"limits","name":"Limits","tasks":[
                  {"id":"hang","dependsOn":[],"timeoutMs":100},{"id":"after","dependsOn":["hang"]}]}
                """;
        for (var invalid : List.of("0", "-1", "1.5", "\"100\"", "true", "86400001")) {
            problem(post(WORKFLOWS, body.replace(":100}", ":" + invalid + "}")), HttpStatus.BAD_REQUEST);
        }
        var created = post(WORKFLOWS, body);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var tasks = created.getBody().path("tasks");
        assertThat(tasks.at("/0/timeoutMs").asLong()).isEqualTo(100);
        assertThat(tasks.get(1).has("timeoutMs")).isFalse();

        var run = post(WORKFLOWS + "/limits/versions/1/executions", """
                {"retryPolicy":{"maxAttempts":2,"initialDelayMs":10,"maxDelayMs":20,"multiplier":1,"jitter":0}}
                """).getHeaders().getLocation().toString();
        await().atMost(5, SECONDS).until(() -> get(run).getBody().path("status").asText().equals("FAILED"));
        var snapshot = get(run).getBody().path("tasks");
        assertThat(snapshot.at("/0/failureReason").asText()).contains("Timed out after 100 ms");
        assertThat(snapshot.at("/1/status").asText()).isEqualTo("SKIPPED");
        assertThat(snapshot.at("/1/timeoutMs").asLong()).isEqualTo(30000);
        assertThat(get(run + "/attempts?taskId=hang").getBody().findValuesAsText("outcome"))
                .containsExactly("TIMED_OUT", "TIMED_OUT");
    }
}
