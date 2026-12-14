package com.paystream.merchant.infrastructure;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Tells every gateway instance to forget an API key <i>now</i>, instead of when its cache entry
 * expires (Phase 2 design §6.4).
 *
 * <ol>
 *   <li>{@code DEL apikey:<prefix>} removes the shared (L2) Redis entry.
 *   <li>{@code PUBLISH apikey-revocations <prefix>} makes every gateway drop its in-process (L1)
 *       Caffeine entry.
 * </ol>
 *
 * Called only <b>after</b> the database transaction commits: invalidating first would let a
 * concurrent request re-cache the old (still committed) state. Pub/sub is fire-and-forget: a
 * gateway that is disconnected at that moment misses the message, so its short L1 TTL (10 s) is the
 * backstop. Kafka-based durable invalidation arrives with the outbox in Phase 6.
 */
@Component
public class ApiKeyCacheInvalidator {

    /** Shared contract with the gateway (Phase 2b). Changing these breaks revocation. */
    public static final String CACHE_KEY_PREFIX = "apikey:";

    public static final String REVOCATION_CHANNEL = "apikey-revocations";

    private static final Logger log = LoggerFactory.getLogger(ApiKeyCacheInvalidator.class);
    private static final int ATTEMPTS = 3;

    private final StringRedisTemplate redis;

    public ApiKeyCacheInvalidator(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * @throws PaystreamException SERVICE_UNAVAILABLE after 3 failed attempts. The database change
     *     is already committed; the client retries the (idempotent) request, which re-runs the
     *     invalidation.
     */
    public void invalidate(String keyPrefix) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                redis.delete(CACHE_KEY_PREFIX + keyPrefix);
                redis.convertAndSend(REVOCATION_CHANNEL, keyPrefix);
                return;
            } catch (DataAccessException e) {
                log.warn("API key cache invalidation attempt {} failed", attempt, e);
                sleep(100L * attempt);
            }
        }
        throw new PaystreamException(
                ErrorCode.SERVICE_UNAVAILABLE,
                "The change was saved, but could not be propagated to the API gateway yet."
                        + " Retry the request.");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
