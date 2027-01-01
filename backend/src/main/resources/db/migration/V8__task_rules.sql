-- A claim can now end because the rule of its task was false.
ALTER TABLE task_attempts
    DROP CONSTRAINT task_attempts_outcome_check,
    ADD CONSTRAINT task_attempts_outcome_check CHECK (outcome IN
        ('RUNNING','SUCCEEDED','PERMANENT_FAILURE','RETRY_SCHEDULED','RETRIES_EXHAUSTED',
         'LEASE_EXPIRED','RECOVERY_EXHAUSTED','TIMED_OUT','SKIPPED'));
