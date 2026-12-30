-- All execution statuses are visible to the dashboard, including terminal runs.
CREATE INDEX dashboard_recent ON workflow_executions(created_at DESC, id DESC);
CREATE INDEX dashboard_workflow ON workflow_executions(workflow_id, created_at DESC, id DESC);
CREATE INDEX dashboard_version ON workflow_executions(workflow_id, version, created_at DESC, id DESC);
CREATE INDEX dashboard_status ON workflow_executions(status, created_at DESC, id DESC);
