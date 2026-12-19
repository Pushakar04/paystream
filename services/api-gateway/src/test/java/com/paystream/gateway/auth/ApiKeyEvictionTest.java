package com.paystream.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.gateway.config.GatewayProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Phase 6 §2.7: a revocation must delete L2 <b>before</b> evicting L1. Otherwise a request that
 * misses L1 in between refills it from the still-ACTIVE L2 entry.
 */
class ApiKeyEvictionTest {

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ReactiveHashOperations<String, Object, Object> hashes =
            mock(ReactiveHashOperations.class);

    private final AtomicInteger l2Reads = new AtomicInteger();
    private final ApiKeyFormat.GeneratedKey key = ApiKeyFormat.generate(ApiKeyMode.TEST);
    private ApiKeyAuthenticator authenticator;

    @BeforeEach
    void setUp() {
        when(redis.opsForHash()).thenReturn(hashes);
        Map<Object, Object> l2Entry =
                Map.of(
                        "verifier", ApiKeyAuthenticator.sha256Hex(key.plaintext()),
                        "key_id", PublicIds.newId(IdPrefix.API_KEY),
                        "merchant_id", PublicIds.newId(IdPrefix.MERCHANT),
                        "mode", "test");
        when(hashes.entries(anyString()))
                .thenAnswer(inv -> {
                    l2Reads.incrementAndGet();
                    return Flux.fromIterable(l2Entry.entrySet());
                });
        GatewayProperties properties =
                new GatewayProperties(
                        URI.create("http://merchant.invalid"),
                        URI.create("http://payment.invalid"),
                        URI.create("http://ledger.invalid"),
                        URI.create("http://notification.invalid"),
                        URI.create("http://reporting.invalid"),
                        new GatewayProperties.Passport(
                                "paystream-gateway",
                                "paystream-services",
                                Duration.ofSeconds(60),
                                null,
                                true),
                        null,
                        new GatewayProperties.ApiKeyCache(
                                Duration.ofMinutes(1),
                                1_000,
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(30),
                                Duration.ofSeconds(2)),
                        null,
                        Map.of(),
                        null,
                        1);
        Clock clock = Clock.systemUTC();
        authenticator =
                new ApiKeyAuthenticator(
                        properties,
                        redis,
                        WebClient.builder(),
                        new PassportMinter(properties.passport(), clock),
                        clock,
                        new SimpleMeterRegistry());
        // Fill L1 (from L2), then prove the next request is an L1 hit.
        assertThat(authenticate()).isTrue();
        assertThat(authenticate()).isTrue();
        assertThat(l2Reads).hasValue(1);
    }

    @Test
    void l2IsDeletedWhileL1StillHoldsTheKey() {
        AtomicBoolean l1HeldKeyDuringL2Delete = new AtomicBoolean();
        when(redis.delete(anyString()))
                .thenAnswer(inv -> {
                    int before = l2Reads.get();
                    authenticate(); // L1 hit if L1 still holds the key: no L2 read
                    l1HeldKeyDuringL2Delete.set(l2Reads.get() == before);
                    return Mono.just(1L);
                });

        authenticator.evict(key.parts().prefix()).block();

        assertThat(l1HeldKeyDuringL2Delete).isTrue();
        authenticate();
        assertThat(l2Reads).as("L1 was evicted afterwards").hasValue(2);
    }

    @Test
    void l1IsEvictedEvenWhenRedisIsDown() {
        when(redis.delete(anyString()))
                .thenReturn(Mono.error(new RedisConnectionFailureException("down")));

        authenticator.evict(key.parts().prefix()).block();

        authenticate();
        assertThat(l2Reads).hasValue(2);
    }

    @Test
    void theDurableCleanerSeesRedisErrors() {
        when(redis.delete(anyString()))
                .thenReturn(Mono.error(new RedisConnectionFailureException("down")));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> authenticator.deleteShared(key.parts().prefix()).block())
                .isInstanceOf(RedisConnectionFailureException.class);
    }

    private boolean authenticate() {
        return authenticator.authenticate(key.plaintext(), "127.0.0.1").blockOptional().isPresent();
    }
}
