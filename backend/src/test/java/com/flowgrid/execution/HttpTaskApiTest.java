package com.flowgrid.execution;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** HTTP tasks from the public API through the real engine and handler to a real server. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Timeout(25)
class HttpTaskApiTest extends com.flowgrid.AuthenticatedApi {
    private static final String WORKFLOWS = "/api/v1/workflows";
    private static final List<String> KEYS = new CopyOnWriteArrayList<>();
    private static final List<String> BODIES = new CopyOnWriteArrayList<>();
    private static final List<String> ORDERS = new CopyOnWriteArrayList<>();
    private static final List<String> SAGA = new CopyOnWriteArrayList<>();
    private static final List<String> FLAKY = new CopyOnWriteArrayList<>();
    private static final AtomicInteger REVIEWS = new AtomicInteger();
    private static HttpServer server;
    private static ServerSocket silent;

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) throws IOException {
        var loopback = InetAddress.getLoopbackAddress();
        silent = new ServerSocket(0, 5, loopback);
        server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        server.createContext("/charge", exchange -> {
            KEYS.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            BODIES.add(new String(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(KEYS.size() == 1 ? 503 : 200, -1);
            exchange.close();
        });
        server.createContext("/orders", exchange -> {
            ORDERS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath() + " "
                    + new String(exchange.getRequestBody().readAllBytes()));
            reply(exchange, "{\"receipt\":{\"id\":\"r 1\",\"total\":12.5}}");
        });
        server.createContext("/saga", exchange -> {
            SAGA.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            reply(exchange, "{\"id\":\"o 1\"}");
        });
        server.createContext("/flaky", exchange -> {
            FLAKY.add(new String(exchange.getRequestBody().readAllBytes()) + " " + exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            exchange.sendResponseHeaders(FLAKY.size() == 1 ? 404 : 200, -1);
            exchange.close();
        });
        server.createContext("/review", exchange -> {
            REVIEWS.incrementAndGet();
            reply(exchange, "{\"ok\":true}");
        });
        server.createContext("/plain", exchange -> reply(exchange, "it worked"));
        server.createContext("/nul", exchange -> reply(exchange, "{\"id\":\"\\u0000\"}"));
        server.createContext("/surrogate", exchange -> reply(exchange, "{\"id\":\"\\ud800\"}"));
        server.createContext("/large", exchange -> reply(exchange, "\"" + "a".repeat(70_000) + "\""));
        server.start();
        registry.add("flowgrid.http.allowed-hosts", () -> "127.0.0.1:" + server.getAddress().getPort()
                + ", 127.0.0.1:" + silent.getLocalPort());
    }

    private static void reply(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (exchange) {
            exchange.getResponseBody().write(bytes);
        }
    }

    @AfterAll
    static void stop() throws IOException {
        server.stop(0);
        silent.close();
    }

    @Autowired TestRestTemplate http;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired SimulatedPaymentProvider payments;

    private ResponseEntity<JsonNode> post(String path, String json) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(json, headers), JsonNode.class);
    }

    private String definition(String id, String call) {
        return """
                {"id":"%s","name":"Calls","tasks":[
                  {"id":"first","dependsOn":[]},
                  {"id":"call","dependsOn":["first"],"timeoutMs":1000,"http":%s}]}
                """.formatted(id, call);
    }

    private JsonNode run(String id, String call, String status) {
        var created = post(WORKFLOWS, definition(id, call));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var run = post(WORKFLOWS + "/" + id + "/versions/1/executions", """
                {"retryPolicy":{"maxAttempts":2,"initialDelayMs":10,"maxDelayMs":20,"multiplier":1,"jitter":0}}
                """).getHeaders().getLocation().toString();
        await().atMost(8, SECONDS).until(() -> http.getForObject(run, JsonNode.class).path("status").asText().equals(status));
        return http.getForObject(run + "/attempts?taskId=call", JsonNode.class);
    }

    @Test
    void retriesAnUnavailableServiceWithTheSameKeyAndBody() {
        var attempts = run("charge", """
                {"method":"POST","url":"http://127.0.0.1:%d/charge","body":{"amount":1000}}
                """.formatted(server.getAddress().getPort()), "SUCCEEDED");
        assertThat(attempts.findValuesAsText("outcome")).containsExactly("RETRY_SCHEDULED", "SUCCEEDED");
        assertThat(attempts.at("/0/failureReason").asText()).isEqualTo("HTTP 503");
        assertThat(KEYS).hasSize(2);
        assertThat(KEYS.get(0)).endsWith(":call").isEqualTo(KEYS.get(1));
        assertThat(BODIES).containsExactly("{\"amount\":1000}", "{\"amount\":1000}");
    }

    @Test
    void timeoutClosesTheConnectionToASilentServer() throws Exception {
        var closed = CompletableFuture.supplyAsync(() -> {
            try (var connection = silent.accept()) {
                connection.setSoTimeout(6000);
                while (connection.getInputStream().read() != -1) { } // ends only when the client hangs up
                return true;
            } catch (IOException reset) {
                return !(reset instanceof java.net.SocketTimeoutException);
            }
        });
        var attempts = run("silent", """
                {"method":"GET","url":"http://127.0.0.1:%d/"}
                """.formatted(silent.getLocalPort()), "FAILED");
        assertThat(attempts.findValuesAsText("outcome")).containsExactly("TIMED_OUT", "TIMED_OUT");
        assertThat(closed.get(3, SECONDS)).isTrue();
    }

    @Test
    void internalAddressFailsWithoutRetry() {
        var attempts = run("metadata", """
                {"method":"GET","url":"http://169.254.169.254/latest/meta-data/"}
                """, "FAILED");
        assertThat(attempts.findValuesAsText("outcome")).containsExactly("PERMANENT_FAILURE");
        assertThat(attempts.at("/0/failureReason").asText()).isEqualTo("Address not allowed");
    }

    private String start(String id, String tasks, String options, String status) {
        var created = post(WORKFLOWS, "{\"id\":\"" + id + "\",\"name\":\"Data\",\"tasks\":" + tasks + "}");
        assertThat(created.getStatusCode()).as(String.valueOf(created.getBody())).isEqualTo(HttpStatus.CREATED);
        var run = post(WORKFLOWS + "/" + id + "/versions/1/executions", options).getHeaders().getLocation().toString();
        await().atMost(8, SECONDS).until(() -> http.getForObject(run, JsonNode.class).path("status").asText().equals(status));
        return run;
    }

    private JsonNode value(String path) {
        var response = http.getForEntity(path, JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().path("value");
    }

    @Test
    void runInputAndTaskOutputFlowIntoLaterRequests() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        var run = start("flow", """
                [{"id":"payment","dependsOn":[]},
                 {"id":"create","dependsOn":["payment"],"inputs":{"amount":{"path":"/order/amount"},
                    "payment":{"task":"payment","path":"/receiptId"}},
                  "http":{"method":"POST","url":"%1$s/orders","body":{"amount":"{{amount}}","payment":"{{payment}}"}}},
                 {"id":"wait","dependsOn":["create"]},
                 {"id":"fetch","dependsOn":["wait"],"inputs":{"order":{"path":"/order/id"},
                    "receipt":{"task":"create","path":"/receipt/id"}},
                  "http":{"method":"GET","url":"%1$s/orders/{{order}}/{{receipt}}"}}]
                """.formatted(base), "{\"input\":{\"order\":{\"id\":\"a/../b\",\"amount\":1000}}}", "SUCCEEDED");
        String payment = value(run + "/output?taskId=payment").path("receiptId").asText();
        assertThat(payment).isNotBlank();
        assertThat(ORDERS).hasSize(2);
        assertThat(ORDERS.get(0)).startsWith("POST /orders ").contains("\"amount\":1000").contains("\"payment\":\"" + payment + "\"");
        assertThat(ORDERS.get(1)).isEqualTo("GET /orders/a%2F..%2Fb/r%201 ");
        assertThat(value(run + "/output?taskId=create").at("/receipt/total").asDouble()).isEqualTo(12.5);
        assertThat(value(run + "/output?taskId=wait").isNull()).isTrue();
        assertThat(value(run + "/input").at("/order/amount").asInt()).isEqualTo(1000);
        for (var path : List.of("/output?taskId=unknown", "/output")) {
            assertThat(http.getForEntity(run + path, JsonNode.class).getStatusCode().is4xxClientError()).isTrue();
        }
    }

    @Test
    void unusableResponsesSucceedWithoutAnOutputAndTheirReadersFail() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        for (var path : List.of("plain", "nul", "surrogate", "large")) {
            var run = start("out-" + path, """
                    [{"id":"call","dependsOn":[],"http":{"method":"GET","url":"%s/%s"}},
                     {"id":"reader","dependsOn":["call"],"inputs":{"id":{"task":"call","path":"/id"}}}]
                    """.formatted(base, path), null, "FAILED");
            var tasks = http.getForObject(run, JsonNode.class).path("tasks");
            assertThat(tasks.at("/0/status").asText()).as(path).isEqualTo("SUCCEEDED");
            assertThat(tasks.at("/0/attemptCount").asInt()).isOne();
            assertThat(tasks.at("/1/failureReason").asText()).isEqualTo("Input id was not found");
            assertThat(value(run + "/output?taskId=call").isNull()).isTrue();
            assertThat(value(run + "/input").isNull()).isTrue();
        }
    }

    private List<String> statuses(String run) {
        return http.getForObject(run, JsonNode.class).path("tasks").findValuesAsText("status");
    }

    @Test
    void rulesChooseABranchAndTheBranchesJoinAgain() {
        String target = "http://127.0.0.1:" + server.getAddress().getPort() + "/review";
        String tasks = """
                [{"id":"payment","dependsOn":[]},
                 {"id":"review","dependsOn":["payment"],"inputs":{"amount":{"path":"/amount"}},"when":"amount > 10000",
                  "http":{"method":"POST","url":"%s"}},
                 {"id":"approve","dependsOn":["payment"],"inputs":{"amount":{"path":"/amount"}},"when":"amount <= 10000"},
                 {"id":"report","dependsOn":["review"],"inputs":{"result":{"task":"review","path":"/ok"}}},
                 {"id":"ship","dependsOn":["review","approve"]}]
                """.formatted(target);
        var small = start("branch-small", tasks, "{\"input\":{\"amount\":500}}", "SUCCEEDED");
        assertThat(statuses(small)).containsExactly("SUCCEEDED", "SKIPPED", "SUCCEEDED", "SKIPPED", "SUCCEEDED");
        assertThat(REVIEWS).hasValue(0);
        var snapshot = http.getForObject(small, JsonNode.class);
        assertThat(snapshot.path("failureReason").isNull()).isTrue();
        assertThat(snapshot.at("/tasks/1/failureReason").asText()).isEqualTo("Rule was false: amount > 10000");
        assertThat(snapshot.at("/tasks/3/failureReason").asText()).isEqualTo("Needs output of skipped task: review");
        var attempts = http.getForObject(small + "/attempts?taskId=review", JsonNode.class);
        assertThat(attempts.findValuesAsText("outcome")).containsExactly("SKIPPED");

        var large = start("branch-large", tasks, "{\"input\":{\"amount\":20000}}", "SUCCEEDED");
        assertThat(statuses(large)).containsExactly("SUCCEEDED", "SUCCEEDED", "SKIPPED", "SUCCEEDED", "SUCCEEDED");
        assertThat(REVIEWS).hasValue(1);
    }

    @Test
    void runCanEndWithASkipAndAnUnusableValueFailsWithoutRetry() {
        String tasks = """
                [{"id":"only","dependsOn":[],"inputs":{"amount":{"path":"/amount"}},"when":"amount > 10000"},
                 {"id":"after","dependsOn":["only"],"inputs":{"amount":{"path":"/amount"}},"when":"amount > 10000"}]
                """;
        assertThat(statuses(start("skip-all", tasks, "{\"input\":{\"amount\":1}}", "SUCCEEDED"))).containsExactly("SKIPPED", "SKIPPED");
        var text = start("skip-text", tasks, "{\"input\":{\"amount\":\"a lot\"}}", "FAILED");
        var failed = http.getForObject(text, JsonNode.class).at("/tasks/0");
        assertThat(failed.path("failureReason").asText()).isEqualTo("Rule has no answer for these inputs: amount > 10000");
        assertThat(failed.path("attemptCount").asInt()).isOne();
        assertThat(statuses(text)).containsExactly("FAILED", "SKIPPED");
        var missing = start("skip-missing", tasks, null, "FAILED");
        assertThat(http.getForObject(missing, JsonNode.class).at("/tasks/0/failureReason").asText()).isEqualTo("Input amount was not found");
    }

    @Test
    void invalidRuleIsRejectedAndValidRuleIsReturned() {
        String task = "{\"id\":\"%s\",\"name\":\"R\",\"tasks\":[{\"id\":\"a\",\"dependsOn\":[],\"inputs\":{\"amount\":{\"path\":\"/amount\"}},\"when\":\"%s\"}]}";
        var invalid = post(WORKFLOWS, task.formatted("rule-bad", "amuont > 1"));
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalid.getBody().path("detail").asText()).contains("amuont");
        assertThat(post(WORKFLOWS, task.formatted("rule-good", "amount > 1")).getBody().at("/tasks/0/when").asText()).isEqualTo("amount > 1");
    }

    @Test
    void failedRunRefundsThePaymentAndCallsTheUndoRequest() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        var run = start("saga", """
                [{"id":"payment","dependsOn":[],"undo":{}},
                 {"id":"order","dependsOn":["payment"],"http":{"method":"POST","url":"%1$s/saga"},
                  "undo":{"inputs":{"id":{"task":"order","path":"/id"}},"http":{"method":"DELETE","url":"%1$s/saga/{{id}}"}}},
                 {"id":"ship","dependsOn":["order"],"http":{"method":"GET","url":"%1$s/missing"}}]
                """.formatted(base), null, "FAILED");
        assertThat(SAGA).containsExactly("POST /saga", "DELETE /saga/o%201");
        var tasks = http.getForObject(run, JsonNode.class).path("tasks");
        assertThat(tasks.findValuesAsText("id")).containsExactly("payment", "order", "ship", "undo:payment", "undo:order");
        assertThat(tasks.findValuesAsText("status")).containsExactly("SUCCEEDED", "SUCCEEDED", "FAILED", "SUCCEEDED", "SUCCEEDED");
        assertThat(value(run + "/output?taskId=undo:payment").path("refundedReceiptId").asText())
                .isEqualTo(value(run + "/output?taskId=payment").path("receiptId").asText());
        String key = run.substring(run.lastIndexOf('/') + 1) + ":payment";
        var refunded = jdbc.queryForObject("SELECT refunded_at FROM simulated_payments WHERE idempotency_key=?", java.sql.Timestamp.class, key);
        assertThat(refunded).isNotNull();
        assertThat(payments.refund(key)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT refunded_at FROM simulated_payments WHERE idempotency_key=?", java.sql.Timestamp.class, key)).isEqualTo(refunded);
    }

    @Test
    void runIsCancelledThroughTheApiAndItsPaymentRefunded() {
        post(WORKFLOWS, """
                {"id":"cancel","name":"Cancel","tasks":[{"id":"payment","dependsOn":[],"undo":{}},
                 {"id":"wait","dependsOn":["payment"],"timeoutMs":1500,"http":{"method":"GET","url":"http://127.0.0.1:%d/"}},
                 {"id":"never","dependsOn":["wait"]}]}
                """.formatted(silent.getLocalPort()));
        var run = post(WORKFLOWS + "/cancel/versions/1/executions", null).getHeaders().getLocation().toString();
        await().atMost(5, SECONDS).until(() -> statuses(run).get(1).equals("RUNNING"));
        var response = post(run + "/cancel", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody().path("status").asText()).isEqualTo("RUNNING");
        await().atMost(6, SECONDS).until(() -> http.getForObject(run, JsonNode.class).path("status").asText().equals("CANCELLED"));
        assertThat(statuses(run)).containsExactly("SUCCEEDED", "FAILED", "SKIPPED", "SUCCEEDED");
        assertThat(value(run + "/output?taskId=undo:payment").has("refundedReceiptId")).isTrue();
        assertThat(post(run + "/cancel", null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(http.getForObject("/api/v1/executions?status=CANCELLED", JsonNode.class).findValuesAsText("workflowId")).contains("cancel");

        var finished = start("finished", "[{\"id\":\"one\",\"dependsOn\":[]}]", null, "SUCCEEDED");
        assertThat(post(finished + "/cancel", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void failedRunContinuesWithTheSavedOutputOnceTheServiceIsBack() {
        var run = start("resume", """
                [{"id":"payment","dependsOn":[]},
                 {"id":"book","dependsOn":["payment"],"inputs":{"receipt":{"task":"payment","path":"/receiptId"}},
                  "http":{"method":"POST","url":"http://127.0.0.1:%d/flaky","body":"{{receipt}}"}}]
                """.formatted(server.getAddress().getPort()), null, "FAILED");
        var response = post(run + "/retry", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        await().atMost(5, SECONDS).until(() -> http.getForObject(run, JsonNode.class).path("status").asText().equals("SUCCEEDED"));
        assertThat(http.getForObject(run, JsonNode.class).at("/tasks/0/attemptCount").asInt()).isOne();
        String receipt = value(run + "/output?taskId=payment").path("receiptId").asText();
        // Same body and same key, so the service can still recognise a repeat.
        assertThat(FLAKY).hasSize(2).containsOnly("\"" + receipt + "\" " + run.substring(run.lastIndexOf('/') + 1) + ":book");
        assertThat(post(run + "/retry", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void repeatedStartReturnsTheFirstRun() {
        post(WORKFLOWS, "{\"id\":\"keyed\",\"name\":\"Data\",\"tasks\":[{\"id\":\"one\",\"dependsOn\":[]}]}");
        var first = startKeyed("order-1", "{\"input\":{\"a\":1,\"b\":2}}");
        var repeat = startKeyed("order-1", "{\"input\":{\"b\":2,\"a\":1}}");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(first.getHeaders().containsKey("Idempotent-Replayed")).isFalse();
        assertThat(repeat.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(repeat.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(repeat.getHeaders().getLocation()).isEqualTo(first.getHeaders().getLocation());
        assertThat(repeat.getBody()).isEqualTo(first.getBody());
        assertThat(startKeyed("order-1", "{\"input\":{\"a\":9}}").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(startKeyed("has space", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(startKeyed("order-2", null).getBody()).isNotEqualTo(first.getBody());
        assertThat(http.getForObject("/api/v1/executions?workflowId=keyed", JsonNode.class)).hasSize(2);
    }

    private ResponseEntity<JsonNode> startKeyed(String key, String body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        return http.postForEntity(WORKFLOWS + "/keyed/versions/1/executions", new HttpEntity<>(body, headers), JsonNode.class);
    }

    @Test
    void runInputMustBeAStorableObject() {
        post(WORKFLOWS, "{\"id\":\"checked\",\"name\":\"Data\",\"tasks\":[{\"id\":\"one\",\"dependsOn\":[]}]}");
        for (var invalid : List.of("[]", "1", "null", "{\"a\":\"\\u0000\"}", "{\"a\":\"" + "a".repeat(65_536) + "\"}")) {
            assertThat(post(WORKFLOWS + "/checked/versions/1/executions", "{\"input\":" + invalid + "}").getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void definitionsAreValidatedAndReturnedUnchanged() {
        for (var invalid : List.of("{}", "{\"method\":\"GET\"}", "{\"method\":\"TRACE\",\"url\":\"https://example.com\"}",
                "{\"method\":\"GET\",\"url\":\"file:///etc/passwd\"}", "{\"method\":\"GET\",\"url\":\"/relative\"}",
                "{\"method\":\"GET\",\"url\":\"http://127.1/\"}",
                "{\"method\":\"GET\",\"url\":\"https://user:secret@example.com\"}",
                "{\"method\":\"GET\",\"url\":\"https://example.com/a b\"}",
                "{\"method\":\"GET\",\"url\":\"https://example.com\",\"body\":{}}",
                "{\"method\":\"GET\",\"url\":\"https://example.com\",\"headers\":{}}")) {
            var response = post(WORKFLOWS, definition("invalid", invalid));
            assertThat(response.getStatusCode()).as(invalid).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().path("detail").asText()).doesNotContain("secret");
        }
        var created = post(WORKFLOWS, definition("valid",
                "{\"method\":\"PUT\",\"url\":\"https://example.com/a?b=c\",\"body\":[1,\"two\"]}")).getBody();
        assertThat(created.at("/tasks/1/http").toString())
                .isEqualTo("{\"method\":\"PUT\",\"url\":\"https://example.com/a?b=c\",\"body\":[1,\"two\"]}");
        assertThat(created.at("/tasks/0").has("http")).isFalse();
        assertThat(http.getForObject(WORKFLOWS + "/valid/versions/1", JsonNode.class)).isEqualTo(created);
    }
}
