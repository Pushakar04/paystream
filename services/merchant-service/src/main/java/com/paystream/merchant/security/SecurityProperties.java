package com.paystream.merchant.security;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * All {@code paystream.security.*} settings. Secrets (pepper, signing key) have no defaults in
 * {@code application.yml}: a missing one stops startup instead of running with a dev value.
 */
@ConfigurationProperties("paystream.security")
public record SecurityProperties(
        ApiKeys apiKey,
        Password password,
        AccessToken accessToken,
        RefreshToken refreshToken,
        Passport passport) {

    /**
     * @param peppers pepper version to base64 value (32+ random bytes each)
     * @param lastUsedResolution how stale {@code last_used_at} may get (bounds DB writes)
     */
    public record ApiKeys(
            int currentPepperVersion,
            Map<Integer, String> peppers,
            int maxActivePerMode,
            Duration lastUsedResolution) {}

    public record Password(int maxConcurrentHashes, Duration acquireTimeout) {}

    /**
     * Dashboard access tokens (ES256 JWTs) issued by this service.
     *
     * @param signingJwk private EC P-256 key as a JWK JSON object (includes {@code kid})
     * @param allowEphemeralKey generate a throwaway key at startup when {@code signingJwk} is
     *     empty. Local/test only: each instance would sign with a different key, and every restart
     *     invalidates all issued tokens.
     */
    public record AccessToken(
            String issuer,
            String audience,
            Duration ttl,
            String signingJwk,
            boolean allowEphemeralKey) {}

    public record RefreshToken(Duration ttl) {}

    /**
     * The gateway-signed "passport" JWT every authenticated request carries (Phase 2 design §2.2).
     * Exactly one of {@code jwkSetUri} (the gateway's published keys) or {@code publicJwk} (a fixed
     * public key, for tests) must be set.
     */
    public record Passport(
            String issuer,
            String audience,
            String jwkSetUri,
            String publicJwk,
            Duration clockSkew) {}
}
