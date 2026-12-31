package com.flowgrid.definition;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowgrid.security.TenantScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcWorkflowRepository implements WorkflowRepository {
    private final TenantScope tenant;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public JdbcWorkflowRepository(TenantScope tenant, JdbcTemplate jdbc, ObjectMapper json) {
        this.tenant = tenant;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    @Transactional
    public boolean insert(WorkflowDefinition definition) {
        if (jdbc.update("INSERT INTO workflows(tenant_id,id) VALUES (?,?) ON CONFLICT (tenant_id,id) DO NOTHING",
                tenant.id(), definition.id()) == 0) return false;
        writeVersion(definition);
        return true;
    }

    @Override
    @Transactional
    public WorkflowDefinition append(WorkflowDefinition.Content content, int expectedBaseVersion) {
        // Separate statements are important: READ COMMITTED sees the previous writer after waiting.
        if (jdbc.queryForList("SELECT id FROM workflows WHERE tenant_id=? AND id=? FOR UPDATE", String.class, tenant.id(), content.id()).isEmpty()) {
            throw new WorkflowDefinitionService.WorkflowNotFoundException();
        }
        int current = jdbc.queryForObject("SELECT max(version) FROM workflow_versions WHERE tenant_id=? AND workflow_id=?",
                Integer.class, tenant.id(), content.id());
        if (current != expectedBaseVersion || current == Integer.MAX_VALUE) {
            throw new WorkflowDefinitionService.StaleVersionException();
        }
        var next = content.atVersion(current + 1);
        writeVersion(next);
        return next;
    }

    private void writeVersion(WorkflowDefinition definition) {
        try {
            jdbc.update("""
                    INSERT INTO workflow_versions(tenant_id, workflow_id, version, name, tasks, created_at)
                    VALUES (?, ?, ?, ?, ?::jsonb, ?)
                    """, tenant.id(), definition.id(), definition.version(), definition.name(),
                    json.writeValueAsString(definition.tasks()), Timestamp.from(definition.createdAt()));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode workflow tasks", error);
        }
    }

    @Override
    public List<WorkflowVersionSummary> history(String id, Integer before, int limit) {
        Integer latest = jdbc.queryForObject("SELECT max(version) FROM workflow_versions WHERE tenant_id=? AND workflow_id=?",
                Integer.class, tenant.id(), id);
        if (latest == null) throw new WorkflowDefinitionService.WorkflowNotFoundException();
        if (before != null && before > latest) throw new IllegalArgumentException("Unknown version cursor");
        // Version numbers are contiguous. Pin the upper bound even if a concurrent append commits.
        return jdbc.query("""
                SELECT workflow_id, name, version, created_at, jsonb_array_length(tasks) AS task_count
                FROM workflow_versions WHERE tenant_id=? AND workflow_id=? AND version<=? ORDER BY version DESC LIMIT ?
                """, (rs, row) -> new WorkflowVersionSummary(rs.getString("workflow_id"), rs.getString("name"),
                rs.getInt("version"), rs.getTimestamp("created_at").toInstant(), rs.getInt("task_count")),
                tenant.id(), id, before == null ? latest : before - 1, limit);
    }

    @Override
    public Optional<WorkflowDefinition> find(String id, int version) {
        return jdbc.query("SELECT * FROM workflow_versions WHERE tenant_id=? AND workflow_id = ? AND version = ?",
                this::read, tenant.id(), id, version).stream().findFirst();
    }

    @Override
    public List<WorkflowDefinition> findAllByIdAscending() {
        return jdbc.query("""
                SELECT DISTINCT ON (workflow_id COLLATE "C") * FROM workflow_versions WHERE tenant_id=?
                ORDER BY workflow_id COLLATE "C", version DESC
                """, this::read, tenant.id());
    }

    private WorkflowDefinition read(ResultSet rs, int row) throws SQLException {
        try {
            var tasks = json.readValue(rs.getString("tasks"), WorkflowTask[].class);
            return new WorkflowDefinition(rs.getString("workflow_id"), rs.getString("name"),
                    rs.getInt("version"), List.of(tasks), rs.getTimestamp("created_at").toInstant());
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot decode workflow tasks", error);
        }
    }
}
