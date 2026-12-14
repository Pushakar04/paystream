package com.paystream.payment.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.payment.support.AbstractPaymentIT;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * The Redis fast path (design §2.7) against real Redis and MySQL. Each Redis state is set up
 * directly, so every branch runs deterministically; the outage test pauses the real container.
 */
class IdempotencyRedisIT extends AbstractPaymentIT {

    @Autowired StringRedisTemplate redis;
    @Autowired IdempotencyLeases leases;
    @Autowired IdempotencyRecordStore store;
    @Autowired IdempotencyProperties properties;
    @Autowired GenericContainer<?> redisContainer;
    @Autowired TransactionTemplate tx;

    private static final String FINGERPRINT =
            RequestFingerprint.of("POST", "/v1/payments", JSON.valueToTree(paymentBody()));

    private static String key() {
        return "k-" + UUID.randomUUID();
    }

    private static String redisKey(Merchant m, String key) {
        return RedisIdempotencyLeases.redisKey(new IdempotencyScope(m.uuid(), false, key));
    }

    private Response create(Merchant m, String key) {
        return send("POST", "/v1/payments", m.testKey(), key, paymentBody());
    }

    @Test
    void aKeyInProgressIs409WithRetryAfterAndNothingRuns() {
        Merchant m = Merchant.random();
        String key = key();
        redis.opsForValue()
                .set(
                        redisKey(m, key),
                        "IN_PROGRESS|" + FINGERPRINT + "|other",
                        Duration.ofSeconds(60));

        Response r = create(m, key);
        Response different = send("POST", "/v1/payments", m.testKey(), key, with("amount", 1));

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("REQUEST_IN_PROGRESS");
        assertThat(r.header("Retry-After")).isEqualTo("1");
        assertThat(different.status()).isEqualTo(422);
        assertThat(different.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(payments(m)).isZero();
    }

    @Test
    void aCrashAfterCommitIsReplayedNotBlockedForTheLease() {
        Merchant m = Merchant.random();
        String key = key();
        Response first = create(m, key);
        // Simulate: committed, then crashed before marking the key COMPLETED.
        redis.opsForValue()
                .set(
                        redisKey(m, key),
                        "IN_PROGRESS|" + FINGERPRINT + "|ghost",
                        Duration.ofSeconds(60));

        Response retry = create(m, key);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(retry.raw().body()).isEqualTo(first.raw().body());
        assertThat(redis.opsForValue().get(redisKey(m, key)))
                .as("repaired, so later retries skip the peek")
                .isEqualTo("COMPLETED|" + FINGERPRINT);
    }

    @Test
    void aCompletedKeyIsRememberedForTwentyFourHours() {
        Merchant m = Merchant.random();
        String key = key();

        assertThat(create(m, key).status()).isEqualTo(201);

        assertThat(redis.opsForValue().get(redisKey(m, key))).isEqualTo("COMPLETED|" + FINGERPRINT);
        assertThat(redis.getExpire(redisKey(m, key), TimeUnit.SECONDS))
                .isBetween(Duration.ofHours(24).toSeconds() - 60, Duration.ofHours(24).toSeconds());
    }

    @Test
    void aFailedRequestReleasesItsLeaseSoTheRetryNeedNotWait() {
        Merchant m = Merchant.random();
        String key = key();

        assertThat(send("POST", "/v1/payments", m.testKey(), key, with("currency", "AUD")).status())
                .isEqualTo(400);
        assertThat(redis.hasKey(redisKey(m, key))).isFalse();

        assertThat(create(m, key).status()).isEqualTo(201); // immediately, no 409
    }

    @Test
    void releaseOnlyDeletesTheCallersOwnLease() {
        IdempotencyScope scope = new IdempotencyScope(UUID.randomUUID(), false, key());
        String redisKey = RedisIdempotencyLeases.redisKey(scope);
        // Request A's lease expired and request B took the key.
        redis.opsForValue()
                .set(redisKey, "IN_PROGRESS|" + FINGERPRINT + "|token-b", Duration.ofSeconds(60));

        leases.release(scope, "token-a");
        assertThat(redis.hasKey(redisKey)).as("A must not delete B's lease").isTrue();

        leases.release(scope, "token-b");
        assertThat(redis.hasKey(redisKey)).isFalse();

        redis.opsForValue().set(redisKey, "COMPLETED|" + FINGERPRINT, Duration.ofSeconds(60));
        leases.release(scope, FINGERPRINT); // never deletes a completed key, whatever the token
        assertThat(redis.hasKey(redisKey)).isTrue();
    }

    @Test
    void redisClaimingCompletedWithoutAMySqlRecordDoesNotBlockTheKey() {
        Merchant m = Merchant.random();
        String key = key();
        redis.opsForValue()
                .set(redisKey(m, key), "COMPLETED|" + FINGERPRINT, Duration.ofSeconds(60));

        Response r = create(m, key);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Idempotency-Replayed")).isEqualTo("false");
        assertThat(payments(m)).isOne();
    }

    /** Exit criterion 2: Redis unreachable mid-run → still exactly one payment, no errors. */
    @Test
    void withRedisPausedFiftyParallelCreatesStillMakeExactlyOnePayment() throws Exception {
        Merchant m = Merchant.random();
        String passport = m.testKey();
        String key = key();
        double unavailable = redisUnavailable();
        String containerId = redisContainer.getContainerId();

        List<Response> responses;
        DockerClientFactory.instance().client().pauseContainerCmd(containerId).exec();
        try {
            responses =
                    parallel(50, () -> send("POST", "/v1/payments", passport, key, paymentBody()));
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(containerId).exec();
        }

        // No lease, so no 409s: duplicates wait on MySQL's primary key and then replay.
        assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
        assertThat(responses.stream().map(r -> r.body().path("id").asString()).distinct())
                .hasSize(1);
        assertThat(payments(m)).isOne();
        assertThat(records(m)).isOne();
        assertThat(redisUnavailable() - unavailable).isGreaterThanOrEqualTo(50);

        // Back to normal once Redis returns.
        Merchant after = Merchant.random();
        String afterKey = key();
        assertThat(create(after, afterKey).status()).isEqualTo(201);
        assertThat(redis.opsForValue().get(redisKey(after, afterKey))).startsWith("COMPLETED|");
    }

    @Test
    void purgeDeletesOnlyExpiredRecordsInBoundedBatches() {
        UUID merchant = UUID.randomUUID();
        Instant created = Instant.parse("2020-01-01T00:00:00Z");
        for (int i = 0; i < 5; i++) {
            insert(merchant, "old-" + i, created, created.plus(Duration.ofDays(1)));
        }
        insert(merchant, "live-on", created, Instant.parse("2020-12-31T00:00:00Z"));
        IdempotencyPurgeJob job =
                new IdempotencyPurgeJob(
                        store,
                        new IdempotencyProperties(
                                properties.retention(),
                                properties.leaseTtl(),
                                properties.completedTtl(),
                                new IdempotencyProperties.Purge(true, Duration.ofHours(1), 2, 2)),
                        Clock.systemUTC(),
                        meters);
        Instant now = Instant.parse("2020-06-01T00:00:00Z");

        assertThat(job.purge(now)).as("2 batches of 2").isEqualTo(4);
        assertThat(job.purge(now)).isEqualTo(1);
        assertThat(job.purge(now)).isZero();
        assertThat(store.find(new IdempotencyScope(merchant, false, "live-on"))).isPresent();
    }

    private void insert(UUID merchant, String key, Instant created, Instant expires) {
        tx.executeWithoutResult(s ->
                store.insert(
                        new IdempotencyScope(merchant, false, key),
                        new IdempotentCall(key, "POST", "/v1/payments", FINGERPRINT),
                        new StoredResponse(201, "{}", "payment", UUID.randomUUID()),
                        created,
                        expires));
    }

    private double redisUnavailable() {
        return meters.find("paystream.idempotency.redis.unavailable").counters().stream()
                .mapToDouble(c -> c.count())
                .sum();
    }
}
