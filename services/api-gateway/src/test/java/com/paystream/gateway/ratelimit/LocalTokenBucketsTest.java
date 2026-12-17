package com.paystream.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.benmanes.caffeine.cache.Ticker;
import com.paystream.gateway.config.GatewayProperties.RateLimitPolicy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** P11-10: the in-memory bucket behaves like the Redis one, with 1/instances of the policy. */
class LocalTokenBucketsTest {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final Ticker ticker = nanos::get;
    private static final RateLimitPolicy TEN_PER_SECOND =
            new RateLimitPolicy(10, 10, Duration.ofSeconds(1));

    private void advance(Duration d) {
        nanos.addAndGet(d.toNanos());
    }

    @Test
    void aFullBucketAllowsTheBurstThenRefuses() {
        LocalTokenBuckets b = new LocalTokenBuckets(1, 100, ticker);
        for (int i = 0; i < 10; i++) {
            assertThat(b.tryConsume("p", TEN_PER_SECOND, "c").allowed()).isTrue();
        }
        TokenBucketRateLimiter.Decision refused = b.tryConsume("p", TEN_PER_SECOND, "c");
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfterSeconds()).isEqualTo(1);
    }

    @Test
    void itRefillsOverTime() {
        LocalTokenBuckets b = new LocalTokenBuckets(1, 100, ticker);
        for (int i = 0; i < 10; i++) {
            b.tryConsume("p", TEN_PER_SECOND, "c");
        }
        advance(Duration.ofMillis(300)); // 3 tokens
        assertThat(b.tryConsume("p", TEN_PER_SECOND, "c").remaining()).isEqualTo(2);
        advance(Duration.ofMinutes(5));
        assertThat(b.tryConsume("p", TEN_PER_SECOND, "c").remaining())
                .as("never more than the capacity")
                .isEqualTo(9);
    }

    @Test
    void eachInstanceGetsItsShare() {
        LocalTokenBuckets b = new LocalTokenBuckets(4, 100, ticker);
        int allowed = 0;
        for (int i = 0; i < 10; i++) {
            if (b.tryConsume("p", TEN_PER_SECOND, "c").allowed()) {
                allowed++;
            }
        }
        assertThat(allowed).isEqualTo(2); // 10 / 4
        advance(Duration.ofSeconds(1)); // 2.5 tokens/s
        assertThat(b.tryConsume("p", TEN_PER_SECOND, "c").remaining()).isEqualTo(1);
    }

    @Test
    void clientsAndPoliciesHaveTheirOwnBuckets() {
        LocalTokenBuckets b = new LocalTokenBuckets(1, 100, ticker);
        RateLimitPolicy one = new RateLimitPolicy(1, 1, Duration.ofMinutes(1));
        assertThat(b.tryConsume("p", one, "a").allowed()).isTrue();
        assertThat(b.tryConsume("p", one, "a").allowed()).isFalse();
        assertThat(b.tryConsume("p", one, "b").allowed()).isTrue();
        assertThat(b.tryConsume("q", one, "a").allowed()).isTrue();
    }

    @Test
    void aShareNeverDropsBelowOneToken() {
        RateLimitPolicy share = new RateLimitPolicy(3, 5, Duration.ofMinutes(1)).share(10);
        assertThat(share.capacity()).isEqualTo(1);
        assertThat(share.refillPerSecond()).isEqualTo(5 / 600.0);
    }
}
