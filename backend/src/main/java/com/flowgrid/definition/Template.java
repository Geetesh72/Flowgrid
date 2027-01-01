package com.flowgrid.definition;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

/**
 * Fills {{name}} placeholders with task inputs. Values are inserted as data: a URL value is fully encoded and
 * a body value stays a JSON value, so neither can change the structure of the request.
 */
public final class Template {
    static final String NAME = "[A-Za-z][A-Za-z0-9_]*";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(" + NAME + ")}}");
    // One input may appear many times, so the filled body needs a limit of its own.
    private static final int MAX_INSERTED = 1_000_000;

    public static final class UnusableInputException extends Exception {
        UnusableInputException(String reason) {
            super(reason);
        }
    }

    private final Map<String, JsonNode> inputs;
    private int inserted;

    private Template(Map<String, JsonNode> inputs) {
        this.inputs = inputs;
    }

    static Set<String> names(HttpCall call) {
        var names = new TreeSet<String>();
        PLACEHOLDER.matcher(call.url()).results().forEach(match -> names.add(match.group(1)));
        if (call.body() != null) collect(call.body(), names);
        return names;
    }

    private static void collect(JsonNode node, Set<String> names) {
        if (node.isTextual()) PLACEHOLDER.matcher(node.textValue()).results().forEach(match -> names.add(match.group(1)));
        else node.forEach(child -> collect(child, names));
    }

    /** A URL with harmless text in place of each placeholder, or null if one could change the host. */
    static String sample(String url) {
        int first = url.indexOf("{{");
        if (first < 0) return url;
        return url.substring(0, first).matches("(?i)https?://[^/?#]+[/?].*") ? PLACEHOLDER.matcher(url).replaceAll("x") : null;
    }

    public static HttpCall fill(HttpCall call, Map<String, JsonNode> inputs) throws UnusableInputException {
        var template = new Template(inputs);
        return new HttpCall(call.method(), template.url(call.url()), call.body() == null ? null : template.body(call.body()));
    }

    private String url(String url) throws UnusableInputException {
        if (!PLACEHOLDER.matcher(url).find()) return url;
        String filled = replace(url, true);
        for (String segment : URI.create(filled).getRawPath().split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new UnusableInputException("Input would change the URL path");
        }
        return filled;
    }

    private JsonNode body(JsonNode node) throws UnusableInputException {
        var nodes = JsonNodeFactory.instance;
        if (node.isTextual()) {
            String text = node.textValue();
            var whole = PLACEHOLDER.matcher(text);
            // A placeholder on its own keeps the type of its value. Inside other text it becomes text.
            if (!whole.matches()) return nodes.textNode(replace(text, false));
            var value = inputs.get(whole.group(1));
            count(value.toString().length());
            return value;
        }
        if (node.isArray()) {
            var array = nodes.arrayNode();
            for (var child : node) array.add(body(child));
            return array;
        }
        if (node.isObject()) {
            var object = nodes.objectNode();
            for (var field : node.properties()) object.set(field.getKey(), body(field.getValue()));
            return object;
        }
        return node;
    }

    private String replace(String text, boolean encode) throws UnusableInputException {
        var result = new StringBuilder();
        var matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) {
            var value = inputs.get(matcher.group(1));
            if (!value.isValueNode() || value.isNull()) {
                throw new UnusableInputException("Input " + matcher.group(1) + " must be text, a number or a boolean here");
            }
            String plain = value.asText();
            if (encode) plain = URLEncoder.encode(plain, StandardCharsets.UTF_8).replace("+", "%20");
            count(plain.length());
            matcher.appendReplacement(result, Matcher.quoteReplacement(plain));
        }
        return matcher.appendTail(result).toString();
    }

    private void count(int length) throws UnusableInputException {
        inserted += length;
        if (inserted > MAX_INSERTED) throw new UnusableInputException("Inputs make the request too large");
    }
}
