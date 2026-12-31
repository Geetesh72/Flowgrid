package com.flowgrid.monitoring;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.logging.structured.StructuredLogFormatter;

/** Project only fixed operational messages. Do not serialize arguments, caller MDC or stack traces. */
public final class SafeLog implements StructuredLogFormatter<ILoggingEvent> {
    private final ObjectMapper json = new ObjectMapper();

    @Override public String format(ILoggingEvent event) {
        Map<String,Object> fields = new LinkedHashMap<>();
        fields.put("timestamp", event.getInstant().toString());
        fields.put("level", event.getLevel().toString());
        fields.put("logger", event.getLoggerName());
        var context = event.getMDCPropertyMap();
        for (String key : List.of("traceId", "spanId", "executionId", "eventId", "taskPosition", "attempt")) {
            String value = context.get(key);
            if (value != null && value.matches("[a-f0-9-]{1,36}")) fields.put(key, value);
        }
        if (event.getThrowableProxy() != null) fields.put("exception", event.getThrowableProxy().getClassName());
        // Allowlist the templates too. A future log call may concatenate a payload.
        fields.put("message", switch (String.valueOf(event.getMessage())) {
            case "task_failed", "task_succeeded", "workflow_admitted", "transient_failure", "stale_completion",
                    "RECORDED", "DUPLICATE", "REJECTED", "broker_ack", "send_failed", "send_interrupted" -> event.getMessage();
            case "Worker {} could not process a claim" -> "Worker claim processing failed";
            case "Lease renewal failed for execution {}" -> "Lease renewal failed";
            case "Acknowledged event {} lost its lease and may be delivered again" -> "Acknowledged event lost lease";
            case "Kafka send failed for event {} attempt {} ({}), retry recorded={}" -> "Kafka publication failed";
            default -> "Framework diagnostic";
        });
        try {
            return json.writeValueAsString(fields) + System.lineSeparator();
        } catch (JsonProcessingException ignored) {
            return "{\"message\":\"Log encoding failed\"}\n";
        }
    }
}
