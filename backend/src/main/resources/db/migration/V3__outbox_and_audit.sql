CREATE TABLE outbox_events (
    event_id uuid PRIMARY KEY,
    execution_id uuid NOT NULL REFERENCES workflow_executions(id),
    task_id text,
    event_type text NOT NULL CHECK (event_type IN ('WORKFLOW_STARTED','WORKFLOW_SUCCEEDED',
        'WORKFLOW_FAILED','TASK_SUCCEEDED','TASK_RETRY_SCHEDULED','TASK_FAILED','TASK_SKIPPED')),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    occurred_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','CLAIMED','FAILED','PUBLISHED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz DEFAULT clock_timestamp(),
    claim_token uuid UNIQUE,
    lease_until timestamptz,
    published_at timestamptz,
    last_error text,
    FOREIGN KEY (execution_id, task_id) REFERENCES task_executions(execution_id, task_id),
    CHECK ((task_id IS NULL) = (event_type LIKE 'WORKFLOW%')),
    CHECK ((status = 'CLAIMED') = (claim_token IS NOT NULL)),
    CHECK ((status = 'CLAIMED') = (lease_until IS NOT NULL)),
    CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL)),
    CHECK ((status IN ('PENDING','FAILED')) = (next_attempt_at IS NOT NULL))
);
CREATE INDEX outbox_due ON outbox_events(next_attempt_at, event_id) WHERE status IN ('PENDING','FAILED');
CREATE INDEX outbox_expired ON outbox_events(lease_until, event_id) WHERE status='CLAIMED';
CREATE INDEX outbox_execution ON outbox_events(execution_id, occurred_at, event_id);

-- AFTER UPDATE fires only for matched rows. The WHEN clauses also exclude same-state writes.
CREATE FUNCTION enqueue_transition() RETURNS trigger LANGUAGE plpgsql
    SET search_path FROM CURRENT SET timezone = 'UTC' AS $$
DECLARE
    eid uuid := gen_random_uuid();
    occurred timestamptz := clock_timestamp();
    run_id uuid;
    task text;
    kind text;
    details jsonb;
BEGIN
    IF TG_TABLE_NAME = 'workflow_executions' THEN
        run_id := NEW.id;
        kind := CASE NEW.status WHEN 'RUNNING' THEN 'WORKFLOW_STARTED' ELSE 'WORKFLOW_' || NEW.status END;
        details := jsonb_build_object('workflowId', NEW.workflow_id, 'version', NEW.version);
    ELSE
        run_id := NEW.execution_id;
        task := NEW.task_id;
        kind := CASE NEW.status WHEN 'RETRY_WAIT' THEN 'TASK_RETRY_SCHEDULED' ELSE 'TASK_' || NEW.status END;
        details := jsonb_build_object('attemptCount', NEW.attempt_count, 'businessAttempt', NEW.business_attempt,
                                      'nextAttemptAt', NEW.next_attempt_at);
    END IF;
    details := details || jsonb_build_object('status', NEW.status, 'failureReason', NEW.failure_reason);
    INSERT INTO outbox_events(event_id, execution_id, task_id, event_type, schema_version, occurred_at, payload)
    VALUES (eid, run_id, task, kind, 1, occurred,
        jsonb_build_object('eventId', eid, 'executionId', run_id, 'taskId', task, 'eventType', kind,
                           'schemaVersion', 1, 'occurredAt', occurred, 'data', details));
    RETURN NEW;
END;
$$;

CREATE TRIGGER workflow_outbox AFTER UPDATE OF status ON workflow_executions
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION enqueue_transition();
CREATE TRIGGER task_outbox AFTER UPDATE OF status ON task_executions
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status AND
        NEW.status IN ('SUCCEEDED','FAILED','SKIPPED','RETRY_WAIT'))
    EXECUTE FUNCTION enqueue_transition();

CREATE TABLE audit_events (
    event_id uuid PRIMARY KEY,
    execution_id uuid NOT NULL REFERENCES workflow_executions(id),
    occurred_at timestamptz NOT NULL,
    payload jsonb NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX audit_history ON audit_events(execution_id, occurred_at, event_id);

CREATE TABLE audit_rejections (
    topic text NOT NULL,
    partition_id integer NOT NULL,
    record_offset bigint NOT NULL,
    reason text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (topic, partition_id, record_offset)
);
