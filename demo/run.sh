#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
case "${1:-}" in
  ui) cd frontend; FLOWGRID_API_PORT=38080 exec npm run dev -- --mode demo --port 35173 ;;
  up|down|check|proof) ;;
  *) echo "Usage: sh demo/run.sh up|ui|check|proof|down" >&2; exit 2 ;;
esac

private=.private/demo
if [ "$1" = up ]; then
  test -f backend/target/flowgrid-backend-0.1.0-SNAPSHOT.jar || {
    echo 'Build first with (cd backend && ./mvnw verify)' >&2; exit 1;
  }
  mkdir -p "$private"
  # Only redirect URIs and placeholders are present in the import template.
  sed 's/127\.0\.0\.1:5173/127.0.0.1:35173/g' infrastructure/keycloak/flowgrid-realm.json > "$private/realm.json"
  if [ ! -e "$private/demo.env" ]; then
    (umask 077
     set -C
     sed -n 's/^\([A-Z_]*PASSWORD\)=$/\1/p' .env.example | while read -r var; do
       value=$(openssl rand -hex 24)
       printf '%s=%s\n' "$var" "$value"
     done > "$private/demo.env")
  fi
fi
test -f "$private/demo.env" || { echo 'Run sh demo/run.sh up first' >&2; exit 1; }
if [ "$1" = check ]; then
  . "$private/demo.env"
  export FLOWGRID_NORTH_ADMIN_PASSWORD FLOWGRID_SOUTH_ADMIN_PASSWORD
  cd frontend
  FLOWGRID_DEMO=1 exec npm run smoke
fi

compose_demo() {
  docker compose --env-file "$private/demo.env" -p flowgrid-demo -f infrastructure/compose.yaml \
    -f demo/compose.yaml --profile monitoring "$@"
}
demo_sql() {
  compose_demo exec -T postgres psql -X -U flowgrid -v ON_ERROR_STOP=1
}
case "$1" in
  up)
    compose_demo up -d --wait
    attempts=0
    until curl -fs http://127.0.0.1:38080/actuator/health >/dev/null; do
      attempts=$((attempts+1))
      if [ "$attempts" -ge 60 ]; then echo 'API did not become healthy' >&2; exit 1; fi
      sleep 2
    done
    sed 's/127\.0\.0\.1:8180/127.0.0.1:38180/g' infrastructure/keycloak/memberships.psql | demo_sql
    echo 'Demo ready. Run sh demo/run.sh ui in another terminal.'
    ;;
  down) compose_demo down ;;
  proof)
    demo_sql <<'SQL'
WITH recent AS (
  SELECT id, workflow_id, version, status
  FROM workflow_executions WHERE tenant_id='demo-north'
  ORDER BY created_at DESC, id DESC LIMIT 5
)
SELECT r.*,
  (SELECT count(*) FROM task_attempts WHERE execution_id=r.id AND task_id='payment') AS payment_claims,
  (SELECT count(*) FROM simulated_payments WHERE idempotency_key=r.id::text||':payment') AS effects,
  (SELECT count(*) FROM audit_events WHERE execution_id=r.id) AS audited,
  (SELECT i.started_at < n.finished_at AND n.started_at < i.finished_at
   FROM task_executions i JOIN task_executions n USING(execution_id)
   WHERE i.execution_id=r.id AND i.task_id='invoice' AND n.task_id='notification') AS overlapped
FROM recent r;
SQL
    ;;
esac
