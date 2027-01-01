package com.flowgrid.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.security.TenantScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ExecutionQueries {
    private final TenantScope tenant;
    private final JdbcTemplate jdbc;

    public ExecutionQueries(TenantScope tenant, JdbcTemplate jdbc) {
        this.tenant = tenant;
        this.jdbc = jdbc;
    }

    public record Summary(UUID executionId, String workflowId, int version, String workflowName,
                          WorkflowStatus status, Instant createdAt, Instant startedAt, Instant finishedAt,
                          String failureReason) {}

    public record Attempt(int claimNumber, int businessAttempt, int claimInAttempt, Instant claimedAt,
                          Instant finishedAt, String outcome, String failureReason, Instant nextAttemptAt) {}

    /** The input of the run, or null if it started without one. */
    public String input(UUID execution) {
        return only(jdbc.query("SELECT input FROM workflow_executions WHERE tenant_id=? AND id=?",
                (rs, row) -> Optional.ofNullable(rs.getString(1)), tenant.id(), execution));
    }

    /** The output of a task, or null if it has none so far. */
    public String output(UUID execution, String task) {
        return only(jdbc.query("""
                SELECT t.output FROM task_executions t JOIN workflow_executions e ON e.id=t.execution_id
                WHERE e.tenant_id=? AND e.id=? AND t.task_id=?
                """, (rs, row) -> Optional.ofNullable(rs.getString(1)), tenant.id(), execution, task));
    }

    private static String only(List<Optional<String>> rows) {
        if (rows.isEmpty()) throw new ExecutionService.ExecutionNotFoundException();
        return rows.getFirst().orElse(null);
    }

    public List<Attempt> attempts(UUID execution, String task, int after, int limit) {
        if (!jdbc.queryForObject("SELECT EXISTS(SELECT FROM workflow_executions WHERE tenant_id=? AND id=?)",
                Boolean.class, tenant.id(), execution)) throw new ExecutionService.ExecutionNotFoundException();
        if (!jdbc.queryForObject("SELECT EXISTS(SELECT FROM task_executions WHERE execution_id=? AND task_id=?)",
                Boolean.class, execution, task)) throw new IllegalArgumentException("Unknown taskId for this execution");
        return jdbc.query("""
                SELECT claim_number, business_attempt, claim_in_attempt, claimed_at, finished_at,
                       outcome, failure_reason, next_attempt_at
                FROM task_attempts WHERE execution_id=? AND task_id=? AND claim_number>?
                ORDER BY claim_number LIMIT ?
                """, (rs, row) -> new Attempt(rs.getInt("claim_number"), rs.getInt("business_attempt"),
                rs.getInt("claim_in_attempt"), instant(rs, "claimed_at"), instant(rs, "finished_at"),
                rs.getString("outcome"), rs.getString("failure_reason"), instant(rs, "next_attempt_at")),
                execution, task, after, limit);
    }

    public List<Summary> list(String workflowId, Integer version, WorkflowStatus status, UUID cursor, int limit) {
        var predicate = new StringBuilder(" WHERE e.tenant_id=?");
        var args = new ArrayList<Object>();
        args.add(tenant.id());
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
                  ON e.tenant_id=v.tenant_id AND e.workflow_id=v.workflow_id AND e.version=v.version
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
