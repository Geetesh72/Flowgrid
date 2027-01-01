package com.flowgrid.execution;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.databind.JsonNode;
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
        server.start();
        registry.add("flowgrid.http.allowed-hosts", () -> "127.0.0.1:" + server.getAddress().getPort()
                + ", 127.0.0.1:" + silent.getLocalPort());
    }

    @AfterAll
    static void stop() throws IOException {
        server.stop(0);
        silent.close();
    }

    @Autowired TestRestTemplate http;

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
