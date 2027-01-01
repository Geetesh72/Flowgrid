package com.flowgrid.execution;

import com.flowgrid.monitoring.RuntimeMetrics.Transition;
import static com.flowgrid.monitoring.RuntimeMetrics.Change.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowgrid.definition.TaskInput;
import com.flowgrid.definition.UndoTask;
import com.flowgrid.definition.WorkflowDefinition;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.WorkflowExecution.Snapshot;
import com.flowgrid.execution.WorkflowExecution.TaskSnapshot;
import com.flowgrid.security.TenantScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcExecutionRepository implements ExecutionRepository {
    private final TenantScope tenant;
    private final JdbcTemplate jdbc;

    private final ApplicationEventPublisher events;
    private final RetryPolicy defaults;
    private final long defaultTimeoutMillis;
    private final ObjectMapper json;

    public JdbcExecutionRepository(TenantScope tenant, JdbcTemplate jdbc, RetryPolicy defaults,
                                   ApplicationEventPublisher events, ObjectMapper json,
                                   @Value("${flowgrid.execution.task-timeout-ms}") long defaultTimeoutMillis) {
        if (defaultTimeoutMillis < 1 || defaultTimeoutMillis > WorkflowTask.MAX_TIMEOUT_MS) {
            throw new IllegalArgumentException("task-timeout-ms must be between 1 and " + WorkflowTask.MAX_TIMEOUT_MS);
        }
        this.defaultTimeoutMillis = defaultTimeoutMillis;
        this.json = json;
        this.events = events;
        this.defaults = defaults;
        this.tenant = tenant;
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public UUID create(WorkflowDefinition definition, int capacity) {
        return create(definition, capacity, defaults);
    }

    @Override
    @Transactional
    public UUID create(WorkflowDefinition definition, int capacity, RetryPolicy policy) {
        return admit(definition, capacity, policy, null, null).executionId();
    }

    @Override
    @Transactional
    public ExecutionService.Admission admit(WorkflowDefinition definition, int capacity, RetryPolicy override, JsonNode input, StartKey key) {
        var policy = override == null ? defaults : override;
        lockAdmissions();
        String owner = tenant.id();
        if (key != null) {
            record Previous(UUID id, String fingerprint) {}
            var previous = jdbc.query("""
                    SELECT id, start_fingerprint FROM workflow_executions WHERE tenant_id=? AND start_key=?
                    """, (rs, row) -> new Previous(rs.getObject(1, UUID.class), rs.getString(2)), owner, key.key());
            if (!previous.isEmpty()) {
                if (!previous.getFirst().fingerprint().equals(key.fingerprint())) throw new ExecutionService.StartKeyReusedException();
                return new ExecutionService.Admission(previous.getFirst().id(), true);
            }
        }
        requireCapacity(capacity);

        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO workflow_executions(tenant_id, id, workflow_id, version, retry_limit, initial_delay_ms,
                                                multiplier, max_delay_ms, jitter, input, start_key, start_fingerprint)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """, owner, id, definition.id(), definition.version(), policy.maxAttempts(), policy.initialDelayMs(),
                policy.multiplier(), policy.maxDelayMs(), policy.jitter(),
                input == null ? null : input.toString(),
                key == null ? null : key.key(), key == null ? null : key.fingerprint());
        jdbc.update("""
                INSERT INTO task_executions(execution_id, task_id, position, timeout_ms)
                SELECT ?, task->>'id', ordinal, coalesce((task->>'timeoutMs')::bigint, ?)
                FROM workflow_versions v, jsonb_array_elements(v.tasks) WITH ORDINALITY AS t(task, ordinal)
                WHERE v.tenant_id = ? AND v.workflow_id = ? AND v.version = ?
                """, id, defaultTimeoutMillis, owner, definition.id(), definition.version());
        jdbc.update("""
                INSERT INTO task_dependencies(execution_id, task_id, prerequisite_id, position)
                SELECT ?, task->>'id', prerequisite, ordinal
                FROM workflow_versions v, jsonb_array_elements(v.tasks) AS t(task),
                     jsonb_array_elements_text(task->'dependsOn') WITH ORDINALITY AS d(prerequisite, ordinal)
                WHERE v.tenant_id = ? AND v.workflow_id = ? AND v.version = ?
                """, id, owner, definition.id(), definition.version());
        events.publishEvent(new Transition(ADMITTED));
        return new ExecutionService.Admission(id, false);
    }

    @Override
    public Optional<Snapshot> snapshot(UUID id) {
        // One PostgreSQL statement gives both the header and every task the same MVCC snapshot.
        return jdbc.query("""
                SELECT e.*, t.task_id, t.status AS task_status, t.attempt_count, t.business_attempt, t.next_attempt_at,
                       t.started_at AS task_start, t.finished_at AS task_finish, t.failure_reason AS task_reason,
                       t.timeout_ms, t.undo_of
                FROM workflow_executions e JOIN task_executions t ON t.execution_id = e.id
                WHERE e.tenant_id=? AND e.id = ? ORDER BY t.position
                """, rs -> {
            if (!rs.next()) return Optional.empty();
            String workflow = rs.getString("workflow_id");
            int version = rs.getInt("version");
            var status = WorkflowStatus.valueOf(rs.getString("status"));
            var created = time(rs, "created_at");
            var started = time(rs, "started_at");
            var finished = time(rs, "finished_at");
            String reason = rs.getString("failure_reason");
            var tasks = new ArrayList<TaskSnapshot>();
            do {
                tasks.add(new TaskSnapshot(rs.getString("task_id"), TaskStatus.valueOf(rs.getString("task_status")),
                        rs.getInt("attempt_count"), rs.getInt("business_attempt"), time(rs, "next_attempt_at"),
                        time(rs, "task_start"), time(rs, "task_finish"),
                        rs.getString("task_reason"), rs.getLong("timeout_ms"), rs.getString("undo_of")));
            } while (rs.next());
            return Optional.of(new Snapshot(id, workflow, version, status, created, started, finished, reason, tasks));
        }, tenant.id(), id);
    }

    // Serialize admissions across processes. A new READ COMMITTED statement sees the previous insert.
    private void lockAdmissions() {
        jdbc.execute("SELECT pg_advisory_xact_lock(476321, 1)");
    }

    private void requireCapacity(int capacity) {
        int active = jdbc.queryForObject("""
                SELECT count(*) FROM workflow_executions WHERE status IN ('QUEUED','RUNNING')
                """, Integer.class);
        if (active >= capacity) throw new ExecutionService.CapacityExceededException();
    }

    @Override
    @Transactional
    public void resume(UUID id, int capacity) {
        lockAdmissions();
        var statuses = jdbc.queryForList("SELECT status FROM workflow_executions WHERE tenant_id=? AND id=? FOR UPDATE",
                String.class, tenant.id(), id);
        if (statuses.isEmpty()) throw new ExecutionService.ExecutionNotFoundException();
        var status = WorkflowStatus.valueOf(statuses.getFirst());
        if (status == WorkflowStatus.QUEUED || status == WorkflowStatus.RUNNING) {
            throw new ExecutionService.RunStateException("This run is still active.");
        }
        if (status == WorkflowStatus.SUCCEEDED) throw new ExecutionService.RunStateException("This run succeeded.");
        boolean undone = jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM task_executions WHERE execution_id=? AND undo_of IS NOT NULL)", Boolean.class, id);
        if (status == WorkflowStatus.CANCELLED && !undone) {
            throw new ExecutionService.RunStateException("This run was cancelled. Start a new run.");
        }
        requireCapacity(capacity);

        // Everything after a failed task was skipped because of it. A task skipped by a rule comes after
        // finished tasks only, so it is never in this list and its decision stands.
        int reset = jdbc.update("""
                WITH RECURSIVE again(task_id) AS (
                    SELECT task_id FROM task_executions
                    WHERE execution_id=? AND status='FAILED' AND (undo_of IS NOT NULL)=?
                    UNION
                    SELECT d.task_id FROM task_dependencies d JOIN again a ON d.prerequisite_id=a.task_id
                    WHERE d.execution_id=?
                )
                UPDATE task_executions SET status='PENDING', finished_at=NULL, failure_reason=NULL,
                    earlier_attempts=business_attempt
                WHERE execution_id=? AND task_id IN (SELECT task_id FROM again)
                """, id, undone, id, id);
        if (reset == 0) throw new ExecutionService.RunStateException("This run has already been undone. Start a new run.");
        // The original failure still explains why the work is being undone.
        jdbc.update("""
                UPDATE workflow_executions SET status='RUNNING', finished_at=NULL,
                    failure_reason=CASE WHEN ? THEN split_part(failure_reason, '. Undo failed: ', 1) END
                WHERE id=?
                """, undone, id);
        events.publishEvent(new Transition(WORKFLOW_RESUMED));
    }

    @Override
    @Transactional
    public void cancel(UUID id) {
        record Run(boolean finished, boolean cancelled) {}
        // The same lock that claims and completions take, so neither can interleave with the changes below.
        var runs = jdbc.query("""
                SELECT finished_at IS NOT NULL, cancelled_at IS NOT NULL FROM workflow_executions
                WHERE tenant_id=? AND id=? FOR UPDATE
                """, (rs, row) -> new Run(rs.getBoolean(1), rs.getBoolean(2)), tenant.id(), id);
        if (runs.isEmpty()) throw new ExecutionService.ExecutionNotFoundException();
        if (runs.getFirst().cancelled()) return;
        boolean undoing = jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM task_executions WHERE execution_id=? AND undo_of IS NOT NULL)", Boolean.class, id);
        if (runs.getFirst().finished()) throw new ExecutionService.RunStateException("This run has already finished.");
        if (undoing) throw new ExecutionService.RunStateException("This run has failed and is already being undone.");

        jdbc.update("""
                UPDATE workflow_executions SET cancelled_at=clock_timestamp(), failure_reason=coalesce(failure_reason, 'Cancelled')
                WHERE id=?
                """, id);
        int skipped = jdbc.update("""
                UPDATE task_executions SET status='SKIPPED', finished_at=clock_timestamp(), failure_reason='Run cancelled'
                WHERE execution_id=? AND status='PENDING'
                """, id);
        if (skipped > 0) events.publishEvent(new Transition(TASK_SKIPPED, skipped));
        int failed = jdbc.update("""
                UPDATE task_executions SET status='FAILED', finished_at=clock_timestamp(), next_attempt_at=NULL,
                    failure_reason=failure_reason || ': run cancelled'
                WHERE execution_id=? AND status='RETRY_WAIT'
                """, id);
        if (failed > 0) events.publishEvent(new Transition(TASK_FAILED, failed));
        finalizeRun(id, null);
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    // Only the execution row is locked here. Recheck eligibility in a fresh statement after locking:
    // a heartbeat can extend a lease without locking the execution.
    // A skipped prerequisite counts as finished. After a failure every descendant is skipped in the same
    // transaction, so a pending task never sees a prerequisite that was skipped for that reason.
    private static final String ELIGIBLE = """
            (t.status = 'RUNNING' AND t.lease_until <= statement_timestamp()
             OR (t.status = 'PENDING' OR (t.status = 'RETRY_WAIT' AND t.next_attempt_at <= statement_timestamp()))
                AND NOT EXISTS (
                 SELECT 1 FROM task_dependencies d
                 JOIN task_executions p ON p.execution_id = d.execution_id AND p.task_id = d.prerequisite_id
                 WHERE d.execution_id = t.execution_id AND d.task_id = t.task_id AND p.status NOT IN ('SUCCEEDED','SKIPPED')))
            """;

    @Override
    @Transactional
    public Optional<Claim> claim(String worker, long leaseMillis, int maxClaimsPerAttempt) {
        var runs = jdbc.queryForList("""
                SELECT e.id FROM workflow_executions e
                WHERE e.status IN ('QUEUED','RUNNING') AND EXISTS (
                    SELECT 1 FROM task_executions t WHERE t.execution_id = e.id AND
                """ + ELIGIBLE + """
                ) ORDER BY e.created_at, e.id LIMIT 1 FOR UPDATE OF e SKIP LOCKED
                """, UUID.class);
        if (runs.isEmpty()) return Optional.empty();
        UUID id = runs.getFirst();
        record Candidate(String task, int businessAttempt, int claims, UUID expiredToken, int position, long timeout,
                         String undoOf) {}
        var candidates = jdbc.query("""
                SELECT task_id, business_attempt, claim_in_attempt, claim_token, position, timeout_ms, undo_of
                FROM task_executions t WHERE execution_id = ? AND
                """ + ELIGIBLE + """
                ORDER BY lease_until NULLS LAST, position LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs, row) -> new Candidate(rs.getString(1), rs.getInt(2),
                        rs.getInt(3), rs.getObject(4, UUID.class), rs.getInt(5), rs.getLong(6), rs.getString(7)), id);
        if (candidates.isEmpty()) return Optional.empty();

        var candidate = candidates.getFirst();
        String task = candidate.task();
        boolean recovery = candidate.expiredToken() != null;
        boolean exhausted = recovery && candidate.claims() >= maxClaimsPerAttempt;
        if (recovery) {
            events.publishEvent(new Transition(exhausted ? RECOVERY_EXHAUSTED : LEASE_RECOVERED));
            finishHistory(candidate.expiredToken(), exhausted ? "RECOVERY_EXHAUSTED" : "LEASE_EXPIRED",
                    exhausted ? "Lease recovery limit reached" : "Lease expired");
        }
        if (exhausted) {
            jdbc.update("""
                    UPDATE task_executions SET status='FAILED', failure_reason='Lease recovery limit reached',
                        finished_at=clock_timestamp(), worker_id=NULL, claim_token=NULL, lease_until=NULL
                    WHERE execution_id=? AND task_id=?
                    """, id, task);
            events.publishEvent(new Transition(TASK_FAILED));
            finalizeRun(id, task);
            return Optional.empty();
        }
        var dependencies = jdbc.queryForList("""
                SELECT prerequisite_id FROM task_dependencies
                WHERE execution_id=? AND task_id=? ORDER BY position
                """, String.class, id, task);
        UUID token = UUID.randomUUID();
        int businessAttempt = recovery ? candidate.businessAttempt() : candidate.businessAttempt() + 1;
        int claimInAttempt = recovery ? candidate.claims() + 1 : 1;
        jdbc.update("""
                UPDATE workflow_executions SET status='RUNNING', started_at=clock_timestamp()
                WHERE id=? AND status='QUEUED'
                """, id);
        jdbc.update("""
                UPDATE task_executions SET status='RUNNING', attempt_count=attempt_count+1,
                    business_attempt=?, claim_in_attempt=?, next_attempt_at=NULL, failure_reason=NULL,
                    started_at=coalesce(started_at,clock_timestamp()), worker_id=?, claim_token=?,
                    lease_until=clock_timestamp() + ? * interval '1 millisecond'
                WHERE execution_id=? AND task_id=?
                """, businessAttempt, claimInAttempt, worker, token, leaseMillis, id, task);
        jdbc.update("""
                INSERT INTO task_attempts(claim_token, execution_id, task_id, claim_number, business_attempt,
                                          claim_in_attempt, worker_id)
                SELECT claim_token, execution_id, task_id, attempt_count, business_attempt, claim_in_attempt, worker_id
                FROM task_executions WHERE execution_id=? AND task_id=?
                """, id, task);
        boolean undoing = candidate.undoOf() != null;
        var definition = definition(id, undoing ? candidate.undoOf() : task);
        if (undoing) {
            var undo = definition.undo();
            // Input from a skipped task is reported as missing here, because skipping an undo would hide a problem.
            return Optional.of(new Claim(id, new WorkflowTask(task, dependencies, null, undo.http(), undo.inputs()),
                    worker, token, businessAttempt, candidate.position(), candidate.timeout(), resolve(id, undo.inputs()), null));
        }
        return Optional.of(new Claim(id, new WorkflowTask(task, dependencies, null, definition.http(), definition.inputs(), definition.when()),
                worker, token, businessAttempt, candidate.position(), candidate.timeout(), resolve(id, definition.inputs()),
                skippedSource(id, definition.inputs())));
    }

    // Versions are immutable, so these settings are read from the definition instead of copied into each run.
    private WorkflowTask definition(UUID id, String task) {
        return json(jdbc.queryForObject("""
                SELECT v.tasks->(t.position - 1) FROM workflow_executions e
                JOIN workflow_versions v USING (tenant_id, workflow_id, version)
                JOIN task_executions t ON t.execution_id=e.id WHERE e.id=? AND t.task_id=?
                """, String.class, id, task), WorkflowTask.class);
    }

    private Map<String, JsonNode> resolve(UUID id, Map<String, TaskInput> inputs) {
        if (inputs.isEmpty()) return Map.of();
        var sources = new HashMap<String, JsonNode>(); // the null key holds the input of the run
        var found = new HashMap<String, JsonNode>();
        inputs.forEach((name, input) -> {
            if (!sources.containsKey(input.task())) {
                String source = input.task() == null
                        ? jdbc.queryForObject("SELECT input FROM workflow_executions WHERE id=?", String.class, id)
                        : jdbc.queryForObject("SELECT output FROM task_executions WHERE execution_id=? AND task_id=?",
                                String.class, id, input.task());
                sources.put(input.task(), source == null ? null : json(source, JsonNode.class));
            }
            var source = sources.get(input.task());
            var value = source == null ? null : source.at(input.path());
            if (value != null && !value.isMissingNode()) found.put(name, value);
        });
        return found;
    }

    private String skippedSource(UUID id, Map<String, TaskInput> inputs) {
        for (var input : inputs.values()) {
            if (input.task() != null && jdbc.queryForObject("""
                    SELECT status='SKIPPED' FROM task_executions WHERE execution_id=? AND task_id=?
                    """, Boolean.class, id, input.task())) return input.task();
        }
        return null;
    }

    private <T> T json(String text, Class<T> type) {
        try {
            return json.readValue(text, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot decode stored JSON", error);
        }
    }

    private static final String OWNED = """
            WHERE execution_id=? AND task_id=? AND status='RUNNING' AND worker_id=? AND claim_token=?
              AND business_attempt=? AND lease_until > clock_timestamp()
            """;

    @Override
    public boolean renew(Claim claim, long leaseMillis) {
        return jdbc.update("""
                UPDATE task_executions SET lease_until=clock_timestamp() + ? * interval '1 millisecond'
                """ + OWNED, leaseMillis, claim.executionId(), claim.task().id(), claim.worker(),
                claim.token(), claim.businessAttempt()) == 1;
    }

    @Override
    @Transactional
    public boolean complete(Claim claim, String failure) {
        lockExecution(claim.executionId());
        return finish(claim, failure, failure == null ? "SUCCEEDED" : "PERMANENT_FAILURE");
    }

    @Override
    @Transactional
    public boolean succeed(Claim claim, JsonNode output) {
        lockExecution(claim.executionId());
        if (!finish(claim, null, "SUCCEEDED")) return false;
        if (output != null) {
            jdbc.update("UPDATE task_executions SET output=?::jsonb WHERE execution_id=? AND task_id=?",
                    output.toString(), claim.executionId(), claim.task().id());
        }
        return true;
    }

    @Override
    @Transactional
    public boolean skip(Claim claim, String reason) {
        lockExecution(claim.executionId());
        return finish(claim, "SKIPPED", reason, "SKIPPED");
    }

    private RetryPolicy lockExecution(UUID id) {
        return jdbc.queryForObject("""
                SELECT retry_limit, initial_delay_ms, multiplier, max_delay_ms, jitter
                FROM workflow_executions WHERE id=? FOR UPDATE
                """, (rs, row) -> new RetryPolicy(rs.getInt(1), rs.getLong(2), rs.getDouble(3),
                        rs.getLong(4), rs.getDouble(5)), id);
    }

    @Override
    @Transactional
    public boolean retry(Claim claim) {
        return retry(claim, "Transient handler failure", "RETRY_SCHEDULED",
                "Transient failure: retry limit reached", "RETRIES_EXHAUSTED");
    }

    @Override
    @Transactional
    public boolean retry(Claim claim, String reason) {
        return retry(claim, reason, "RETRY_SCHEDULED", reason + ": retry limit reached", "RETRIES_EXHAUSTED");
    }

    @Override
    @Transactional
    public boolean timeout(Claim claim) {
        String reason = "Timed out after " + claim.timeoutMillis() + " ms";
        boolean recorded = retry(claim, reason, "TIMED_OUT", reason + ": retry limit reached", "TIMED_OUT");
        if (recorded) events.publishEvent(new Transition(TASK_TIMED_OUT));
        return recorded;
    }

    private boolean retry(Claim claim, String reason, String outcome, String finalReason, String finalOutcome) {
        var policy = lockExecution(claim.executionId());
        // Undo tasks keep their retries after a cancellation.
        record Progress(boolean cancelled, int earlierAttempts) {}
        var progress = jdbc.queryForObject("""
                SELECT e.cancelled_at IS NOT NULL AND t.undo_of IS NULL, t.earlier_attempts
                FROM workflow_executions e JOIN task_executions t ON t.execution_id=e.id WHERE e.id=? AND t.task_id=?
                """, (rs, row) -> new Progress(rs.getBoolean(1), rs.getInt(2)), claim.executionId(), claim.task().id());
        int attempt = claim.businessAttempt() - progress.earlierAttempts();
        if (progress.cancelled()) {
            return finish(claim, reason + ": run cancelled", outcome.equals("TIMED_OUT") ? outcome : "PERMANENT_FAILURE");
        }
        if (attempt >= policy.maxAttempts()) {
            return finish(claim, finalReason, finalOutcome);
        }

        long delay = policy.delayMillis(attempt, ThreadLocalRandom.current().nextDouble());
        int changed = jdbc.update("""
                UPDATE task_executions SET status='RETRY_WAIT', failure_reason=?,
                    next_attempt_at=clock_timestamp() + ? * interval '1 millisecond',
                    worker_id=NULL, claim_token=NULL, lease_until=NULL
                """ + OWNED, reason, delay, claim.executionId(), claim.task().id(), claim.worker(),
                claim.token(), claim.businessAttempt());
        if (changed == 0) return false;
        events.publishEvent(new Transition(RETRY_SCHEDULED));
        finishHistory(claim.token(), outcome, reason);
        return true;
    }

    private boolean finish(Claim claim, String failure, String outcome) {
        return finish(claim, failure == null ? "SUCCEEDED" : "FAILED", failure, outcome);
    }

    private boolean finish(Claim claim, String status, String reason, String outcome) {
        UUID id = claim.executionId();
        int changed = jdbc.update("""
                UPDATE task_executions SET status=?, failure_reason=?, finished_at=clock_timestamp(),
                    worker_id=NULL, claim_token=NULL, lease_until=NULL
                """ + OWNED, status, reason, id, claim.task().id(),
                claim.worker(),
                claim.token(), claim.businessAttempt());
        if (changed == 0) return false;
        events.publishEvent(new Transition(switch (status) {
            case "SUCCEEDED" -> TASK_SUCCEEDED;
            case "SKIPPED" -> TASK_SKIPPED;
            default -> TASK_FAILED;
        }));
        finishHistory(claim.token(), outcome, reason);
        finalizeRun(id, status.equals("FAILED") ? claim.task().id() : null);
        return true;
    }

    private void finishHistory(UUID token, String outcome, String failure) {
        int updated = jdbc.update("""
                UPDATE task_attempts a SET outcome=?, failure_reason=?, finished_at=clock_timestamp(),
                    next_attempt_at=t.next_attempt_at
                FROM task_executions t WHERE a.execution_id=t.execution_id AND a.task_id=t.task_id
                    AND a.claim_token=? AND a.outcome='RUNNING'
                """, outcome, failure, token);
        if (updated != 1) throw new IllegalStateException("Active claim history missing");
    }

    // Called only with the parent locked. UNION deduplicates descendants at joins.
    private void finalizeRun(UUID id, String failedTask) {
        if (failedTask != null) {
            int skipped = jdbc.update("""
                    WITH RECURSIVE blocked(task_id) AS (
                        SELECT task_id FROM task_dependencies WHERE execution_id=? AND prerequisite_id=?
                        UNION
                        SELECT d.task_id FROM task_dependencies d JOIN blocked b ON d.prerequisite_id=b.task_id
                        WHERE d.execution_id=?
                    )
                    UPDATE task_executions SET status='SKIPPED', finished_at=clock_timestamp(), failure_reason=?
                    WHERE execution_id=? AND status='PENDING' AND task_id IN (SELECT task_id FROM blocked)
                    """, id, failedTask, id, "Prerequisite failed: " + failedTask, id);
            if (skipped > 0) events.publishEvent(new Transition(TASK_SKIPPED, skipped));
            jdbc.update("""
                    UPDATE workflow_executions e SET failure_reason=CASE
                        WHEN t.undo_of IS NULL THEN coalesce(e.failure_reason, 'Task failed: ' || t.task_id)
                        ELSE e.failure_reason || '. Undo failed: ' || t.undo_of END
                    FROM task_executions t WHERE e.id=? AND t.execution_id=e.id AND t.task_id=?
                    """, id, failedTask);
        }
        if (planUndo(id)) return;
        var terminal = jdbc.queryForList("""
                UPDATE workflow_executions SET finished_at=clock_timestamp(),
                    status=CASE WHEN cancelled_at IS NOT NULL THEN 'CANCELLED'
                        WHEN failure_reason IS NULL THEN 'SUCCEEDED' ELSE 'FAILED' END
                WHERE id=? AND NOT EXISTS (
                    SELECT 1 FROM task_executions WHERE execution_id=? AND status IN ('PENDING','RUNNING','RETRY_WAIT'))
                RETURNING status
                """, String.class, id, id);
        if (!terminal.isEmpty()) {
            events.publishEvent(new Transition(switch (WorkflowStatus.valueOf(terminal.getFirst())) {
                case SUCCEEDED -> WORKFLOW_SUCCEEDED;
                case CANCELLED -> WORKFLOW_CANCELLED;
                default -> WORKFLOW_FAILED;
            }));
        }
    }

    /**
     * Once a failed or cancelled run has nothing left to do, adds an undo task for every finished task that defines one.
     * The run stays RUNNING until they finish. Called with the parent locked, so this happens once.
     */
    private boolean planUndo(UUID id) {
        int planned = jdbc.update("""
                INSERT INTO task_executions(execution_id, task_id, position, timeout_ms, undo_of)
                SELECT e.id, ? || t.task_id, t.position + jsonb_array_length(v.tasks), t.timeout_ms, t.task_id
                FROM workflow_executions e JOIN workflow_versions v USING (tenant_id, workflow_id, version)
                JOIN task_executions t ON t.execution_id=e.id
                WHERE e.id=? AND e.failure_reason IS NOT NULL AND t.status='SUCCEEDED'
                  AND jsonb_typeof(v.tasks->(t.position - 1)->'undo')='object'
                  AND NOT EXISTS (SELECT 1 FROM task_executions o WHERE o.execution_id=e.id
                      AND (o.undo_of IS NOT NULL OR o.status IN ('PENDING','RUNNING','RETRY_WAIT')))
                """, UndoTask.PREFIX, id);
        if (planned == 0) return false;
        // Later work is undone first, even if tasks between the two have nothing to undo.
        jdbc.update("""
                WITH RECURSIVE later(task_id, descendant) AS (
                    SELECT u.undo_of, d.task_id FROM task_executions u
                    JOIN task_dependencies d ON d.execution_id=u.execution_id AND d.prerequisite_id=u.undo_of
                    WHERE u.execution_id=?
                    UNION
                    SELECT l.task_id, d.task_id FROM later l
                    JOIN task_dependencies d ON d.execution_id=? AND d.prerequisite_id=l.descendant
                )
                INSERT INTO task_dependencies(execution_id, task_id, prerequisite_id, position)
                SELECT u.execution_id, ? || l.task_id, u.task_id,
                       row_number() OVER (PARTITION BY l.task_id ORDER BY u.position)
                FROM later l JOIN task_executions u ON u.execution_id=? AND u.undo_of=l.descendant
                """, id, id, UndoTask.PREFIX, id);
        return true;
    }
}
