package com.flowgrid.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.flowgrid.definition.WorkflowDefinition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ExecutionQueries {
    private final JdbcTemplate jdbc;

    public ExecutionQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Summary(UUID executionId, String workflowId, int version, String workflowName,
                          WorkflowStatus status, Instant createdAt, Instant startedAt, Instant finishedAt,
                          String failureReason) {}

    public List<Summary> list(String workflowId, Integer version, WorkflowStatus status, UUID cursor, int limit) {
        var predicate = new StringBuilder(" WHERE true");
        var args = new ArrayList<Object>();
        if (workflowId != null) {
            WorkflowDefinition.validateId(workflowId);
            predicate.append(" AND e.workflow_id=?");
            args.add(workflowId);
        }
        if (version != null) {
            predicate.append(" AND e.version=?");
            args.add(version);
        }
        if (cursor != null) {
            // Status may change between pages. Scope the anchor only by immutable filters.
            var anchor = jdbc.query("SELECT e.created_at FROM workflow_executions e" + predicate + " AND e.id=?",
                    (rs, row) -> rs.getTimestamp(1), withCursor(args, cursor));
            if (anchor.isEmpty()) throw new IllegalArgumentException("Unknown execution cursor for these filters");
            predicate.append(" AND (e.created_at, e.id) < (?, ?)");
            args.add(anchor.getFirst());
            args.add(cursor);
        }
        if (status != null) {
            predicate.append(" AND e.status=?");
            args.add(status.name());
        }
        args.add(limit);
        return jdbc.query("""
                SELECT e.id, e.workflow_id, e.version, v.name, e.status, e.created_at,
                       e.started_at, e.finished_at, e.failure_reason
                FROM workflow_executions e JOIN workflow_versions v
                  ON e.workflow_id=v.workflow_id AND e.version=v.version
                """ + predicate + " ORDER BY e.created_at DESC, e.id DESC LIMIT ?",
                (rs, row) -> new Summary(rs.getObject("id", UUID.class), rs.getString("workflow_id"),
                        rs.getInt("version"), rs.getString("name"), WorkflowStatus.valueOf(rs.getString("status")),
                        instant(rs, "created_at"), instant(rs, "started_at"), instant(rs, "finished_at"),
                        rs.getString("failure_reason")), args.toArray());
    }

    private static Object[] withCursor(List<Object> args, UUID cursor) {
        var anchorArgs = new ArrayList<>(args);
        anchorArgs.add(cursor);
        return anchorArgs.toArray();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
