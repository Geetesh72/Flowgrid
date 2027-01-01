-- Attempts made before a user retried the run. They stay in the history but do not count against the retry limit.
ALTER TABLE task_executions
    ADD COLUMN earlier_attempts integer NOT NULL DEFAULT 0 CHECK (earlier_attempts BETWEEN 0 AND business_attempt);
ALTER TABLE outbox_events
    DROP CONSTRAINT outbox_events_event_type_check,
    ADD CONSTRAINT outbox_events_event_type_check CHECK (event_type IN ('WORKFLOW_STARTED','WORKFLOW_RESUMED',
        'WORKFLOW_SUCCEEDED','WORKFLOW_FAILED','WORKFLOW_CANCELLED','TASK_SUCCEEDED','TASK_RETRY_SCHEDULED',
        'TASK_FAILED','TASK_SKIPPED'));

-- Same as before, except that a run returning to RUNNING is reported as resumed.
CREATE OR REPLACE FUNCTION enqueue_transition() RETURNS trigger LANGUAGE plpgsql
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
        kind := CASE WHEN NEW.status <> 'RUNNING' THEN 'WORKFLOW_' || NEW.status
                     WHEN OLD.status = 'QUEUED' THEN 'WORKFLOW_STARTED' ELSE 'WORKFLOW_RESUMED' END;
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
