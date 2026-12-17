package com.paystream.payment.fault;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.support.AbstractPaymentHttpIT;
import com.paystream.test.containers.ContainerImages;
import com.paystream.test.faults.FaultProxy;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Phase 11 fault suite, payment-service side (design §8: F11-f, F11-g, F11-j). MySQL and Redis are
 * reached through Toxiproxy, so the test can make them slow or cut them off mid-run; Kafka is
 * paused (a paused broker is the worst case: connections stay open, nothing answers).
 *
 * <p>Its own Spring context and containers: the usual ones are wired by {@code @ServiceConnection},
 * which can't be pointed at a proxy.
 */
@Tag("fault")
class PaymentFaultIT extends AbstractPaymentHttpIT {

    private static final MySQLContainer MYSQL =
            new MySQLContainer(ContainerImages.MYSQL)
                    .withDatabaseName("paystream_test")
                    .withCommand(
                            "--transaction-isolation=READ-COMMITTED",
                            "--character-set-server=utf8mb4",
                            "--collation-server=utf8mb4_0900_ai_ci",
                            "--default-time-zone=+00:00");
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(ContainerImages.REDIS).withExposedPorts(6379);
    private static final KafkaContainer KAFKA = new KafkaContainer(ContainerImages.KAFKA);

    private static final FaultProxy DB;
    private static final FaultProxy CACHE;

