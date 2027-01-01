-- A client may name a start request, so repeating it returns the first run instead of creating another.
ALTER TABLE workflow_executions
    ADD COLUMN start_key text,
    ADD COLUMN start_fingerprint text,
    ADD CONSTRAINT start_key_check CHECK ((start_key IS NULL) = (start_fingerprint IS NULL));
CREATE UNIQUE INDEX tenant_start_key ON workflow_executions(tenant_id, start_key) WHERE start_key IS NOT NULL;
