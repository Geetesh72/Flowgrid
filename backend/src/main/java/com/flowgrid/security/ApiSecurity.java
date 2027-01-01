package com.flowgrid.security;

import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

@Configuration(proxyBeanMethods = false)
public class ApiSecurity {
    private static final Set<String> ROLES = Set.of("ADMIN", "DEVELOPER", "OPERATOR", "VIEWER");
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    ApiSecurity(ObjectMapper json, JdbcTemplate jdbc) {
        this.json = json;
        this.jdbc = jdbc;
    }

    @Bean
    JwtDecoder decoder(@Value("${flowgrid.security.issuer}") String issuer,
                       @Value("${flowgrid.security.audience}") String audience,
                       @Value("${flowgrid.security.jwks:}") String jwks) {
        // Inside Compose the public issuer stays identical but keys travel over the private network.
        var decoder = NimbusJwtDecoder.withJwkSetUri(jwks.isBlank()
                ? issuer + "/protocol/openid-connect/certs" : jwks).build();
        decoder.setJwtValidator(validators(issuer, audience));
        return decoder;
    }

    public static OAuth2TokenValidator<Jwt> validators(String issuer, String audience) {
        return new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(issuer), jwt -> {
            if (jwt.getExpiresAt() != null && jwt.getSubject() != null && !jwt.getSubject().isBlank()
                    && jwt.getAudience() != null && jwt.getAudience().contains(audience)
                    && "Bearer".equals(jwt.getClaimAsString("typ"))) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        });
    }

    private static final class MemberToken extends JwtAuthenticationToken {
        final String tenant;
        MemberToken(Jwt jwt, String tenant, List<SimpleGrantedAuthority> roles) {
            super(jwt, roles);
            this.tenant = tenant;
        }
    }

    private JwtAuthenticationToken member(Jwt jwt) {
        var tenants = jdbc.queryForList("SELECT tenant_id FROM tenant_memberships WHERE issuer=? AND subject=?",
                String.class, jwt.getClaimAsString("iss"), jwt.getSubject());
        if (tenants.isEmpty() || !(jwt.getClaim("realm_access") instanceof Map<?, ?> access)
                || !(access.get("roles") instanceof Collection<?> roles)) {
            // Valid token without access. All protected routes require at least one role.
            return new JwtAuthenticationToken(jwt, List.of());
        }
        return new MemberToken(jwt, tenants.getFirst(), ROLES.stream().filter(roles::contains)
                .map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toList());
    }

    @Bean
    TenantScope tenantScope() {
        return () -> {
            if (SecurityContextHolder.getContext().getAuthentication() instanceof MemberToken member
                    && !member.getAuthorities().isEmpty()) return member.tenant;
            throw new AccessDeniedException("Membership required");
        };
    }

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, error) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            problem(response, request.getRequestURI(), 401, "Unauthorized", "A valid access token is required.");
        };
        AccessDeniedHandler forbidden = (request, response, error) ->
                problem(response, request.getRequestURI(), 403, "Forbidden", "Membership or permission required.");
        return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .logout(c -> c.disable())
                // No cookies or session authentication. Only explicit Authorization headers.
                .csrf(c -> c.disable())
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .oauth2ResourceServer(o -> o.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden)
                        .jwt(j -> j.jwtAuthenticationConverter(this::member)))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/workflows", "/api/v1/workflows/*/versions",
                                "/api/v1/workflows/*/versions/*", "/api/v1/executions", "/api/v1/executions/*",
                                "/api/v1/executions/*/events", "/api/v1/executions/*/attempts",
                                "/api/v1/executions/*/input", "/api/v1/executions/*/output")
                        .hasAnyRole("ADMIN", "DEVELOPER", "OPERATOR", "VIEWER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/workflows", "/api/v1/workflows/*/versions")
                        .hasAnyRole("ADMIN", "DEVELOPER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/workflows/*/versions/*/executions",
                                "/api/v1/executions/*/cancel", "/api/v1/executions/*/retry")
                        .hasAnyRole("ADMIN", "OPERATOR")
                        .anyRequest().denyAll())
                .build();
    }

    private void problem(HttpServletResponse response, String path, int status, String title, String detail)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        json.writeValue(response.getOutputStream(), Map.of("type", "about:blank", "title", title,
                "status", status, "detail", detail, "instance", path));
    }
}
