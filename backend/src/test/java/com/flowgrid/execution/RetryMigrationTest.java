package com.flowgrid.execution;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class RetryMigrationTest extends PostgresExecutionFixture {
    @Test
    void v1ActiveOwnerAndLeaseCountSurviveUpgrade() {
        var dataSource = jdbc.getDataSource();
        Flyway.configure().dataSource(dataSource).schemas("upgrade").target("1").load().migrate();
        UUID id = UUID.randomUUID();
        UUID token = UUID.randomUUID();
        jdbc.update("INSERT INTO upgrade.workflows VALUES ('old')");
        jdbc.update("""
                INSERT INTO upgrade.workflow_versions VALUES
                ('old',1,'Old','[{"id":"payment","dependsOn":[]}]',clock_timestamp())
                """);
        jdbc.update("""
                INSERT INTO upgrade.workflow_executions(id,workflow_id,version,status,started_at)
                VALUES (?,'old',1,'RUNNING',clock_timestamp())
                """, id);
        jdbc.update("""
                INSERT INTO upgrade.task_executions(execution_id,task_id,position,status,attempt_count,
                                                     started_at,worker_id,claim_token,lease_until)
                VALUES (?,'payment',1,'RUNNING',2,clock_timestamp(),'worker',?,clock_timestamp()+interval '10 seconds')
                """, id, token);
        Flyway.configure().dataSource(dataSource).schemas("upgrade").load().migrate();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM upgrade.task_attempts a
                JOIN upgrade.task_executions t USING (execution_id,task_id,claim_token)
                JOIN upgrade.workflow_executions e ON e.id=t.execution_id
                WHERE a.claim_token=? AND a.outcome='RUNNING' AND a.business_attempt=1
                    AND a.claim_in_attempt=2 AND t.attempt_count=2 AND e.retry_limit=1
                """, Integer.class, token)).isOne();
    }
}
