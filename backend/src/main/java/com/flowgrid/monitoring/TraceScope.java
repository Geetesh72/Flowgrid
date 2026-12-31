package com.flowgrid.monitoring;

import java.util.UUID;
import java.util.function.Supplier;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Deliberately keep arbitrary request values, SQL, exception messages and payloads out of spans. */
@Component
public class TraceScope {
    private static final Logger log = LoggerFactory.getLogger(TraceScope.class);
    private final Tracer tracer;

    public TraceScope(ObjectProvider<Tracer> provider) {
        tracer = provider.getIfAvailable(() -> Tracer.NOOP);
    }

    public <T> T database(String operation, Supplier<T> call) {
        try (var span = open("postgres." + operation)) {
            try {
                return call.get();
            } catch (RuntimeException failure) {
                span.result("error");
                throw failure;
            }
        }
    }

    public Scope open(String name) {
        return new Scope(tracer, name);
    }

    public static final class Scope implements AutoCloseable {
        private final Span span;
        private final Tracer.SpanInScope active;

        private Scope(Tracer tracer, String name) {
            span = tracer.nextSpan().name(name).start();
            active = tracer.withSpan(span);
        }

        public Scope execution(UUID id) {
            return field("executionId", id.toString());
        }

        public Scope task(int position, int attempt) {
            field("taskPosition", Integer.toString(position));
            return field("attempt", Integer.toString(attempt));
        }

        public Scope event(UUID id) {
            return field("eventId", id.toString());
        }

        public void result(String result) {
            span.tag("result", result);
        }

        private final java.util.Map<String,String> previous = new java.util.HashMap<>();
        private Scope field(String key, String value) {
            if (!previous.containsKey(key)) previous.put(key, MDC.get(key));
            MDC.put(key, value);
            span.tag("flowgrid." + key, value);
            return this;
        }

        public void logResult(String result) {
            result(result);
            log.info(result);
        }

        @Override public void close() {
            previous.forEach((key, value) -> {
                if (value == null) MDC.remove(key); else MDC.put(key, value);
            });
            active.close();
            span.end();
        }
    }
}
