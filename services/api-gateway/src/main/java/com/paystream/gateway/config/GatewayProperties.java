package com.paystream.gateway.config;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** All {@code paystream.gateway.*} settings. */
@ConfigurationProperties("paystream.gateway")
public record GatewayProperties(
        URI merchantServiceUrl,
        URI paymentServiceUrl,
        Passport passport,
        UserToken userToken,
        ApiKeyCache apiKeyCache,
        Map<String, RateLimitPolicy> rateLimits) {

    /**
     * The internal token the gateway signs for every forwarded request.
     *
     * @param signingJwk private EC P-256 key as JWK JSON (with {@code kid})
     * @param allowEphemeralKey generate a throwaway key at startup (local/test only)
     */
    public record Passport(
            String issuer,
            String audience,
            Duration ttl,
            String signingJwk,
            boolean allowEphemeralKey) {}

    /** Dashboard access tokens issued by merchant-service, verified here via its JWKS. */
    public record UserToken(String issuer, String audience, Duration clockSkew) {}

    public record ApiKeyCache(
            Duration localTtl,
            long localMaxSize,
            Duration sharedTtl,
            Duration negativeTtl,
            Duration verifyTimeout) {}

    /**
     * A token bucket. Example {@code capacity 10, refill 5 per 1m}: a client can send 10 requests
     * at once (burst), then 5 per minute (sustained).
     */
    public record RateLimitPolicy(int capacity, int refillTokens, Duration refillPeriod) {
        public double refillPerSecond() {
            return refillTokens / (refillPeriod.toNanos() / 1e9);
        }
    }
}