    static {
        MYSQL.start();
        REDIS.start();
        KAFKA.start();
        DB = FaultProxy.toHostPort("payment-mysql", MYSQL.getMappedPort(3306));
        CACHE = FaultProxy.toHostPort("payment-redis", REDIS.getMappedPort(6379));
    }

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry r) {
        r.add(
                "spring.datasource.url",
                () ->
                        "jdbc:mysql://%s:%d/paystream_test?sslMode=DISABLED&allowPublicKeyRetrieval=true"
                                        .formatted(DB.host(), DB.port())
                                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
        r.add("spring.data.redis.host", CACHE::host);
        r.add("spring.data.redis.port", CACHE::port);
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        r.add("paystream.kafka.provision-topics", () -> "true");
        r.add("paystream.outbox.enabled", () -> "true");
        r.add("paystream.outbox.lease-attempt-interval", () -> "200ms");
        r.add("paystream.outbox.lease-ttl", () -> "2s");
        r.add("paystream.outbox.producer.max.block.ms", () -> "2000");
        r.add("paystream.outbox.producer.request.timeout.ms", () -> "2000");
        r.add("paystream.outbox.producer.delivery.timeout.ms", () -> "4000");
        // P11-8 with test-sized numbers: 3 s instead of 5 min
        r.add("paystream.shedding.enabled", () -> "true");
        r.add("paystream.shedding.outbox-age", () -> "3s");
        r.add("paystream.shedding.check-interval", () -> "300ms");
    }

    @AfterEach
    void healEverything() {
        DB.heal();
        CACHE.heal();
        var docker = DockerClientFactory.instance().client();
        if (Boolean.TRUE.equals(
                docker.inspectContainerCmd(KAFKA.getContainerId()).exec().getState().getPaused())) {
            docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }
    }

    private static String key() {
        return "fault-" + UUID.randomUUID();
    }

    /** F11-f: the database is gone. 503 with Retry-After, never a 500; the retry works after. */
    @Test
    void databaseDownIs503AndTheSameKeyWorksAfterRecovery() {
        Merchant m = Merchant.random();
        String key = key();

        DB.down();
        long started = System.nanoTime();
        Response create = send("POST", "/v1/payments", m.testKey(), key, paymentBody());
        Response read = get("/v1/payments/" + PublicIds.newId(IdPrefix.PAYMENT), m.testKey());
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        for (Response r : List.of(create, read)) {
            assertThat(r.status()).as(r.raw().body()).isEqualTo(503);
            assertThat(r.code()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(r.header("Retry-After")).isEqualTo("1");
        }
        assertThat(took).as("fails fast: Hikari's 2 s connection timeout").isLessThan(seconds(10));

        DB.heal();
        Response retry =
                until(
                        () -> send("POST", "/v1/payments", m.testKey(), key, paymentBody()),
                        r -> r.status() != 503,
                        seconds(15));

        assertThat(retry.status()).as(retry.raw().body()).isEqualTo(201);
        assertThat(retry.header("Idempotency-Replayed")).isEqualTo("false");
        assertThat(payments(m)).isOne();
    }

    /**
     * F11-f: the database answers, slowly: each reply 6 s late, past the 5 s query timeout. The
     * request fails as 503, not 500 and not a thread held for a minute; nothing is half-written.
     */
    @Test
    void slowDatabaseIs503AndNothingIsPartiallyCommitted() {
        Merchant m = Merchant.random();
        String key = key();

        DB.latency(Duration.ofSeconds(6));
        Response slow = send("POST", "/v1/payments", m.testKey(), key, paymentBody());
        DB.heal();

        assertThat(slow.status()).as(slow.raw().body()).isEqualTo(503);
        assertThat(slow.header("Retry-After")).isEqualTo("1");
        Response retry =
                until(
                        () -> send("POST", "/v1/payments", m.testKey(), key, paymentBody()),
                        r -> r.status() != 503,
                        seconds(15));
        assertThat(retry.status()).as(retry.raw().body()).isEqualTo(201);
        assertThat(payments(m)).as("the slow attempt left nothing behind").isOne();
        assertThat(records(m)).isOne();
    }

    /**
     * F11-g: Kafka down. Payments can still be created and read; once the oldest unpublished event
     * is older than the threshold, confirms are refused with 503 and {@code Retry-After: 30}. After
     * the broker is back the outbox drains, and the same confirm, same key, is accepted.
     */
    @Test
    void kafkaDownShedsConfirmsUntilTheOutboxDrains() {
        Merchant m = Merchant.random();
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(KAFKA.getContainerId()).exec();

        String id = createdPaymentId(m); // creating needs no bank: accepted
        until(() -> gauge("paystream.shedding.active"), on -> on == 1.0, seconds(20));

        String confirmKey = key();
        Response confirm =
                send("POST", "/v1/payments/" + id + "/confirm", m.testKey(), confirmKey, null);
        Response confirmOnCreate =
                send("POST", "/v1/payments", m.testKey(), key(), with("confirm", true));
        Response read = get("/v1/payments/" + id, m.testKey());

        for (Response r : List.of(confirm, confirmOnCreate)) {
            assertThat(r.status()).as(r.raw().body()).isEqualTo(503);
            assertThat(r.code()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(r.header("Retry-After")).isEqualTo("30");
        }
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.body().path("status").asString()).isEqualTo("CREATED");
        assertThat(records(m)).as("a refused request leaves no idempotency record").isOne();

        docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
        until(() -> gauge("paystream.shedding.active"), on -> on == 0.0, seconds(60));

        Response again =
                send("POST", "/v1/payments/" + id + "/confirm", m.testKey(), confirmKey, null);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(202);
        assertThat(again.header("Idempotency-Replayed")).isEqualTo("false");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL"
                                        + " AND created_at < NOW(6) - INTERVAL 3 SECOND",
                                Integer.class))
                .as("the backlog drained")
                .isZero();
    }

    /**
     * F11-j: Redis down. Idempotency falls back to MySQL's primary key (Phase 4 §2.7): 20 identical
     * requests at once still make exactly one payment.
     */
    @Test
    void redisDownStillMakesExactlyOnePayment() throws Exception {
        Merchant m = Merchant.random();
        String key = key();
        String passport = m.testKey();

        CACHE.down();
        List<Response> responses =
                parallel(20, () -> send("POST", "/v1/payments", passport, key, paymentBody()));

        assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
        assertThat(responses.stream().map(r -> r.body().path("id").asString()).distinct())
                .hasSize(1);
        assertThat(responses.stream().filter(r -> "false".equals(r.header("Idempotency-Replayed"))))
                .hasSize(1);
        assertThat(payments(m)).isOne();
        assertThat(records(m)).isOne();
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    private static Duration seconds(int s) {
        return Duration.ofSeconds(s);
    }

    /** Calls {@code action} until {@code done} accepts its result or {@code limit} passes. */
    private static <T> T until(Supplier<T> action, Predicate<T> done, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        T last = action.get();
        while (!done.test(last)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("still " + last + " after " + limit);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            last = action.get();
        }
        return last;
    }
}
