-- cancelled_at is set when a user asks. The run becomes CANCELLED once running and undo tasks have finished.
ALTER TABLE workflow_executions
    ADD COLUMN cancelled_at timestamptz,
    DROP CONSTRAINT workflow_executions_status_check,
    DROP CONSTRAINT workflow_executions_check,
    DROP CONSTRAINT workflow_executions_check1,
    ADD CONSTRAINT workflow_executions_status_check
        CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELLED')),
    -- A run can be cancelled before it starts.
    ADD CONSTRAINT workflow_executions_started_check
        CHECK (status = 'CANCELLED' OR (status = 'QUEUED') = (started_at IS NULL)),
    ADD CONSTRAINT workflow_executions_finished_check
        CHECK ((status IN ('SUCCEEDED','FAILED','CANCELLED')) = (finished_at IS NOT NULL)),
    ADD CONSTRAINT workflow_executions_cancelled_check
        CHECK (status <> 'CANCELLED' OR cancelled_at IS NOT NULL);
ALTER TABLE outbox_events
    DROP CONSTRAINT outbox_events_event_type_check,
    ADD CONSTRAINT outbox_events_event_type_check CHECK (event_type IN ('WORKFLOW_STARTED','WORKFLOW_SUCCEEDED',
        'WORKFLOW_FAILED','WORKFLOW_CANCELLED','TASK_SUCCEEDED','TASK_RETRY_SCHEDULED','TASK_FAILED','TASK_SKIPPED'));
