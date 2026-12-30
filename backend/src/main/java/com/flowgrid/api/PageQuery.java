package com.flowgrid.api;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;

/** Array bodies preserve the existing audit contract. Fetch one extra row to detect continuation. */
public record PageQuery(int limit, String cursor) {
    public static PageQuery parse(MultiValueMap<String, String> params, String... filters) {
        var allowed = Set.of(filters);
        params.forEach((key, values) -> {
            if (!key.equals("limit") && !key.equals("cursor") && !allowed.contains(key)) {
                throw new IllegalArgumentException("Unknown query parameter");
            }
            if (values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()) {
                throw new IllegalArgumentException("Query parameters must be nonblank and supplied once");
            }
        });
        int limit = params.containsKey("limit") ? positive(params.getFirst("limit"), "limit") : 25;
        if (limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
        return new PageQuery(limit, params.getFirst("cursor"));
    }

    public static int positive(String value, String field) {
        if (value.matches("[1-9][0-9]{0,9}")) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException overflow) {
                // Report a stable client error for out-of-range values.
            }
        }
        throw new IllegalArgumentException(field + " must be a positive 32-bit integer");
    }

    public UUID uuidCursor() {
        if (cursor == null) return null;
        if (!cursor.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Expected a UUID cursor");
        }
        return UUID.fromString(cursor);
    }

    public <T> ResponseEntity<List<T>> response(List<T> rows, Function<T, String> key) {
        if (rows.size() <= limit) return ResponseEntity.ok(rows);
        return ResponseEntity.ok().header("X-Next-Cursor", key.apply(rows.get(limit - 1)))
                .body(List.copyOf(rows.subList(0, limit)));
    }
}
