package com.paystream.payment.idempotency;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Leases in Redis. Key {@code idem:{merchantId}:{test|live}:{key}}; value {@code
 * IN_PROGRESS|<fingerprint>|<token>} for the 60 s lease, {@code COMPLETED|<fingerprint>} for 24 h.
 *
 * <ul>
 *   <li>Acquire is one atomic {@code SET key value NX PX ttl}: "create if absent, with expiry". Two
 *       commands ({@code SETNX} then {@code PEXPIRE}) would leave a lease without expiry if we
 *       crashed in between, blocking the key forever.
 *   <li>Release is a Lua compare-and-delete: delete only if the value still carries our token. If
 *       our lease expired and another request took the key, a plain {@code DEL} would delete
 *       <i>its</i> lease.
 *   <li>Complete overwrites unconditionally: it runs after the commit, and the commit is the truth.
 * </ul>
 *
 * Any Redis failure (down, or slower than the 200 ms command timeout) makes this report {@link
 * Acquire.Unavailable}; the request continues on MySQL alone, which is slower under concurrency but
 * still exactly-once (design §2.7).
 */
@Component
public class RedisIdempotencyLeases implements IdempotencyLeases {

    private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyLeases.class);
    static final String IN_PROGRESS = "IN_PROGRESS";
    static final String COMPLETED = "COMPLETED";
    private static final Duration WARN_EVERY = Duration.ofMinutes(1);

    private static final RedisScript<Long> RELEASE_IF_OWNER =
            RedisScript.of(
                    """
                    local v = redis.call('GET', KEYS[1])
                    if v and string.sub(v, -string.len(ARGV[1])) == ARGV[1]
                       and string.sub(v, 1, string.len('IN_PROGRESS|')) == 'IN_PROGRESS|' then
                      return redis.call('DEL', KEYS[1])
                    end
                    return 0
                    """,
                    Long.class);

    private final StringRedisTemplate redis;
    private final IdempotencyProperties properties;
    private final MeterRegistry meters;
    private final Clock clock;
    private final AtomicReference<Instant> lastWarning = new AtomicReference<>(Instant.MIN);

    public RedisIdempotencyLeases(
            StringRedisTemplate redis,
            IdempotencyProperties properties,
            MeterRegistry meters,
            Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.meters = meters;
        this.clock = clock;
    }

    static String redisKey(IdempotencyScope scope) {
        return "idem:"
                + scope.merchantId()
                + ":"
                + (scope.livemode() ? "live" : "test")
                + ":"
                + scope.key();
    }

    @Override
    public Acquire tryAcquire(IdempotencyScope scope, String fingerprint) {
        String key = redisKey(scope);
        String token = UUID.randomUUID().toString();
        try {
            // Twice at most: the holder's value can expire between our SET and our GET.
            for (int attempt = 0; attempt < 2; attempt++) {
                Boolean acquired =
                        redis.opsForValue()
                                .setIfAbsent(
                                        key,
                                        IN_PROGRESS + "|" + fingerprint + "|" + token,
                                        properties.leaseTtl());
                if (Boolean.TRUE.equals(acquired)) {
                    return new Acquire.Acquired(token);
                }
                String held = redis.opsForValue().get(key);
                if (held != null) {
                    return parse(held);
                }
            }
            return new Acquire.Unavailable(); // pathological churn: let MySQL decide
        } catch (RuntimeException e) {
            unavailable("acquire", e);
            return new Acquire.Unavailable();
        }
    }

    @Override
    public void complete(IdempotencyScope scope, String fingerprint) {
        try {
            redis.opsForValue()
                    .set(redisKey(scope), COMPLETED + "|" + fingerprint, properties.completedTtl());
        } catch (RuntimeException e) {
            // The commit happened; a retry will find the record in MySQL (peek, design §2.7).
            unavailable("complete", e);
        }
    }

    @Override
    public void release(IdempotencyScope scope, String token) {
        try {
            redis.execute(RELEASE_IF_OWNER, List.of(redisKey(scope)), "|" + token);
        } catch (RuntimeException e) {
            // The lease expires by itself after lease-ttl.
            unavailable("release", e);
        }
    }

    private static Acquire parse(String value) {
        String[] parts = value.split("\\|", -1);
        if (parts.length >= 2 && (parts[0].equals(IN_PROGRESS) || parts[0].equals(COMPLETED))) {
            return new Acquire.Held(parts[0].equals(COMPLETED), parts[1]);
        }
        return new Acquire.Unavailable(); // not ours to interpret: fall back to MySQL
    }

    private void unavailable(String operation, RuntimeException e) {
        meters.counter("paystream.idempotency.redis.unavailable", "operation", operation)
                .increment();
        Instant now = clock.instant();
        Instant last = lastWarning.get();
        // One warning a minute, not one per request: an outage must not flood the logs.
        if (Duration.between(last, now).compareTo(WARN_EVERY) >= 0
                && lastWarning.compareAndSet(last, now)) {
            log.warn(
                    "Redis unavailable for idempotency ({}): falling back to MySQL only. {}",
                    operation,
                    e.toString());
        }
    }
}
