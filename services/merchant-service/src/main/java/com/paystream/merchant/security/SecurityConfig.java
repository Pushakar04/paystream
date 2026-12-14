package com.paystream.merchant.security;

import com.paystream.security.PublicEndpoints;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * merchant-service's security beans. Passport verification and the filter chain come from {@code
 * paystream-security-starter}; this class only declares which endpoints are public and builds the
 * service's own token, key and password machinery.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    /** Endpoints that work without an identified caller (an ANONYMOUS passport is fine). */
    @Bean
    PublicEndpoints publicEndpoints() {
        return new PublicEndpoints(
                List.of("/v1/merchants", "/v1/auth/login", "/v1/auth/refresh", "/v1/auth/logout"),
                List.of("/.well-known/jwks.json"));
    }

    /**
     * Ticks in microseconds because MySQL {@code DATETIME(6)} stores microseconds: with a
     * nanosecond clock, the {@code created_at} we return at creation would differ from the value
     * read back later.
     */
    @Bean
    Clock clock() {
        return Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000));
    }

    @Bean
    SigningKeys signingKeys(SecurityProperties properties) {
        return new SigningKeys(properties.accessToken());
    }

    @Bean
    AccessTokenIssuer accessTokenIssuer(
            SigningKeys keys, SecurityProperties properties, Clock clock) {
        return new AccessTokenIssuer(keys, properties.accessToken(), clock);
    }

    @Bean
    ApiKeyHasher apiKeyHasher(SecurityProperties properties) {
        return new ApiKeyHasher(
                properties.apiKey().peppers(), properties.apiKey().currentPepperVersion());
    }

    @Bean
    PasswordHasher passwordHasher(SecurityProperties properties) {
        return new PasswordHasher(
                properties.password().maxConcurrentHashes(),
                properties.password().acquireTimeout().toMillis());
    }
}
