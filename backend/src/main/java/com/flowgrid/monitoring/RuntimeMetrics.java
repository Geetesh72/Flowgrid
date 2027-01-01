package com.flowgrid.monitoring;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class RuntimeMetrics {
    public enum Change {
        ADMITTED, WORKFLOW_SUCCEEDED, WORKFLOW_FAILED, WORKFLOW_CANCELLED, WORKFLOW_RESUMED, TASK_SUCCEEDED, TASK_FAILED,
        TASK_SKIPPED, RETRY_SCHEDULED, LEASE_RECOVERED, RECOVERY_EXHAUSTED, TASK_TIMED_OUT
    }
    public record Transition(Change change, int count) {
        public Transition(Change change) { this(change, 1); }
    }

    private final MeterRegistry meters;
    private final AtomicInteger busy = new AtomicInteger();
    private final JdbcTemplate jdbc;
    private record Snapshot(double pending, double waiting, double backlog, double failed) {}
    private Snapshot last;
    private long refreshed;

    public RuntimeMetrics(MeterRegistry meters, JdbcTemplate jdbc, @Value("${flowgrid.execution.workers}") int workers) {
        this.meters = meters;
        this.jdbc = jdbc;
        for (Change change : Change.values()) meters.counter("flowgrid.transitions", "change", change.name());
        Gauge.builder("flowgrid.workers.capacity", () -> workers).register(meters);
        meters.gauge("flowgrid.workers.busy", busy);
        Gauge.builder("flowgrid.tasks.pending", this, m -> m.snapshot().pending()).register(meters);
        Gauge.builder("flowgrid.tasks.retry.wait", this, m -> m.snapshot().waiting()).register(meters);
        Gauge.builder("flowgrid.outbox.backlog", this, m -> m.snapshot().backlog()).register(meters);
        Gauge.builder("flowgrid.outbox.failed", this, m -> m.snapshot().failed()).register(meters);
    }

    // One read per scrape, outside worker and outbox transactions. TTL also coalesces concurrent scrapes.
    private synchronized Snapshot snapshot() {
        if (last == null || System.nanoTime() - refreshed > TimeUnit.SECONDS.toNanos(2)) {
            try {
                last = jdbc.queryForObject("""
                        SELECT (SELECT count(*) FROM task_executions WHERE status='PENDING'),
                               (SELECT count(*) FROM task_executions WHERE status='RETRY_WAIT'),
                               (SELECT count(*) FROM outbox_events WHERE status IN ('PENDING','CLAIMED','FAILED')),
                               (SELECT count(*) FROM outbox_events WHERE status='FAILED')
                        """, (rs, row) -> new Snapshot(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
            } catch (org.springframework.dao.DataAccessException unavailable) {
                last = new Snapshot(Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            }
            refreshed = System.nanoTime();
        }
        return last;
    }

    @TransactionalEventListener
    public void committed(Transition event) {
        meters.counter("flowgrid.transitions", "change", event.change().name()).increment(event.count());
    }

    public long workerStarted() {
        busy.incrementAndGet();
        return System.nanoTime();
    }

    public void workerFinished(long start) {
        busy.decrementAndGet();
        Timer.builder("flowgrid.task.duration").publishPercentileHistogram().register(meters)
                .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
    }

    public enum Delivery { ACK, FAILED, INTERRUPTED, RECORDED, DUPLICATE, REJECTED, CONSUMER_ERROR }
    public void kafka(Delivery delivery, long started) {
        meters.timer("flowgrid.kafka.delivery", "result", delivery.name())
                .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }
}
