package com.flowgrid;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "flowgrid.events.enabled=true")
@Timeout(40)
class AccessTest extends AuthenticatedApi {
    @Container static final KafkaContainer kafka = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void kafkaSettings(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    final HttpClient client = HttpClient.newHttpClient();
    final String north = token("north", "ADMIN");
    final String south = token("south", "ADMIN");

    private JsonNode call(String bearer, String path, String body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/" + path))
                .timeout(Duration.ofSeconds(5)).header("X-Tenant-Id", "demo-north");
        // Every start uses the same key, which must never connect one tenant to the run of another.
        if (path.endsWith("/executions")) request.header("Idempotency-Key", "same-key-" + path);
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as(path).isEqualTo(status);
        var data = mapper.readTree(result.body());
        if (status >= 400) {
            assertThat(result.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
            assertThat(data.path("status").asInt()).isEqualTo(status);
            assertThat(data.path("instance").asText()).startsWith("/api/v1/");
            assertThat(data.has("trace")).isFalse();
        }
        return data;
    }

    private String definition(String id, String name) {
        return """
                {"id":"%s","name":"%s","tasks":[{"id":"%s","dependsOn":[]}]}
                """.formatted(id, name, name);
    }

    @Test
    void validatesSignedTokensAndRequiresIssuerSubjectMembership() throws Exception {
        call(null, "workflows", null, 401);
        for (var invalid : List.of("malformed", signed("north","ADMIN",ISSUER,AUDIENCE,-1,SIGNING_KEY),
                signed("north","ADMIN",ISSUER,AUDIENCE,null,SIGNING_KEY),
                signed("north","ADMIN","https://other.invalid",AUDIENCE,300,SIGNING_KEY),
                signed("north","ADMIN",ISSUER,"other",300,SIGNING_KEY),
                signed("north","ADMIN",ISSUER,AUDIENCE,300,key()))) {
            call(invalid, "workflows", null, 401);
        }
        jdbc.update("INSERT INTO tenant_memberships VALUES ('other','absent','demo-north')");
        call(token("absent","ADMIN"), "workflows", null, 403);
        call(token("north","UNKNOWN"), "workflows", null, 403);
        call(north, "unlisted", null, 403);
        call(north, "workflows", null, 200);
        jdbc.update("DELETE FROM tenant_memberships WHERE issuer=? AND subject='north'", ISSUER);
        call(north, "workflows", null, 403);
    }

    @Test
    void separatesWritersFromOperators() throws Exception {
        var developer = token("north","DEVELOPER");
        var operator = token("north","OPERATOR");
        var viewer = token("north","VIEWER");
        String versions = "workflows/permissions/versions";
        String start = versions + "/1/executions";
        String create = definition("permissions","task");
        String edit = create.replace("\"id\":\"permissions\"", "\"expectedBaseVersion\":1");
        call(developer, "workflows", create, 201);
        call(developer, versions, edit, 201);
        for (var read : List.of(viewer, operator, developer, north)) call(read, versions, null, 200);
        for (var denied : List.of(operator, viewer)) {
            call(denied, "workflows", create, 403);
            call(denied, versions, edit, 403);
        }
        call(developer, start, "", 403);
        call(viewer, start, "", 403);
        String cancel = "executions/" + call(operator, start, "", 202).path("executionId").asText() + "/cancel";
        call(developer, cancel, "", 403);
        call(viewer, cancel, "", 403);
        call(null, cancel, "", 401);
        String retry = cancel.replace("/cancel", "/retry");
        call(developer, retry, "", 403);
        call(viewer, retry, "", 403);
    }

    @Test
    void sameIdAcrossTenantsIsIndependentThroughWorkersAndKafka() throws Exception {
        String id = "shared";
        String versions = "workflows/" + id + "/versions";
        String start = versions + "/1/executions";
        call(north, "workflows", definition(id,"first"), 201);
        call(south, versions + "/1", null, 404);
        call(south, versions, null, 404);
        call(south, versions, definition(id,"edit").replace("\"id\":\"shared\"", "\"expectedBaseVersion\":1"), 404);
        call(south, start, "", 404);
        String run = call(north, start, "", 202).path("executionId").asText();
        String path = "executions/" + run;
        call(south, path, null, 404);
        call(south, path + "/attempts?taskId=first", null, 404);
        call(south, path + "/events", null, 404);
        call(south, path + "/input", null, 404);
        call(south, path + "/cancel", "", 404);
        call(south, path + "/retry", "", 404);
        call(south, path + "/output?taskId=first", null, 404);
        call(north, path + "/output?taskId=first", null, 200);
        call(south, "executions?cursor=" + run, null, 400);
        assertThat(call(south, "executions?workflowId=shared", null, 200)).isEmpty();
        call(south, "workflows", definition(id,"second"), 201);
        String other = "executions/" + call(south, start, "", 202).path("executionId").asText();
        await().atMost(20, SECONDS).until(() -> call(north, path + "/events", null, 200).size()==3
                && call(south, other + "/events", null, 200).size()==3);
        assertThat(other).isNotEqualTo(path);
        assertThat(call(south, other, null, 200).at("/tasks/0/id").asText()).isEqualTo("second");
        assertThat(call(north, path, null, 200).at("/tasks/0/id").asText()).isEqualTo("first");
        assertThat(call(south, "workflows", null, 200).findValuesAsText("name")).doesNotContain("first");
        var list = call(south, "executions?workflowId=shared&version=1&status=SUCCEEDED", null, 200);
        assertThat(list.findValuesAsText("workflowName")).containsExactly("second");
        call(north, other + "/events", null, 404);
        String anchor = call(north, path + "/events", null, 200).at("/0/eventId").asText();
        call(south, other + "/events?cursor=" + anchor, null, 400);
    }

    @Test
    void concurrentRegistrationIsUniquePerTenant() throws Exception {
        String id = UUID.randomUUID().toString();
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = List.of(north,south).stream().map(user -> pool.submit(() -> {
                gate.await(5, SECONDS);
                return call(user, "workflows", definition(id,"same"), 201);
            })).toList();
            for (var response : results) assertThat(response.get(10, SECONDS).path("id").asText()).isEqualTo(id);
        }
        call(north, "workflows", definition(id,"same"), 409);
    }
}
