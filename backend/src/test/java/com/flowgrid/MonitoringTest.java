package com.flowgrid;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import com.flowgrid.monitoring.SafeLog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MonitoringTest {
    private static final String SECRET = UUID.randomUUID().toString();
    @Autowired TestRestTemplate http;

    @DynamicPropertySource
    static void scrapeConfig(DynamicPropertyRegistry properties) {
        properties.add("flowgrid.scrape-token", () -> SECRET);
    }

    private ResponseEntity<String> scrape(String credential) {
        var headers = new HttpHeaders();
        if (credential != null) headers.setBearerAuth(credential);
        return http.exchange("/actuator/prometheus", HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    @Test
    void onlyScrapeCredentialCanReadBoundedMetrics() {
        assertThat(scrape(null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(scrape("wrong").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(scrape(AuthenticatedApi.token("north", "ADMIN")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        http.getForEntity("/api/v1/workflows/private-workflow/versions/1", String.class);
        var response = scrape(SECRET);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("flowgrid_api_seconds_bucket", "flowgrid_workers_capacity",
                "flowgrid_outbox_backlog", "flowgrid_tasks_pending", "jvm_memory_used_bytes",
                "hikaricp_connections_active", "status=\"4xx\"")
                .doesNotContain("private-workflow", SECRET, "tenant_id", "executionId", "taskId");
    }

    @Test
    void formattedLogsDiscardCredentialsArgumentsPayloadAndThrowableDetails() {
        var event = new LoggingEvent();
        event.setInstant(Instant.now());
        event.setLoggerName("com.flowgrid.execution.ExecutionService");
        event.setLevel(Level.WARN);
        event.setMessage("Authorization Bearer " + SECRET + " payload={}");
        event.setArgumentArray(new Object[]{"sensitive-task"});
        event.setThrowableProxy(new ThrowableProxy(new IllegalArgumentException("password=" + SECRET)));
        event.setMDCPropertyMap(Map.of("Authorization", SECRET, "traceId", "1234567890abcdef"));
        assertThat(new SafeLog().format(event)).contains("1234567890abcdef", "IllegalArgumentException")
                .doesNotContain(SECRET, "Authorization", "password", "sensitive-task");
    }
}
