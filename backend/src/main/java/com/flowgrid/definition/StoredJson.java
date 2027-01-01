package com.flowgrid.definition;

import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;

/** Limits for JSON supplied by users or called services before it goes into a jsonb column. */
public final class StoredJson {
    public static final int MAX_LENGTH = 65_536;

    private StoredJson() {}

    /** PostgreSQL rejects NUL characters and unpaired surrogates, which are both possible in parsed JSON. */
    public static boolean accepts(JsonNode value) {
        String text = value.toString();
        return text.length() <= MAX_LENGTH && !text.contains("\\u0000")
                && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }
}
