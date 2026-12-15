package com.paystream.gateway.auth;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.gateway.config.GatewayProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

/**
 * Authenticates {@code Bearer ps_test_...} / {@code ps_live_...} requests (Phase 2 design §6.3,
 * §13.3). Lookup order, cheapest first:
 *
 * <ol>
 *   <li><b>Format + checksum</b> (no I/O): typos and random garbage stop here.
 *   <li><b>L1</b>, in-process Caffeine cache keyed by {@code SHA-256(full key)}: microseconds.
 *       Holds valid keys (≤ 10 s) and rejected ones (30 s, the negative cache). Concurrent requests
 *       for the same key share one load (single-flight).
 *   <li><b>L2</b>, Redis hash {@code apikey:<prefix>} shared by all gateway instances, holding the
 *       verifier {@code SHA-256(full key)} of the key merchant-service confirmed.
 *   <li><b>merchant-service</b> {@code POST /internal/v1/api-keys/verify}: the only place that can
 *       check a secret from scratch (it holds the pepper).
 * </ol>
 *
 * <p>Why L1 is keyed by the full-key hash and not the prefix: the prefix is public. A cache keyed
 * by prefix would let a request with {@code <someone's prefix>_<wrong secret>} share (or poison)
 * the entry of the real key.
 */
public class ApiKeyAuthenticator {

