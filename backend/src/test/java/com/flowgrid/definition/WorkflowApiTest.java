package com.flowgrid.definition;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WorkflowApiTest extends com.flowgrid.AuthenticatedApi {
    private static final String BASE = "/api/v1/workflows";
    private static final String ORDER = """
            {"id":"order","name":"Order","tasks":[
              {"id":"validate","dependsOn":[]},
              {"id":"payment","dependsOn":["validate"]},
              {"id":"invoice","dependsOn":["payment"]},
              {"id":"notification","dependsOn":["payment"]}]}
            """;

    @Autowired TestRestTemplate http;

    private ResponseEntity<JsonNode> post(String json) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(BASE, new HttpEntity<>(json, headers), JsonNode.class);
    }

    private void problem(ResponseEntity<JsonNode> result, HttpStatus status, String path) {
        assertThat(result.getStatusCode()).isEqualTo(status);
        assertThat(result.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        var body = result.getBody();
        assertThat(body.path("status").asInt()).isEqualTo(status.value());
        assertThat(body.path("title").asText()).isEqualTo(status.getReasonPhrase());
        assertThat(body.path("detail").asText()).isNotBlank();
        assertThat(body.path("instance").asText()).isEqualTo(path);
        assertThat(body.has("trace")).isFalse();
        assertThat(body.has("exception")).isFalse();
    }

    @Test
    void createsAndReadsVersionOne() {
        var created = post(ORDER);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var path = BASE + "/order/versions/1";
        assertThat(created.getHeaders().getLocation()).hasToString(path);
        var body = created.getBody();
        assertThat(body.path("version").asInt()).isOne();
        assertThat(body.path("id").asText()).isEqualTo("order");
        assertThat(body.path("name").asText()).isEqualTo("Order");
        assertThat(body.path("tasks").size()).isEqualTo(4);
        assertThat(body.at("/tasks/3/dependsOn/0").asText()).isEqualTo("payment");
        Instant.parse(body.path("createdAt").asText());
        problem(post(ORDER), HttpStatus.CONFLICT, BASE);
        var read = http.getForEntity(path, JsonNode.class);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).isEqualTo(body);
        var missing = BASE + "/order/versions/2";
        problem(http.getForEntity(missing, JsonNode.class), HttpStatus.NOT_FOUND, missing);
    }

    @Test
    void listsById() {
        post(ORDER.replace("order", "zulu"));
        post(ORDER.replace("order", "alpha"));
        var result = http.getForEntity(BASE, JsonNode.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody().findValuesAsText("createdAt")).hasSizeGreaterThanOrEqualTo(2);
        var ids = new ArrayList<String>();
        result.getBody().forEach(value -> ids.add(value.path("id").asText()));
        assertThat(ids).isSorted().contains("alpha", "zulu");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[]", "[null]", "null", "[{}]",
        "[{'id':' ','dependsOn':[]}]",
        "[{'id':'a','dependsOn':null}]",
        "[{'id':'a','dependsOn':[null]}]",
        "[{'id':'a','dependsOn':['missing']}]",
        "[{'id':'a','dependsOn':['a']}]",
        "[{'id':'a','dependsOn':[]},{'id':'a','dependsOn':[]}]",
        "[{'id':'a','dependsOn':[]},{'id':'b','dependsOn':['a','a']}]",
        "[{'id':'a','dependsOn':['b']},{'id':'b','dependsOn':['a']}]"
    })
    void rejectsInvalidTasks(String tasks) {
        var json = "{'id':'invalid','name':'Invalid','tasks':" + tasks + "}";
        problem(post(json.replace("'", "\"")), HttpStatus.BAD_REQUEST, BASE);
    }

    @Test
    void malformedAndInvalidFields() {
        for (String json : List.of("", "{", "{}", "null", ORDER + "{}",
                ORDER.replace("order", " "), ORDER.replace("order", "a/b"), ORDER.replace("Order", " "),
                ORDER.replace("\"order\"", "123"), ORDER.replace("\"Order\"", "true"),
                ORDER.replace("\"tasks\"", "\"version\":2,\"tasks\""),
                ORDER.replace("\"tasks\"", "\"id\":\"other\",\"tasks\""))) {
            problem(post(json), HttpStatus.BAD_REQUEST, BASE);
        }
    }

    @Test
    void missingAndMalformedLookups() {
        var path = BASE + "/missing/versions/";
        problem(http.getForEntity(path + "1", JsonNode.class), HttpStatus.NOT_FOUND, path + "1");
        for (var version : List.of("0", "-1", "abc")) {
            problem(http.getForEntity(path + version, JsonNode.class), HttpStatus.BAD_REQUEST, path + version);
        }
    }

    @Test
    void concurrentRegistrationsHaveOneWinner() throws Exception {
        int clients = 8;
        var start = new CyclicBarrier(clients);
        try (var pool = Executors.newFixedThreadPool(clients)) {
            var results = new ArrayList<Future<ResponseEntity<JsonNode>>>();
            for (int i = 0; i < clients; i++) {
                String json = ORDER.replace("order", "race").replace("Order", "Attempt " + i);
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return post(json);
                }));
            }
            var winners = new ArrayList<JsonNode>();
            for (var future : results) {
                var result = future.get(15, TimeUnit.SECONDS);
                if (result.getStatusCode() == HttpStatus.CREATED) {
                    winners.add(result.getBody());
                } else {
                    problem(result, HttpStatus.CONFLICT, BASE);
                }
            }
            assertThat(winners).containsExactly(http.getForObject(BASE + "/race/versions/1", JsonNode.class));
        }
    }
}
