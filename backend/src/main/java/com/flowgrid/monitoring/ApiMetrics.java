package com.flowgrid.monitoring;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class ApiMetrics extends OncePerRequestFilter {
    private final MeterRegistry meters;
    private final TraceScope traces;

    ApiMetrics(MeterRegistry meters, TraceScope traces) {
        this.meters = meters;
        this.traces = traces;
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                             FilterChain chain) throws IOException, ServletException {
        long started = System.nanoTime();
        String method = switch (request.getMethod()) {
            case "POST", "GET" -> request.getMethod();
            default -> "OTHER";
        };
        try (var span = traces.open("http." + method)) {
            boolean returned = false;
            try {
                chain.doFilter(request, response);
                returned = true;
            } finally {
                // Spring sets a server-side template only after routing. Security denials have no route.
                Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                String route = pattern instanceof String path && path.startsWith("/api/v1/") ? path : "unmapped";
                String status = (returned ? response.getStatus() / 100 : 5) + "xx";
                span.result(status);
                Timer.builder("flowgrid.api").tags("method", method, "route", route, "status", status)
                        .publishPercentileHistogram().register(meters)
                        .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            }
        }
    }
}
