-- Each run keeps the limit it started with. Tasks created before this migration had no limit,
-- so they get the longest one allowed instead of a surprise failure.
ALTER TABLE task_executions
    ADD COLUMN timeout_ms bigint NOT NULL DEFAULT 86400000 CHECK (timeout_ms BETWEEN 1 AND 86400000);
ALTER TABLE task_executions ALTER COLUMN timeout_ms DROP DEFAULT;

-- A timed out attempt either schedules a retry or is the last one, so its next attempt is optional.
ALTER TABLE task_attempts
    DROP CONSTRAINT task_attempts_outcome_check,
    DROP CONSTRAINT task_attempts_check1,
    ADD CONSTRAINT task_attempts_outcome_check CHECK (outcome IN
        ('RUNNING','SUCCEEDED','PERMANENT_FAILURE','RETRY_SCHEDULED','RETRIES_EXHAUSTED',
         'LEASE_EXPIRED','RECOVERY_EXHAUSTED','TIMED_OUT')),
    ADD CONSTRAINT task_attempts_next_attempt_check CHECK
        (outcome = 'TIMED_OUT' OR (outcome = 'RETRY_SCHEDULED') = (next_attempt_at IS NOT NULL));
