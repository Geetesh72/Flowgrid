package com.flowgrid.events;

import com.flowgrid.monitoring.RuntimeMetrics;
import com.flowgrid.monitoring.RuntimeMetrics.Delivery;
import com.flowgrid.monitoring.TraceScope;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "flowgrid.events.enabled", havingValue = "true")
public class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private final RuntimeMetrics metrics;
    private final TraceScope traces;
    private final OutboxStore store;
    private final KafkaTemplate<String, String> producer;
    private final String topic;

    public OutboxRelay(RuntimeMetrics metrics, TraceScope traces, OutboxStore store, KafkaTemplate<String, String> producer,
                       @Value("${flowgrid.events.topic}") String topic) {
        this.metrics = metrics;
        this.traces = traces;
        this.store = store;
        this.producer = producer;
        this.topic = topic;
    }

    public boolean publishOne() {
        var next = store.claim();
        if (next.isEmpty()) return false;
        var event = next.get();
        try (var span = traces.open("kafka.publish").event(event.id()).execution(java.util.UUID.fromString(event.key()))) {
            return send(event, span);
        }
    }

    private boolean send(OutboxStore.Claim event, TraceScope.Scope span) {
        long start = System.nanoTime();
        // Claim transaction has committed. Only the relay thread waits for Kafka.
        try {
            producer.send(topic, event.key(), event.payload()).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            metrics.kafka(Delivery.INTERRUPTED, start);
            span.logResult("send_interrupted");
            Thread.currentThread().interrupt();
            return false; // Uncertain outcome. Recovery uses the original UUID after lease expiry.
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            metrics.kafka(Delivery.FAILED, start);
            span.logResult("send_failed");
            String reason = (error.getCause() == null ? error : error.getCause()).getClass().getSimpleName();
            boolean retained = store.failed(event, reason);
            log.warn("Kafka send failed for event {} attempt {} ({}), retry recorded={}",
                    event.id(), event.attempts(), reason, retained);
            return false;
        }
        metrics.kafka(Delivery.ACK, start);
        span.logResult("broker_ack");
        if (!traces.database("mark_published", () -> store.published(event))) {
            log.warn("Acknowledged event {} lost its lease and may be delivered again", event.id());
        }
        return true;
    }
}
