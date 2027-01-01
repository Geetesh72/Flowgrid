package com.flowgrid.execution;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.flowgrid.definition.WorkflowDefinition;

/** The Idempotency-Key of a start request, and a hash that shows whether a later request with it is the same one. */
public record StartKey(String key, String fingerprint) {
    private static final ObjectMapper SORTED = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /** Returns null without a key. The order of JSON fields does not matter. */
    public static StartKey of(String key, WorkflowDefinition definition, RetryPolicy policy, JsonNode input) {
        if (key == null) return null;
        if (!key.matches("[!-~]{1,200}")) {
            throw new IllegalArgumentException("Idempotency-Key must be 1 to 200 visible ASCII characters without spaces.");
        }
        var request = new ArrayList<Object>();
        request.add(definition.id());
        request.add(definition.version());
        request.add(policy);
        try {
            request.add(input == null ? null : SORTED.treeToValue(input, Object.class));
            var hash = MessageDigest.getInstance("SHA-256").digest(SORTED.writeValueAsBytes(request));
            return new StartKey(key, HexFormat.of().formatHex(hash));
        } catch (JsonProcessingException | NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
