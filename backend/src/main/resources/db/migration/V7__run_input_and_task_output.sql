-- Both are optional and size limited by the application. Neither is copied into outbox events.
ALTER TABLE workflow_executions ADD COLUMN input jsonb CHECK (jsonb_typeof(input) = 'object');
ALTER TABLE task_executions ADD COLUMN output jsonb,
    ADD CONSTRAINT task_executions_output_check CHECK (output IS NULL OR status = 'SUCCEEDED');
