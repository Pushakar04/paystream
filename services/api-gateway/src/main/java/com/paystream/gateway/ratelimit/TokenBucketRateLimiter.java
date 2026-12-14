package com.paystream.gateway.ratelimit;

import com.paystream.gateway.config.GatewayProperties.RateLimitPolicy;
import java.util.List;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

/**
 * Token bucket in Redis, shared by every gateway instance.
 *
 * <p>Each client has a bucket of {@code capacity} tokens that refills continuously at {@code
 * refillPerSecond}. A request takes one token; an empty bucket means 429. The whole
 * read-refill-take step is one Lua script, which Redis runs atomically: two gateways can't both
 * read "1 token left" and both let a request through.
 *
 * <p>Time comes from Redis ({@code TIME}), not from the gateways, so instances with slightly
 * different clocks still agree. Rates may be fractional (5 per minute = 0.0833 tokens/s), which
 * Spring Cloud Gateway's stock {@code RedisRateLimiter} can't express without the "each request
 * costs 12 tokens" trick.
 */
public class TokenBucketRateLimiter {

    /** Outcome. {@code retryAfterSeconds} is 0 when allowed. */
    public record Decision(boolean allowed, long remaining, long retryAfterSeconds) {}

    private static final RedisScript<List> SCRIPT =
            RedisScript.of(
                    """
                    local key = KEYS[1]
                    local capacity = tonumber(ARGV[1])
                    local rate = tonumber(ARGV[2])
                    local t = redis.call('TIME')
                    local now = tonumber(t[1]) + tonumber(t[2]) / 1000000
                    local state = redis.call('HMGET', key, 'tokens', 'ts')
                    local tokens = tonumber(state[1]) or capacity
                    local ts = tonumber(state[2]) or now
                    tokens = math.min(capacity, tokens + math.max(0, now - ts) * rate)
                    local allowed = 0
                    local retry_after = 0
                    if tokens >= 1 then
                      tokens = tokens - 1
                      allowed = 1
                    else
                      retry_after = math.ceil((1 - tokens) / rate)
                    end
                    redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
                    redis.call('PEXPIRE', key, math.ceil(capacity / rate * 1000) + 1000)
                    return { allowed, math.floor(tokens), retry_after }
                    """,
                    List.class);

    private final ReactiveStringRedisTemplate redis;

    public TokenBucketRateLimiter(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    public Mono<Decision> tryConsume(String policyName, RateLimitPolicy policy, String clientKey) {
        String key = "rl:" + policyName + ":" + clientKey;
        return redis.execute(
                        SCRIPT,
                        List.of(key),
                        List.of(
                                Integer.toString(policy.capacity()),
                                Double.toString(policy.refillPerSecond())))
                .next()
                .map(r ->
                        new Decision(
                                ((Number) r.get(0)).longValue() == 1,
                                ((Number) r.get(1)).longValue(),
                                ((Number) r.get(2)).longValue()));
    }
}
