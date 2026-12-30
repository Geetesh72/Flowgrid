-- Existing executions predate retry policies and retain their one-business-attempt behavior.
ALTER TABLE workflow_executions
    ADD COLUMN retry_limit integer NOT NULL DEFAULT 1 CHECK (retry_limit BETWEEN 1 AND 1000),
    ADD COLUMN initial_delay_ms bigint NOT NULL DEFAULT 1000 CHECK (initial_delay_ms > 0),
    ADD COLUMN multiplier double precision NOT NULL DEFAULT 2 CHECK (multiplier >= 1 AND multiplier < 'Infinity'),
    ADD COLUMN max_delay_ms bigint NOT NULL DEFAULT 30000 CHECK (max_delay_ms BETWEEN initial_delay_ms AND 86400000),
    ADD COLUMN jitter double precision NOT NULL DEFAULT 0.2 CHECK (jitter BETWEEN 0 AND 1);

ALTER TABLE task_executions
    DROP CONSTRAINT task_executions_status_check,
    ADD CONSTRAINT task_executions_status_check
        CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','SUCCEEDED','FAILED','SKIPPED')),
    ADD COLUMN next_attempt_at timestamptz,
    ADD COLUMN business_attempt integer NOT NULL DEFAULT 0 CHECK (business_attempt >= 0),
    ADD COLUMN claim_in_attempt integer NOT NULL DEFAULT 0 CHECK (claim_in_attempt >= 0),
    ADD CHECK ((status = 'RETRY_WAIT') = (next_attempt_at IS NOT NULL));

UPDATE task_executions SET business_attempt=1, claim_in_attempt=attempt_count WHERE attempt_count > 0;
CREATE INDEX due_retries ON task_executions(next_attempt_at, execution_id) WHERE status='RETRY_WAIT';

CREATE TABLE task_attempts (
    claim_token uuid PRIMARY KEY,
    execution_id uuid NOT NULL,
    task_id text NOT NULL,
    claim_number integer NOT NULL CHECK (claim_number > 0),
    business_attempt integer NOT NULL CHECK (business_attempt > 0),
    claim_in_attempt integer NOT NULL CHECK (claim_in_attempt > 0),
    worker_id text NOT NULL,
    claimed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    outcome text NOT NULL DEFAULT 'RUNNING' CHECK (outcome IN
        ('RUNNING','SUCCEEDED','PERMANENT_FAILURE','RETRY_SCHEDULED','RETRIES_EXHAUSTED',
         'LEASE_EXPIRED','RECOVERY_EXHAUSTED')),
    failure_reason text,
    next_attempt_at timestamptz,
    FOREIGN KEY (execution_id, task_id) REFERENCES task_executions(execution_id, task_id),
    UNIQUE (execution_id, task_id, claim_number),
    CHECK ((outcome='RUNNING') = (finished_at IS NULL)),
    CHECK ((outcome='RETRY_SCHEDULED') = (next_attempt_at IS NOT NULL))
);

-- V1 retained only the first start time and current ownership. Earlier tokens cannot be reconstructed.
INSERT INTO task_attempts(claim_token, execution_id, task_id, claim_number, business_attempt,
                          claim_in_attempt, worker_id, claimed_at)
SELECT claim_token, execution_id, task_id, attempt_count, business_attempt, claim_in_attempt,
       worker_id, started_at FROM task_executions WHERE status='RUNNING';

-- Separate provider ledger, deliberately independent of scheduler rows.
CREATE TABLE simulated_payments (
    idempotency_key text PRIMARY KEY,
    request_fingerprint text NOT NULL,
    receipt_id uuid NOT NULL UNIQUE,
    amount_cents bigint NOT NULL CHECK (amount_cents > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
