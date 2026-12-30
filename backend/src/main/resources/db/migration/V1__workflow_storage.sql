CREATE TABLE workflows (
    id text PRIMARY KEY
);

CREATE TABLE workflow_versions (
    workflow_id text NOT NULL REFERENCES workflows(id),
    version integer NOT NULL CHECK (version > 0),
    name text NOT NULL,
    tasks jsonb NOT NULL CHECK (jsonb_typeof(tasks) = 'array' AND jsonb_array_length(tasks) > 0),
    created_at timestamptz NOT NULL,
    PRIMARY KEY (workflow_id, version)
);

CREATE FUNCTION immutable_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Workflow versions are immutable';
END;
$$;
CREATE TRIGGER protect_version BEFORE UPDATE OR DELETE ON workflow_versions
    FOR EACH ROW EXECUTE FUNCTION immutable_version();

CREATE TABLE workflow_executions (
    id uuid PRIMARY KEY,
    workflow_id text NOT NULL,
    version integer NOT NULL,
    status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    started_at timestamptz,
    finished_at timestamptz,
    failure_reason text,
    FOREIGN KEY (workflow_id, version) REFERENCES workflow_versions(workflow_id, version),
    CHECK ((status = 'QUEUED') = (started_at IS NULL)),
    CHECK ((status IN ('SUCCEEDED','FAILED')) = (finished_at IS NOT NULL))
);
CREATE INDEX execution_version ON workflow_executions(workflow_id, version);
CREATE INDEX active_executions ON workflow_executions(created_at, id)
    WHERE status IN ('QUEUED','RUNNING');

CREATE TABLE task_executions (
    execution_id uuid NOT NULL REFERENCES workflow_executions(id),
    task_id text NOT NULL,
    position integer NOT NULL,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RUNNING','SUCCEEDED','FAILED','SKIPPED')),
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    started_at timestamptz,
    finished_at timestamptz,
    failure_reason text,
    worker_id text,
    claim_token uuid UNIQUE,
    lease_until timestamptz,
    PRIMARY KEY (execution_id, task_id),
    UNIQUE (execution_id, position),
    CHECK ((status IN ('SUCCEEDED','FAILED','SKIPPED')) = (finished_at IS NOT NULL)),
    CHECK ((status = 'RUNNING') = (claim_token IS NOT NULL)),
    CHECK ((status = 'RUNNING') = (worker_id IS NOT NULL)),
    CHECK ((status = 'RUNNING') = (lease_until IS NOT NULL))
);
CREATE INDEX pending_tasks ON task_executions(execution_id, position) WHERE status = 'PENDING';
CREATE INDEX expiring_tasks ON task_executions(lease_until, execution_id) WHERE status = 'RUNNING';

CREATE TABLE task_dependencies (
    execution_id uuid NOT NULL,
    task_id text NOT NULL,
    prerequisite_id text NOT NULL,
    position integer NOT NULL,
    PRIMARY KEY (execution_id, task_id, prerequisite_id),
    FOREIGN KEY (execution_id, task_id) REFERENCES task_executions(execution_id, task_id),
    FOREIGN KEY (execution_id, prerequisite_id) REFERENCES task_executions(execution_id, task_id),
    CHECK (task_id <> prerequisite_id)
);
CREATE INDEX downstream ON task_dependencies(execution_id, prerequisite_id);