    public static final String CACHE_KEY_PREFIX = "apikey:"; // contract with merchant-service

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticator.class);

    private final AsyncCache<String, CachedKey> local;
    private final ReactiveStringRedisTemplate redis;
    private final WebClient merchantService;
    private final PassportMinter passports;
    private final GatewayProperties.ApiKeyCache props;
    private final Clock clock;
    private final MeterRegistry meters;

    public ApiKeyAuthenticator(
            GatewayProperties properties,
            ReactiveStringRedisTemplate redis,
            WebClient.Builder webClients,
            PassportMinter passports,
            Clock clock,
            MeterRegistry meters) {
        this.props = properties.apiKeyCache();
        this.redis = redis;
        this.merchantService =
                webClients.baseUrl(properties.merchantServiceUrl().toString()).build();
        this.passports = passports;
        this.clock = clock;
        this.meters = meters;
        this.local =
                Caffeine.newBuilder()
                        .maximumSize(props.localMaxSize())
                        .expireAfter(new EntryExpiry())
                        .buildAsync();
    }

    /**
     * @return the caller, or empty if the key is invalid
     * @throws AuthUnavailableException (as a Mono error) if the key couldn't be checked
     */
    public Mono<Identity> authenticate(String presentedKey, String clientIp) {
        Optional<ApiKeyFormat.ParsedKey> parsed = ApiKeyFormat.parse(presentedKey);
        if (parsed.isEmpty()) {
            meters.counter("paystream.apikey.auth", "result", "malformed").increment();
            return Mono.empty();
        }
        String verifier = sha256Hex(presentedKey);
        return Mono.fromFuture(() ->
                        local.get(
                                verifier,
                                (k, executor) ->
                                        load(parsed.get(), presentedKey, verifier).toFuture()))
                .flatMap(entry -> {
                    if (entry instanceof CachedKey.Valid v && v.isUsable(clock.instant())) {
                        return Mono.just(
                                new Identity(
                                        Identity.Type.API_KEY,
                                        v.keyId(),
                                        v.merchantId(),
                                        List.of(),
                                        v.mode(),
                                        clientIp));
                    }
                    return Mono.empty();
                });
    }

    /**
     * Revocation, on every instance (Phase 6, §2.7): forget everything about this prefix. <b>L2
     * first, then L1.</b> The other order leaves a gap in which a request misses L1, finds the
     * still-ACTIVE entry in L2 and puts the revoked key straight back into L1.
     *
     * <p>The L2 delete is best effort here: if Redis is down, L1 is still evicted, and the durable
     * L2 cleaner (consumer group {@code api-gateway}) keeps retrying the delete.
     */
    public Mono<Void> evict(String prefix) {
        return deleteShared(prefix)
                .onErrorResume(e -> {
                    log.warn(
                            "Redis unavailable while evicting prefix {}: {}", prefix, e.toString());
                    return Mono.empty();
                })
                .then(Mono.fromRunnable(() -> evictLocal(prefix)));
    }

    /** Deletes the shared (L2) entry. Errors are returned, not swallowed: the caller retries. */
    public Mono<Void> deleteShared(String prefix) {
        return redis.delete(CACHE_KEY_PREFIX + prefix).then();
    }

    private void evictLocal(String prefix) {
        local.synchronous()
                .asMap()
                .values()
                .removeIf(e -> e instanceof CachedKey.Valid v && v.prefix().equals(prefix));
    }

    /** L1 miss: try L2, then merchant-service. Runs once per key even under concurrent load. */
    private Mono<CachedKey> load(ApiKeyFormat.ParsedKey parsed, String key, String verifier) {
        String redisKey = CACHE_KEY_PREFIX + parsed.prefix();
        return redis.<String, String>opsForHash()
                .entries(redisKey)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .onErrorResume(e -> {
                    log.warn("Redis unavailable for API key lookup: {}", e.toString());
                    return Mono.just(Map.of());
                })
                .flatMap(shared -> {
                    if (!shared.isEmpty()) {
                        meters.counter("paystream.apikey.auth", "result", "l2_hit").increment();
                        // The prefix is unique per key, so a different verifier means
                        // the presented secret is wrong: no need to ask merchant-service.
                        return Mono.just(
                                constantTimeEquals(shared.get("verifier"), verifier)
                                        ? fromShared(parsed.prefix(), shared)
                                        : CachedKey.INVALID);
                    }
                    return verifyRemotely(parsed.prefix(), key, verifier);
                });
    }

    private Mono<CachedKey> verifyRemotely(String prefix, String key, String verifier) {
        meters.counter("paystream.apikey.verify.calls").increment();
        return merchantService
                .post()
                .uri("/internal/v1/api-keys/verify")
                .headers(h -> h.setBearerAuth(passports.mintService()))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("api_key", key))
                .retrieve()
                .bodyToMono(VerifyResponse.class)
                .timeout(props.verifyTimeout())
                .<CachedKey>map(r ->
                        new CachedKey.Valid(
                                prefix, r.key_id(), r.merchant_id(), r.mode(), r.expires_at()))
                .flatMap(valid -> storeShared((CachedKey.Valid) valid, verifier))
                .onErrorResume(
                        WebClientResponseException.class,
                        e ->
                                e.getStatusCode() == HttpStatus.UNAUTHORIZED
                                        ? Mono.just(CachedKey.INVALID)
                                        : Mono.error(unavailable(e)))
                .onErrorMap(
                        e -> !(e instanceof AuthUnavailableException),
                        ApiKeyAuthenticator::unavailable);
    }

    private Mono<CachedKey> storeShared(CachedKey.Valid valid, String verifier) {
        Duration ttl = capToExpiry(props.sharedTtl(), valid.expiresAt());
        if (ttl.isZero()) {
            return Mono.just(valid);
        }
        String redisKey = CACHE_KEY_PREFIX + valid.prefix();
        Map<String, String> fields =
                new java.util.HashMap<>(
                        Map.of(
                                "verifier", verifier,
                                "key_id", valid.keyId(),
                                "merchant_id", valid.merchantId(),
                                "mode", valid.mode()));
        if (valid.expiresAt() != null) {
            fields.put("expires_at", valid.expiresAt().toString());
        }
        return redis.<String, String>opsForHash()
                .putAll(redisKey, fields)
                .then(redis.expire(redisKey, ttl))
                .thenReturn((CachedKey) valid)
                .onErrorReturn(valid); // L2 is an optimization; a failed write is not an error
    }

    private static CachedKey.Valid fromShared(String prefix, Map<String, String> m) {
        String expires = m.get("expires_at");
        return new CachedKey.Valid(
                prefix,
                m.get("key_id"),
                m.get("merchant_id"),
                m.get("mode"),
                expires == null ? null : Instant.parse(expires));
    }

    private Duration capToExpiry(Duration ttl, Instant expiresAt) {
        if (expiresAt == null) {
            return ttl;
        }
        Duration remaining = Duration.between(clock.instant(), expiresAt);
        if (remaining.isNegative()) {
            return Duration.ZERO;
        }
        return remaining.compareTo(ttl) < 0 ? remaining : ttl;
    }

    private static AuthUnavailableException unavailable(Throwable e) {
        return new AuthUnavailableException("API key verification unavailable", e);
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return a != null
                && MessageDigest.isEqual(
                        a.getBytes(StandardCharsets.US_ASCII),
                        b.getBytes(StandardCharsets.US_ASCII));
    }

    /** merchant-service's verify response (snake_case on the wire). */
    record VerifyResponse(String key_id, String merchant_id, String mode, Instant expires_at) {}

    /** Per-entry lifetime: valid keys ≤ local TTL and never past their own expiry. */
    private final class EntryExpiry implements Expiry<String, CachedKey> {
        @Override
        public long expireAfterCreate(String key, CachedKey value, long currentTime) {
            Duration ttl =
                    value instanceof CachedKey.Valid v
                            ? capToExpiry(props.localTtl(), v.expiresAt())
                            : props.negativeTtl();
            return Math.max(ttl.toNanos(), 1);
        }

        @Override
        public long expireAfterUpdate(
                String key, CachedKey value, long currentTime, long currentDuration) {
            return expireAfterCreate(key, value, currentTime);
        }

        @Override
        public long expireAfterRead(
                String key, CachedKey value, long currentTime, long currentDuration) {
            return currentDuration;
        }
    }
}
