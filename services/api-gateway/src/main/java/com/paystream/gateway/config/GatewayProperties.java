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
        URI ledgerServiceUrl,
        URI notificationServiceUrl,
        Passport passport,
        UserToken userToken,
        ApiKeyCache apiKeyCache,
        Revocation revocation,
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
     * Revocations from Kafka (Phase 6).
     *
     * @param enabled off only where there is no Kafka (most integration tests)
     * @param retryInitial first wait after Redis failed to delete an L2 entry; doubles each time
     * @param retryMax the longest wait between retries (they never stop)
     * @param redisTimeout how long one Redis delete may take before it counts as failed
     */
    public record Revocation(
            boolean enabled, Duration retryInitial, Duration retryMax, Duration redisTimeout) {}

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
