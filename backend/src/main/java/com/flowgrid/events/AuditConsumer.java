package com.flowgrid.events;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "flowgrid.events.enabled", havingValue = "true")
class AuditConsumer {
    private final AuditHistory history;

    AuditConsumer(AuditHistory history) {
        this.history = history;
    }

    @KafkaListener(topics = "${flowgrid.events.topic}", groupId = "${spring.kafka.consumer.group-id}")
    public void consume(ConsumerRecord<String, byte[]> record) {
        // RECORD ack mode commits the offset only after this database transaction returns.
        history.record(record.key(), record.value(), record.topic(), record.partition(), record.offset());
    }
}
