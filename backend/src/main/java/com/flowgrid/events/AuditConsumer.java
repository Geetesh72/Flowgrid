package com.flowgrid.events;

import com.flowgrid.monitoring.RuntimeMetrics;
import com.flowgrid.monitoring.RuntimeMetrics.Delivery;
import com.flowgrid.monitoring.TraceScope;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "flowgrid.events.enabled", havingValue = "true")
class AuditConsumer {
    private final RuntimeMetrics metrics;
    private final TraceScope traces;
    private final AuditHistory history;

    AuditConsumer(RuntimeMetrics metrics, TraceScope traces, AuditHistory history) {
        this.metrics = metrics;
        this.traces = traces;
        this.history = history;
    }

    @KafkaListener(topics = "${flowgrid.events.topic}", groupId = "${spring.kafka.consumer.group-id}")
    public void consume(ConsumerRecord<String, byte[]> record) {
        // RECORD ack mode commits the offset only after this database transaction returns.
        long start = System.nanoTime();
        try (var span = traces.open("kafka.consume")) {
            var receipt = traces.database("audit", () -> history.record(record.key(), record.value(),
                    record.topic(), record.partition(), record.offset()));
            if (receipt.eventId() != null) span.event(receipt.eventId()).execution(receipt.executionId());
            span.logResult(receipt.result().name());
            metrics.kafka(receipt.result(), start);
        } catch (RuntimeException failure) {
            metrics.kafka(Delivery.CONSUMER_ERROR, start);
            throw failure;
        }
    }
}
