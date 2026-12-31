package com.flowgrid.events;

import com.flowgrid.monitoring.RuntimeMetrics.Delivery;
import java.io.IOException;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowgrid.execution.ExecutionService.ExecutionNotFoundException;
import com.flowgrid.security.TenantScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AuditHistory {
    private final TenantScope tenant;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AuditHistory(TenantScope tenant, JdbcTemplate jdbc, ObjectMapper mapper) {
        this.tenant = tenant;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<JsonNode> events(UUID executionId) {
        return events(executionId, null, 25);
    }

    public List<JsonNode> events(UUID executionId, UUID cursor, int limit) {
        if (!jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM workflow_executions WHERE tenant_id=? AND id=?)",
                Boolean.class, tenant.id(), executionId)) throw new ExecutionNotFoundException();
        if (cursor == null) {
            return jdbc.query("""
                    SELECT payload FROM audit_events WHERE execution_id=? ORDER BY occurred_at, event_id LIMIT ?
                    """, (rs, row) -> parseStored(rs.getString(1)), executionId, limit);
        }
        var anchor = jdbc.query("SELECT occurred_at FROM audit_events WHERE execution_id=? AND event_id=?",
                (rs, row) -> rs.getTimestamp(1), executionId, cursor);
        if (anchor.isEmpty()) throw new IllegalArgumentException("Unknown event cursor for this execution");
        return jdbc.query("""
                SELECT payload FROM audit_events WHERE execution_id=? AND (occurred_at, event_id) > (?, ?)
                ORDER BY occurred_at, event_id LIMIT ?
                """, (rs, row) -> parseStored(rs.getString(1)), executionId, anchor.getFirst(), cursor, limit);
    }

    private JsonNode parseStored(String payload) {
        try {
            return mapper.readTree(payload);
        } catch (IOException error) {
            throw new IllegalStateException("Unreadable stored event", error);
        }
    }

    // The consumer shares the engine database. Require an exact match to a committed v1 envelope.
    // Publication status may still be CLAIMED when the Kafka record arrives.
    public record Receipt(Delivery result, UUID eventId, UUID executionId) {}

    @Transactional
    public Receipt record(String key, byte[] value, String topic, int partition, long offset) {
        JsonNode event;
        UUID id;
        try {
            if (value == null || value.length > 1_048_576) throw new IllegalArgumentException();
            event = mapper.readTree(value);
            if (event == null || !event.isObject()) throw new IllegalArgumentException();
            id = UUID.fromString(event.path("eventId").asText());
        } catch (IOException | IllegalArgumentException invalid) {
            reject(topic, partition, offset, "Malformed or oversized envelope");
            return new Receipt(Delivery.REJECTED, null, null);
        }
        var expected = jdbc.query("""
                SELECT payload FROM outbox_events WHERE event_id=? AND schema_version=1
                """, (rs, row) -> parseStored(rs.getString(1)), id);
        if (expected.isEmpty() || !expected.getFirst().equals(event)
                || !event.path("executionId").asText().equals(key)) {
            reject(topic, partition, offset, "Unknown event, version, key or payload mismatch");
            return new Receipt(Delivery.REJECTED, null, null);
        }
        int inserted = jdbc.update("""
                INSERT INTO audit_events(event_id, execution_id, occurred_at, payload)
                SELECT event_id, execution_id, occurred_at, payload FROM outbox_events WHERE event_id=?
                ON CONFLICT (event_id) DO NOTHING
                """, id);
        return new Receipt(inserted == 1 ? Delivery.RECORDED : Delivery.DUPLICATE, id, UUID.fromString(key));
    }

    private void reject(String topic, int partition, long offset, String reason) {
        jdbc.update("""
                INSERT INTO audit_rejections(topic, partition_id, record_offset, reason)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, topic, partition, offset, reason);
    }
}
