package com.flowgrid.execution;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class SimulatedPaymentProvider {
    private final JdbcTemplate jdbc;

    public SimulatedPaymentProvider(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID charge(String key, long amountCents) {
        if (key == null || key.isBlank() || amountCents <= 0) throw new IllegalArgumentException("Invalid charge");
        // The only variable input is an integer amount in synthetic USD cents.
        String fingerprint = "charge:v1:USD:" + amountCents;
        UUID receipt = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO simulated_payments(idempotency_key, request_fingerprint, receipt_id, amount_cents)
                VALUES (?, ?, ?, ?) ON CONFLICT (idempotency_key) DO NOTHING
                """, key, fingerprint, receipt, amountCents);
        if (inserted == 1) return receipt;
        // At READ COMMITTED this new statement sees the winning transaction after a concurrent insert.
        return jdbc.queryForObject("""
                SELECT request_fingerprint, receipt_id FROM simulated_payments WHERE idempotency_key=?
                """, (rs, row) -> {
            if (!fingerprint.equals(rs.getString(1))) throw new InputMismatchException();
            return rs.getObject(2, UUID.class);
        }, key);
    }

    /** Repeating a refund changes nothing. Returns null if there was no such charge. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID refund(String key) {
        var receipts = jdbc.queryForList("""
                UPDATE simulated_payments SET refunded_at=coalesce(refunded_at, clock_timestamp())
                WHERE idempotency_key=? RETURNING receipt_id
                """, UUID.class, key);
        return receipts.isEmpty() ? null : receipts.getFirst();
    }

    public static final class InputMismatchException extends RuntimeException {}
}
