CREATE TABLE tenants (
    id text PRIMARY KEY CHECK (btrim(id) <> '')
);
CREATE TABLE tenant_memberships (
    issuer text NOT NULL CHECK (btrim(issuer) <> ''),
    subject text NOT NULL CHECK (btrim(subject) <> ''),
    tenant_id text NOT NULL REFERENCES tenants(id),
    PRIMARY KEY (issuer, subject)
);
CREATE INDEX membership_tenant ON tenant_memberships(tenant_id);
INSERT INTO tenants VALUES ('demo-north'), ('demo-south');

-- The migration alone assigns legacy rows to demo-north. No runtime defaults.
ALTER TABLE workflow_executions DROP CONSTRAINT workflow_executions_workflow_id_version_fkey;
ALTER TABLE workflow_versions DROP CONSTRAINT workflow_versions_workflow_id_fkey;
ALTER TABLE workflows ADD COLUMN tenant_id text NOT NULL DEFAULT 'demo-north' REFERENCES tenants(id),
    DROP CONSTRAINT workflows_pkey;
ALTER TABLE workflows ALTER COLUMN tenant_id DROP DEFAULT, ADD PRIMARY KEY (tenant_id,id);
ALTER TABLE workflow_versions ADD COLUMN tenant_id text NOT NULL DEFAULT 'demo-north',
    DROP CONSTRAINT workflow_versions_pkey;
ALTER TABLE workflow_versions ALTER COLUMN tenant_id DROP DEFAULT,
    ADD PRIMARY KEY (tenant_id,workflow_id,version),
    ADD FOREIGN KEY (tenant_id,workflow_id) REFERENCES workflows(tenant_id,id);
ALTER TABLE workflow_executions ADD COLUMN tenant_id text NOT NULL DEFAULT 'demo-north';
ALTER TABLE workflow_executions ALTER COLUMN tenant_id DROP DEFAULT,
    ADD FOREIGN KEY (tenant_id,workflow_id,version) REFERENCES workflow_versions(tenant_id,workflow_id,version);

-- Child tables inherit ownership through their existing globally unique execution FK.
CREATE FUNCTION protect_execution_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Execution binding is immutable';
END;
$$;
CREATE TRIGGER immutable_execution_binding BEFORE UPDATE OF id,tenant_id,workflow_id,version
    ON workflow_executions FOR EACH ROW EXECUTE FUNCTION protect_execution_binding();

DROP INDEX dashboard_recent, dashboard_workflow, dashboard_version, dashboard_status, execution_version;
CREATE INDEX tenant_recent ON workflow_executions(tenant_id,created_at DESC,id DESC);
CREATE INDEX tenant_workflow ON workflow_executions(tenant_id,workflow_id,created_at DESC,id DESC);
CREATE INDEX tenant_version ON workflow_executions(tenant_id,workflow_id,version,created_at DESC,id DESC);
CREATE INDEX tenant_status ON workflow_executions(tenant_id,status,created_at DESC,id DESC);
