package com.flowgrid.events;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OutboxStore {
    public record Claim(UUID id, UUID token, String key, String payload, int attempts) {}

    private final JdbcTemplate jdbc;

    public OutboxStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Optional<Claim> claim() {
        return jdbc.query("""
                WITH candidate AS (
                    SELECT event_id FROM outbox_events
                    WHERE (status IN ('PENDING','FAILED') AND next_attempt_at <= statement_timestamp())
                       OR (status='CLAIMED' AND lease_until <= statement_timestamp())
                    ORDER BY coalesce(next_attempt_at, lease_until), event_id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_events o SET status='CLAIMED', attempts=attempts+1,
                    claim_token=gen_random_uuid(), lease_until=clock_timestamp()+interval '30 seconds',
                    next_attempt_at=NULL
                FROM candidate c WHERE o.event_id=c.event_id
                RETURNING o.event_id, o.claim_token, o.execution_id, o.payload, o.attempts
                """, (rs, row) -> new Claim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getString(4), rs.getInt(5))).stream().findFirst();
    }

    private static final String OWNED = """
            WHERE event_id=? AND status='CLAIMED' AND claim_token=? AND lease_until>clock_timestamp()
            """;

    public boolean published(Claim claim) {
        return jdbc.update("""
                UPDATE outbox_events SET status='PUBLISHED', published_at=clock_timestamp(),
                    claim_token=NULL, lease_until=NULL, last_error=NULL
                """ + OWNED, claim.id(), claim.token()) == 1;
    }

    public boolean failed(Claim claim, String error) {
        return jdbc.update("""
                UPDATE outbox_events SET status='FAILED', last_error=?, claim_token=NULL, lease_until=NULL,
                    next_attempt_at=clock_timestamp() + least(60, power(2,least(6,attempts-1))) * interval '1 second'
                """ + OWNED, error, claim.id(), claim.token()) == 1;
    }
}
