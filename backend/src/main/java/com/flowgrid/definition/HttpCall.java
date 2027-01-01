package com.flowgrid.definition;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * The request an HTTP task sends. The URL path and query and the body may contain {{name}} placeholders.
 * Every tenant member can read definitions, so this is no place for secrets.
 */
public record HttpCall(String method, String url, @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode body) {
    private static final Set<String> WITH_BODY = Set.of("POST", "PUT", "PATCH");
    private static final Set<String> WITHOUT_BODY = Set.of("GET", "DELETE");
    private static final int MAX_URL = 2048;

    public HttpCall {
        if (body != null && body.isNull()) body = null;
    }

    void validate(String task) {
        if (method == null || !WITH_BODY.contains(method) && !WITHOUT_BODY.contains(method))
            throw invalid(task, "method must be GET, POST, PUT, PATCH or DELETE");
        if (body != null && !WITH_BODY.contains(method)) throw invalid(task, method + " cannot have a body");
        if (body != null && !StoredJson.accepts(body))
            throw invalid(task, "body must be valid text of at most " + StoredJson.MAX_LENGTH + " characters");
        if (url == null || url.length() > MAX_URL) throw invalid(task, "url must be at most " + MAX_URL + " characters");
        String sample = Template.sample(url);
        if (sample == null) throw invalid(task, "url placeholders are only allowed after the host");
        try {
            var uri = new URI(sample);
            boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (!web || uri.getHost() == null || uri.getPort() > 65_535 || uri.getPort() == 0)
                throw invalid(task, "url must be an absolute http or https address");
            if (uri.getRawUserInfo() != null || uri.getRawFragment() != null)
                throw invalid(task, "url must not contain credentials or a fragment");
        } catch (URISyntaxException malformed) {
            throw invalid(task, "url must be an absolute http or https address");
        }
    }

    private static IllegalArgumentException invalid(String task, String problem) {
        return new IllegalArgumentException("http " + problem + " for task: " + task);
    }
}
