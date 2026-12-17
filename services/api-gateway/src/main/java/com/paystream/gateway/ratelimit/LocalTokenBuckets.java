package com.paystream.gateway.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.paystream.gateway.config.GatewayProperties.RateLimitPolicy;
import java.time.Duration;

/**
 * The rate limiter's fallback while Redis is down (Phase 11, P11-10): the same token bucket as
 * {@link TokenBucketRateLimiter}, in this instance's memory.
 *
 * <p>Each instance gets {@code 1/instances} of every policy ({@link RateLimitPolicy#share}), so N
 * instances together allow about what Redis would. About: a load balancer doesn't split one
 * client's traffic exactly evenly. That is the documented trade-off; the alternatives are no limit
 * at all (Phase 2's fail-open) or no API at all (fail closed).
 *
 * <p>Buckets are forgotten after they could have refilled completely (plus a margin), and there are
 * at most {@code maxBuckets}: an attacker cycling through keys can't fill the heap. A forgotten
 * bucket comes back full, which is what it would be by then anyway.
 */
public class LocalTokenBuckets {

    private static final class Bucket {
        double tokens;
        long lastNanos;
    }

    private final Cache<String, Bucket> buckets;
    private final Ticker ticker;
    private final int instances;

    public LocalTokenBuckets(int instances, long maxBuckets, Ticker ticker) {
        this.instances = instances;
        this.ticker = ticker;
        this.buckets =
                Caffeine.newBuilder()
                        .maximumSize(maxBuckets)
                        .expireAfterAccess(Duration.ofMinutes(10))
                        .ticker(ticker)
                        .build();
    }

    public LocalTokenBuckets(int instances) {
        this(instances, 100_000, Ticker.systemTicker());
    }

    public TokenBucketRateLimiter.Decision tryConsume(
            String policyName, RateLimitPolicy policy, String clientKey) {
        RateLimitPolicy share = policy.share(instances);
        double rate = share.refillPerSecond();
        long now = ticker.read();
        Bucket bucket =
                buckets.get(
                        policyName + ":" + clientKey,
                        k -> {
                            Bucket b = new Bucket();
                            b.tokens = share.capacity();
                            b.lastNanos = now;
                            return b;
                        });
        synchronized (bucket) {
            double elapsed = Math.max(0, now - bucket.lastNanos) / 1e9;
            bucket.tokens = Math.min(share.capacity(), bucket.tokens + elapsed * rate);
            bucket.lastNanos = Math.max(bucket.lastNanos, now);
            if (bucket.tokens >= 1) {
                bucket.tokens -= 1;
                return new TokenBucketRateLimiter.Decision(true, (long) bucket.tokens, 0);
            }
            return new TokenBucketRateLimiter.Decision(
                    false, 0, (long) Math.ceil((1 - bucket.tokens) / rate));
        }
    }
}
