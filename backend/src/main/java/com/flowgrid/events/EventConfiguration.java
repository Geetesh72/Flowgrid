package com.flowgrid.events;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "flowgrid.events.enabled", havingValue = "true")
class EventConfiguration {
    @Bean
    DefaultErrorHandler auditErrors() {
        // Invalid input is quarantined by the listener. Infrastructure failures must not skip offsets.
        return new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    @Bean
    @ConditionalOnProperty(name = "flowgrid.events.polling", matchIfMissing = true)
    Poller poller(OutboxRelay relay) {
        return new Poller(relay);
    }

    record Poller(OutboxRelay relay) {
        @Scheduled(fixedDelayString = "${flowgrid.events.poll-ms}")
        public void poll() {
            for (int i = 0; i < 32; i++) {
                if (!relay.publishOne()) return;
            }
        }
    }
}
