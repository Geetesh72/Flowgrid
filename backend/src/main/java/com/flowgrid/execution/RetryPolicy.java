package com.flowgrid.execution;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "flowgrid.execution.retry", ignoreUnknownFields = false)
public record RetryPolicy(int maxAttempts, long initialDelayMs, double multiplier, long maxDelayMs, double jitter) {
    public RetryPolicy {
        if (maxAttempts < 1 || maxAttempts > 1000)
            throw new IllegalArgumentException("Retry max-attempts must be between 1 and 1000");
        if (initialDelayMs < 1 || maxDelayMs < initialDelayMs || maxDelayMs > 86_400_000)
            throw new IllegalArgumentException("Require 1 <= initial-delay-ms <= max-delay-ms <= 86400000");
        if (!Double.isFinite(multiplier) || multiplier < 1)
            throw new IllegalArgumentException("Retry multiplier must be finite and at least one");
        if (!Double.isFinite(jitter) || jitter < 0 || jitter > 1)
            throw new IllegalArgumentException("Retry jitter must be between zero and one");
    }

    // Downward jitter keeps the cap strict. A supplied sample makes boundary tests deterministic.
    long delayMillis(int failedAttempt, double sample) {
        if (failedAttempt < 1 || !Double.isFinite(sample) || sample < 0 || sample > 1)
            throw new IllegalArgumentException("Invalid attempt or jitter sample");
        double base = Math.min(maxDelayMs, initialDelayMs * Math.pow(multiplier, failedAttempt - 1));
        return Math.max(1, Math.round(base * (1 - jitter * sample)));
    }
}
