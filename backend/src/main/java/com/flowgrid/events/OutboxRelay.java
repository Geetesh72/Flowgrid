package com.flowgrid.events;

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
    private final OutboxStore store;
    private final KafkaTemplate<String, String> producer;
    private final String topic;

    public OutboxRelay(OutboxStore store, KafkaTemplate<String, String> producer,
                       @Value("${flowgrid.events.topic}") String topic) {
        this.store = store;
        this.producer = producer;
        this.topic = topic;
    }

    public boolean publishOne() {
        var next = store.claim();
        if (next.isEmpty()) return false;
        var event = next.get();
        // Claim transaction has committed. Only the relay thread waits for Kafka.
        try {
            producer.send(topic, event.key(), event.payload()).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false; // Uncertain outcome. Recovery uses the original UUID after lease expiry.
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            String reason = (error.getCause() == null ? error : error.getCause()).getClass().getSimpleName();
            boolean retained = store.failed(event, reason);
            log.warn("Kafka send failed for event {} attempt {} ({}), retry recorded={}",
                    event.id(), event.attempts(), reason, retained);
            return false;
        }
        if (!store.published(event)) {
            log.warn("Acknowledged event {} lost its lease and may be delivered again", event.id());
        }
        return true;
    }
}
