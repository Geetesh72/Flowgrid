package com.flowgrid.monitoring;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.observation.ObservationPredicate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class MonitoringConfiguration {
    @Bean
    MeterFilter boundedMeters() {
        return MeterFilter.denyUnless(id -> id.getName().matches("(flowgrid|jvm|process|system|hikaricp|jdbc)\\..+"));
    }

    // Explicit spans and meters below avoid automatic URL, principal, Kafka key and exception attributes.
    @Bean
    ObservationPredicate explicitInstrumentation() {
        return (name, context) -> false;
    }

    @Bean
    @Order(1)
    SecurityFilterChain scrape(HttpSecurity http, @Value("${flowgrid.scrape-token:}") String token) throws Exception {
        byte[] expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        return http.securityMatcher("/actuator/prometheus")
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().access((authentication, context) -> {
                    var request = context.getRequest();
                    String header = request.getHeader("Authorization");
                    return new AuthorizationDecision(token.length() >= 32 && "GET".equals(request.getMethod())
                            && header != null && MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8)));
                }))
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, cause) -> response.setStatus(401)))
                .build();
    }
}
