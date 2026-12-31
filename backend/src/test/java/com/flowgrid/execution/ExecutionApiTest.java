package com.flowgrid.execution;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"flowgrid.execution.workers=1", "flowgrid.execution.max-active=1"})
@Timeout(15)
class ExecutionApiTest extends com.flowgrid.AuthenticatedApi {
    private static final String BASE = "/api/v1/workflows";
    private static final String START = BASE + "/demo/versions/1/executions";
    private static final String GET = "/api/v1/executions/";

    @TestConfiguration
    static class Controls {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Bean @Primary
        TaskHandler controlled() {
            return (id, task) -> {
                entered.countDown();
                if (!release.await(8, SECONDS)) throw new TimeoutException();
            };
        }
    }

    @Autowired TestRestTemplate http;
    @Autowired Controls controls;

    @Test
    void acceptedExecutionHasConsistentSnapshotsAndReleasesCapacity() throws Exception {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        var request = new HttpEntity<>("""
                {"id":"demo","name":"Demo","tasks":[
                  {"id":"first","dependsOn":[]},{"id":"second","dependsOn":["first"]}]}
                """, headers);
        var registered = http.postForEntity(BASE, request, JsonNode.class);
        assertThat(registered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(registered.getBody().path("id").asText()).isEqualTo("demo");
        var accepted = http.postForEntity(START, null, JsonNode.class);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String id = accepted.getBody().path("executionId").asText();
        assertThat(accepted.getHeaders().getLocation()).hasToString(GET + UUID.fromString(id));
        try {
            assertThat(controls.entered.await(3, SECONDS)).isTrue();
            var read = http.getForEntity(GET + id, JsonNode.class);
            assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
            var body = read.getBody();
            assertThat(body.path("executionId").asText()).isEqualTo(id);
            assertThat(body.path("workflowId").asText()).isEqualTo("demo");
            assertThat(body.path("version").asInt()).isOne();
            assertThat(body.path("status").asText()).isEqualTo("RUNNING");
            assertThat(body.at("/tasks/0/status").asText()).isEqualTo("RUNNING");
            assertThat(body.at("/tasks/1/status").asText()).isEqualTo("PENDING");
            assertThat(body.path("finishedAt").isNull()).isTrue();
            problem(http.postForEntity(START, null, JsonNode.class), START, HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            controls.release.countDown();
        }
        await().atMost(4, SECONDS).until(() ->
                http.getForObject(GET + id, JsonNode.class).path("status").asText().equals("SUCCEEDED"));
        assertThat(http.postForEntity(START, null, JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        var missingVersion = START.replace("/1/", "/2/");
        problem(http.postForEntity(missingVersion, null, JsonNode.class), missingVersion, HttpStatus.NOT_FOUND);
    }

    @Test
    void unknownResourcesAndInvalidIdentifiersReturnProblems() {
        var path = GET + UUID.randomUUID();
        problem(http.getForEntity(path, JsonNode.class), path, HttpStatus.NOT_FOUND);
        problem(http.getForEntity(GET + "invalid", JsonNode.class), GET + "invalid", HttpStatus.BAD_REQUEST);
        var unknown = START.replace("demo", "unknown");
        problem(http.postForEntity(unknown, null, JsonNode.class), unknown, HttpStatus.NOT_FOUND);
    }

    private void problem(ResponseEntity<JsonNode> response, String path, HttpStatus status) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        var body = response.getBody();
        assertThat(body.path("instance").asText()).isEqualTo(path);
        assertThat(body.path("title").asText()).isEqualTo(status.getReasonPhrase());
        assertThat(body.path("detail").asText()).isNotBlank();
        assertThat(body.path("status").asInt()).isEqualTo(status.value());
        assertThat(body.has("trace")).isFalse();
    }
}
