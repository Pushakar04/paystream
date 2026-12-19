package com.paystream.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code paystream.security.passport.*}: how to verify the gateway-signed passport (Phase 2 design
 * §2.2). Exactly one of {@code jwkSetUri} (the gateway's published keys, fetched lazily and
 * refetched on an unknown {@code kid}) or {@code publicJwk} (a fixed public key, for tests) must be
 * set; startup fails otherwise.
 *
 * <p>{@code enabled=false} is for a service with no API of its own (phase-13 §12): no passport is
 * verified and the application port refuses every request; only the operator chain on actuator
 * remains.
 */
@ConfigurationProperties("paystream.security.passport")
public record PassportProperties(
        @DefaultValue("paystream-gateway") String issuer,
        @DefaultValue("paystream-services") String audience,
        String jwkSetUri,
        String publicJwk,
        @DefaultValue("30s") Duration clockSkew,
        @DefaultValue("true") boolean enabled) {}
