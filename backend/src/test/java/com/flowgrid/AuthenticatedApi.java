package com.flowgrid;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import com.flowgrid.security.ApiSecurity;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

@Import(AuthenticatedApi.Keys.class)
public abstract class AuthenticatedApi {
    static final String ISSUER = "https://issuer.example.invalid";
    static final String AUDIENCE = "flowgrid-api";
    static final RSAKey SIGNING_KEY = key();

    static RSAKey key() {
        try {
            return new RSAKeyGenerator(2048).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Keys {
        @Bean @Primary
        JwtDecoder testDecoder() throws JOSEException {
            var decoder = NimbusJwtDecoder.withPublicKey(SIGNING_KEY.toRSAPublicKey()).build();
            decoder.setJwtValidator(ApiSecurity.validators(ISSUER, AUDIENCE));
            return decoder;
        }
    }

    static String signed(String subject, String role, String issuer, String audience, Integer seconds, RSAKey key) {
        try {
            var claims = new JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(subject)
                    .claim("typ", "Bearer").claim("realm_access", Map.of("roles", List.of(role)));
            if (seconds != null) claims.expirationTime(Date.from(Instant.now().plusSeconds(seconds)));
            var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    static String token(String user, String role) {
        return signed(user, role, ISSUER, AUDIENCE, 600, SIGNING_KEY);
    }

    @BeforeEach
    void authenticate(@Autowired TestRestTemplate client, @Autowired JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO tenant_memberships VALUES (?, 'north', 'demo-north'), (?, 'south', 'demo-south') ON CONFLICT DO NOTHING",
                ISSUER, ISSUER);
        String admin = token("north", "ADMIN");
        client.getRestTemplate().setInterceptors(List.of((request, body, execution) -> {
            request.getHeaders().setBearerAuth(admin);
            return execution.execute(request, body);
        }));
    }
}
