package com.flowgrid.definition;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class TemplateTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException(error);
        }
    }

    private static String url(String url, String value) throws Exception {
        return Template.fill(new HttpCall("GET", url, null), Map.of("x", json(value))).url();
    }

    @Test
    void urlValuesCannotAddStructure() throws Exception {
        assertThat(url("https://a.example/o/{{x}}?q={{x}}", "\"a/b?c=d&e#f ü$1\""))
                .isEqualTo("https://a.example/o/a%2Fb%3Fc%3Dd%26e%23f%20%C3%BC%241?q=a%2Fb%3Fc%3Dd%26e%23f%20%C3%BC%241");
        assertThat(url("https://a.example/{{x}}", "42")).endsWith("/42");
        for (String dots : List.of("\"..\"", "\".\"")) {
            assertThatThrownBy(() -> url("https://a.example/o/{{x}}/edit", dots)).hasMessageContaining("URL path");
        }
        assertThatThrownBy(() -> url("https://a.example/o/{{x}}{{x}}", "\".\"")).hasMessageContaining("URL path");
        for (String complex : List.of("{}", "[1]", "null")) {
            assertThatThrownBy(() -> url("https://a.example/{{x}}", complex)).hasMessageContaining("Input x must be");
        }
    }

    @Test
    void bodyValuesKeepTheirTypeAndCannotAddFields() throws Exception {
        var call = new HttpCall("POST", "https://a.example", json("""
                {"whole":"{{n}}","list":["{{o}}",null,true],"text":"Order {{n}} for {{s}}","{{n}}":"{{ n }}"}
                """));
        var filled = Template.fill(call, Map.of("n", json("7"), "o", json("{\"a\":[1]}"), "s", json("\"\\\",\\\"admin\\\":true {{n}}\"")));
        assertThat(filled.body()).isEqualTo(json("""
                {"whole":7,"list":[{"a":[1]},null,true],"text":"Order 7 for \\",\\"admin\\":true {{n}}","{{n}}":"{{ n }}"}
                """));
    }

    @Test
    void repeatedLargeInputIsRefused() {
        var body = JSON.createArrayNode();
        for (int i = 0; i < 100; i++) body.add("{{x}}");
        assertThatThrownBy(() -> Template.fill(new HttpCall("POST", "https://a.example", body),
                Map.of("x", JSON.getNodeFactory().textNode("a".repeat(20_000))))).hasMessageContaining("too large");
    }

    private static void define(WorkflowTask... tasks) {
        new WorkflowDefinition.Content("id", "name", List.of(tasks));
    }

    private static WorkflowTask call(String url, Map<String, TaskInput> inputs) {
        return new WorkflowTask("call", List.of("middle"), null, new HttpCall("GET", url, null), inputs);
    }

    @Test
    void inputsMustComeFromTheRunOrAnEarlierTask() {
        var first = new WorkflowTask("first", List.of());
        var middle = new WorkflowTask("middle", List.of("first"));
        var unrelated = new WorkflowTask("unrelated", List.of());
        String url = "https://a.example/{{x}}";
        define(first, middle, unrelated, call(url, Map.of("x", new TaskInput("first", "/id"))));
        define(first, middle, unrelated, call(url, Map.of("x", new TaskInput(null, ""))));
        for (String source : List.of("unrelated", "call", "missing")) {
            assertThatIllegalArgumentException().isThrownBy(() -> define(first, middle, unrelated,
                    call(url, Map.of("x", new TaskInput(source, "/id"))))).withMessageContaining("depends on");
        }
        for (String path : new String[] {null, "id", "$.id"}) {
            assertThatIllegalArgumentException().isThrownBy(() -> define(first, middle,
                    call(url, Map.of("x", new TaskInput("first", path))))).withMessageContaining("path");
        }
        assertThatIllegalArgumentException().isThrownBy(() -> define(first, middle, call(url, Map.of())))
                .withMessageContaining("Undefined input {{x}}");
        assertThatIllegalArgumentException().isThrownBy(() -> define(first, middle,
                call(url, Map.of("x", new TaskInput("first", ""), "a-b", new TaskInput("first", ""))))).withMessageContaining("names");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{x}}", "{{x}}://a.example/", "https://{{x}}/", "https://a.example{{x}}/",
            "https://a.example:{{x}}/", "https://{{x}}@a.example/", "https://a.example/#{{x}}"})
    void placeholdersCannotChooseTheServer(String url) {
        var inputs = Map.of("x", new TaskInput(null, ""));
        assertThatIllegalArgumentException().isThrownBy(() ->
                define(new WorkflowTask("middle", List.of()), call(url, inputs)));
    }
}
