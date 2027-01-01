-- When a run fails, one extra task is added for each finished task that can be undone.
-- It is an ordinary task, so claims, leases, retries, time limits and events all apply to it.
ALTER TABLE task_executions
    ADD COLUMN undo_of text,
    ADD CONSTRAINT task_executions_undo_of_fkey FOREIGN KEY (execution_id, undo_of)
        REFERENCES task_executions(execution_id, task_id),
    ADD CONSTRAINT task_executions_undo_of_key UNIQUE (execution_id, undo_of);
ALTER TABLE simulated_payments ADD COLUMN refunded_at timestamptz;
