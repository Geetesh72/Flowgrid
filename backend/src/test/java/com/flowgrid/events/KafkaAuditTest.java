package com.flowgrid.events;

import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import java.util.UUID;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.definition.WorkflowDefinitionService;
import com.flowgrid.definition.WorkflowTask;
import com.flowgrid.execution.ExecutionService;
import com.flowgrid.execution.WorkflowStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@org.springframework.context.annotation.Import(com.flowgrid.FixtureTenant.class)
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowgrid.events.enabled=true", "flowgrid.events.polling=false",
        "spring.kafka.producer.properties.delivery.timeout.ms=4000",
        "spring.kafka.producer.properties.request.timeout.ms=2000"
})
@DirtiesContext
@Timeout(60)
class KafkaAuditTest extends com.flowgrid.AuthenticatedApi {
    @Container
    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void bootstrap(DynamicPropertyRegistry properties) {
        properties.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @Autowired WorkflowDefinitionService definitions;
    @Autowired ExecutionService executions;
    @Autowired JdbcTemplate jdbc;
    @Autowired OutboxRelay relay;
    @Autowired OutboxStore store;
    @Autowired KafkaTemplate<String, String> producer;
    @Autowired AuditHistory history;
    @Autowired TestRestTemplate http;
    @Value("${flowgrid.events.topic}") String topic;

    private void awaitOffset(RecordMetadata metadata) {
        var partition = new TopicPartition(topic, metadata.partition());
        try (var admin = Admin.create(Map.of("bootstrap.servers", kafka.getBootstrapServers(),
                "default.api.timeout.ms", 5000, "request.timeout.ms", 3000))) {
            await().atMost(12, SECONDS).until(() -> {
                var offsets = admin.listConsumerGroupOffsets("flowgrid-audit-v1")
                        .partitionsToOffsetAndMetadata().get(5, SECONDS);
                return offsets.containsKey(partition) && offsets.get(partition).offset() > metadata.offset();
            });
        }
    }

    private UUID runWorkflow() {
        var definition = definitions.register(UUID.randomUUID().toString(), "Audit",
                List.of(new WorkflowTask("one", List.of())));
        UUID id = executions.start(definition);
        await().atMost(8, SECONDS).until(() -> executions.get(id).status() == WorkflowStatus.SUCCEEDED);
        assertThat(history.events(id)).isEmpty();
        return id;
    }

    private void checkDelivery(UUID id) {
        await().atMost(20, SECONDS).until(() -> history.events(id).size() == 3);
        assertThat(history.events(id)).extracting(event -> event.path("eventType").asText())
                .containsExactly("WORKFLOW_STARTED", "TASK_SUCCEEDED", "WORKFLOW_SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events WHERE execution_id=? AND status='PUBLISHED'
                """, Integer.class, id)).isEqualTo(3);
    }

    @Test
    void concurrentPublishersAndHistoryEndpoint() throws Exception {
        var id = runWorkflow();
        String path = "/api/v1/executions/" + id + "/events";
        assertThat(http.getForObject(path, JsonNode.class).size()).isZero();
        var gate = new CyclicBarrier(2);
        Callable<Boolean> publish = () -> {
            gate.await(5, SECONDS);
            return relay.publishOne();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(publish);
            var two = pool.submit(publish);
            assertThat(one.get(15, SECONDS)).isTrue();
            assertThat(two.get(15, SECONDS)).isTrue();
        }
        assertThat(relay.publishOne()).isTrue();
        checkDelivery(id);
        assertThat(jdbc.queryForObject("SELECT sum(attempts) FROM outbox_events WHERE execution_id=?",
                Integer.class, id)).isEqualTo(3);
        var response = http.getForEntity(path, JsonNode[].class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsExactlyElementsOf(history.events(id));
        assertThat(http.getForEntity("/api/v1/executions/" + UUID.randomUUID() + "/events", JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void crashAfterAcknowledgementReplaysSameUuidAndRejectsStaleMark() throws Exception {
        UUID id = runWorkflow();
        var original = store.claim().orElseThrow();
        producer.send(topic, original.key(), original.payload()).get(12, SECONDS);
        // Simulate process loss after Kafka acknowledged, before the database mark.
        await().atMost(15, SECONDS).until(() -> history.events(id).size() == 1);
        jdbc.update("UPDATE outbox_events SET lease_until=clock_timestamp() WHERE event_id=?", original.id());
        assertThat(store.published(original)).isFalse();
        for (int i = 0; i < 3; i++) assertThat(relay.publishOne()).isTrue();
        assertThat(store.failed(original, "stale")).isFalse();
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE event_id=?",
                Integer.class, original.id())).isEqualTo(2);
        checkDelivery(id);
    }

    @Test
    void terminalEventCanArriveFirstAndPoisonRecordDoesNotBlockReplay() throws Exception {
        UUID id = runWorkflow();
        var events = List.of(store.claim().orElseThrow(), store.claim().orElseThrow(), store.claim().orElseThrow());
        var terminal = events.getLast();
        producer.send(topic, terminal.key(), terminal.payload()).get(12, SECONDS);
        await().atMost(15, SECONDS).until(() -> history.events(id).size() == 1);
        assertThat(history.events(id).getFirst().path("eventType").asText()).isEqualTo("WORKFLOW_SUCCEEDED");
        var bad = producer.send(topic, terminal.key(), "{bad").get(12, SECONDS).getRecordMetadata();
        for (var event : events) {
            producer.send(topic, event.key(), event.payload()).get(12, SECONDS);
            assertThat(store.published(event)).isTrue();
        }
        var duplicate = producer.send(topic, terminal.key(), terminal.payload()).get(12, SECONDS);
        awaitOffset(duplicate.getRecordMetadata());
        checkDelivery(id);
        await().atMost(8, SECONDS).until(() -> jdbc.queryForObject("""
                SELECT count(*) FROM audit_rejections WHERE topic=? AND partition_id=? AND record_offset=?
                """, Integer.class, topic, bad.partition(), bad.offset()) == 1);
        assertThat(executions.get(id).status()).isEqualTo(WorkflowStatus.SUCCEEDED);
    }

    @Test
    void failedDatabaseInsertIsRetriedBeforeOffsetCommit() throws Exception {
        var id = runWorkflow();
        var first = store.claim().orElseThrow();
        // Test-only fault. A sequence increment survives rollback so only the first insert fails.
        jdbc.execute("CREATE SEQUENCE fail_first_audit");
        jdbc.execute("""
                CREATE FUNCTION inject_audit_error() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF nextval('fail_first_audit') = 1 THEN
                        RAISE EXCEPTION 'simulated database failure';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """);
        jdbc.execute("""
                CREATE TRIGGER audit_fault BEFORE INSERT ON audit_events
                FOR EACH ROW EXECUTE FUNCTION inject_audit_error()
                """);
        try {
            var sent = producer.send(topic, first.key(), first.payload()).get(12, SECONDS);
            assertThat(store.published(first)).isTrue();
            awaitOffset(sent.getRecordMetadata());
            assertThat(history.events(id)).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT last_value FROM fail_first_audit", Long.class))
                    .isGreaterThanOrEqualTo(2L);
        } finally {
            jdbc.execute("DROP TRIGGER audit_fault ON audit_events");
        }
        assertThat(relay.publishOne()).isTrue();
        assertThat(relay.publishOne()).isTrue();
        checkDelivery(id);
    }

    @Test
    void brokerOutageLeavesDurableFailuresAndWorkflowContinues() {
        UUID id;
        kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
        try {
            id = runWorkflow();
            assertThat(relay.publishOne()).isFalse();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM outbox_events WHERE execution_id=? AND status='FAILED'
                    AND next_attempt_at IS NOT NULL AND last_error IS NOT NULL
                    """, Integer.class, id)).isOne();
        } finally {
            kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
        }
        await().atMost(30, SECONDS).until(() -> {
            relay.publishOne();
            return history.events(id).size() == 3 && jdbc.queryForObject("""
                    SELECT count(*) FROM outbox_events WHERE execution_id=? AND status='PUBLISHED'
                    """, Integer.class, id) == 3;
        });
        checkDelivery(id);
    }
}
