package com.paystream.gateway.config;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** All {@code paystream.gateway.*} settings. */
@ConfigurationProperties("paystream.gateway")
public record GatewayProperties(
        URI merchantServiceUrl,
        URI paymentServiceUrl,
        URI ledgerServiceUrl,
        URI notificationServiceUrl,
        URI reportingServiceUrl,
        Passport passport,
        UserToken userToken,
        ApiKeyCache apiKeyCache,
        Revocation revocation,
        Map<String, RateLimitPolicy> rateLimits,
        @DefaultValue Breaker breaker,
        @DefaultValue("1") int instances) {

    public GatewayProperties {
        if (instances < 1) {
            throw new IllegalStateException("paystream.gateway.instances must be at least 1");
        }
    }

    /**
     * One circuit breaker per backend route (Phase 11, P11-9). Counted as failures: no connection,
     * a timeout, and 500/502/504 from the backend. Not 4xx (the client's mistake) and not a
     * backend's own 503 (it already answers fast, with its own Retry-After).
     *
     * @param window the last this many calls are judged
     * @param minimumCalls no verdict before this many calls
     * @param failureRate percent of failures that opens the breaker
     * @param openFor how long it stays open; also the Retry-After clients get
     * @param halfOpenCalls trial calls after that
     */
    public record Breaker(
            @DefaultValue("20") int window,
            @DefaultValue("10") int minimumCalls,
            @DefaultValue("50") float failureRate,
            @DefaultValue("5s") Duration openFor,
            @DefaultValue("3") int halfOpenCalls) {}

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

        /**
         * This instance's share while Redis is down (P11-10): capacity and refill divided by the
         * number of instances, at least 1 token of capacity.
         */
        public RateLimitPolicy share(int instances) {
            return new RateLimitPolicy(
                    Math.max(1, capacity / instances),
                    refillTokens,
                    refillPeriod.multipliedBy(instances));
        }
    }
}
