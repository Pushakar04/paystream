package com.paystream.gateway.it;

import static com.paystream.gateway.support.MerchantEventRecords.producerRecord;
import static com.paystream.gateway.support.MerchantEventRecords.revoked;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.Topics;
import com.paystream.gateway.ApiGatewayApplication;
import com.paystream.gateway.auth.ApiKeyAuthenticator;
import com.paystream.gateway.auth.revocation.PoisonEventException;
import com.paystream.gateway.auth.revocation.RevocationTopics;
import com.paystream.gateway.support.AbstractGatewayIT;
import com.paystream.gateway.support.MerchantEventRecords;
import com.paystream.gateway.support.StubMerchantService.KeyInfo;
import com.paystream.test.containers.KafkaContainerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Phase 6 §2.7, §2.8: revocations from Kafka, on a real broker and real Redis.
 *
 * <p>The L1 TTL is raised to 60 s here, so a 401 within a few seconds can only come from the
 * revocation, not from the cache entry expiring.
 */
@Import({KafkaContainerConfig.class, RevocationConsumerIT.SourceTopic.class})
@TestPropertySource(
        properties = {
            "paystream.gateway.revocation.enabled=true",
            "paystream.gateway.api-key-cache.local-ttl=60s",
            "paystream.kafka.provision-topics=true"
        })
class RevocationConsumerIT extends AbstractGatewayIT {

    private static final String TOPIC = MerchantEventRecords.TOPIC;
    private static final Duration WAIT = Duration.ofSeconds(20);

    /** merchant-service creates this topic in real life; here the test does. */
    @TestConfiguration(proxyBeanMethods = false)
    static class SourceTopic {
        @Bean
        NewTopic merchantEvents() {
            return TopicBuilder.name(TOPIC).partitions(Topics.MERCHANT_EVENTS.partitions()).build();
        }
    }

    @Autowired KafkaTemplate<String, byte[]> kafka;
    @Autowired ConsumerFactory<String, byte[]> consumers;
    @Autowired KafkaAdmin admin;
    @Autowired KafkaContainer kafkaContainer;
    @Autowired MeterRegistry meters;

    @Autowired
    @Qualifier("redisContainer") GenericContainer<?> redisContainer;

    @Autowired
    @Qualifier("revocationL2Cleaner") KafkaMessageListenerContainer<String, byte[]> l2Cleaner;

    @Test
    void revocationReachesEveryGatewayInstance() throws Exception {
        try (ConfigurableApplicationContext second = startSecondGateway()) {
            int secondPort =
                    second.getEnvironment().getRequiredProperty("local.server.port", int.class);
            awaitBroadcastReady(meters, second.getBean(MeterRegistry.class));

            ApiKeyFormat.GeneratedKey key = ApiKeyFormat.generate(ApiKeyMode.TEST);
            String merchant = PublicIds.newId(IdPrefix.MERCHANT);
            STUB.registerKey(key.plaintext(), info(merchant));
            // Both instances cache the key in L1 (and one of them in L2).
            assertThat(get("/v1/api-keys", key.plaintext()).status()).isEqualTo(200);
            assertThat(statusOn(secondPort, key.plaintext())).isEqualTo(200);
            assertThat(redis.hasKey(l2Key(key))).isTrue();

            // merchant-service revokes: the row commits, the relay publishes api_key.revoked.
            STUB.validKeys.remove(key.plaintext());
            Instant sent = Instant.now();
            kafka.send(producerRecord(revoked(merchant, key.parts().prefix()))).get();

            eventually(() ->
                    get("/v1/api-keys", key.plaintext()).status() == 401
                            && statusOn(secondPort, key.plaintext()) == 401);
            Duration took = Duration.between(sent, Instant.now());
            System.out.printf("revocation → 401 on both gateways: %d ms%n", took.toMillis());
            assertThat(took).isLessThan(Duration.ofSeconds(10)); // well under the 60 s L1 TTL
            assertThat(redis.hasKey(l2Key(key))).isFalse();
        }
    }

    @Test
    void theL2CleanerCommitsOnlyAfterTheRedisDeleteAndRetriesUntilRedisIsBack() throws Exception {
        String prefix = ApiKeyFormat.generate(ApiKeyMode.TEST).parts().prefix();
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        redis.opsForValue().set(ApiKeyAuthenticator.CACHE_KEY_PREFIX + prefix, "stale ACTIVE");
        awaitGroupCaughtUp();

        var paused = redisContainer.getDockerClient();
        paused.pauseContainerCmd(redisContainer.getContainerId()).exec();
        try {
            kafka.send(producerRecord(revoked(merchant, prefix))).get();
            Thread.sleep(3_000); // several retries (200 ms, 400 ms, 800 ms, 1.6 s ...)
            assertThat(lag()).as("not committed while Redis is down").isEqualTo(1);
        } finally {
            paused.unpauseContainerCmd(redisContainer.getContainerId()).exec();
        }

        eventually(() ->
                !Boolean.TRUE.equals(redis.hasKey(ApiKeyAuthenticator.CACHE_KEY_PREFIX + prefix)));
        eventually(() -> lag() == 0);
    }

    @Test
    void theL2CleanerResumesFromItsCommittedOffsetAfterADowntime() throws Exception {
        String prefix = ApiKeyFormat.generate(ApiKeyMode.TEST).parts().prefix();
        awaitGroupCaughtUp();

        l2Cleaner.stop(); // every gateway down (the broadcast doesn't touch this L2 entry below)
        try {
            kafka.send(producerRecord(revoked(PublicIds.newId(IdPrefix.MERCHANT), prefix))).get();
            Thread.sleep(500);
            // The broadcast listener deleted L2 already; put it back as a slow verify would.
            redis.opsForValue().set(ApiKeyAuthenticator.CACHE_KEY_PREFIX + prefix, "stale ACTIVE");
            assertThat(lag()).isEqualTo(1);
        } finally {
            l2Cleaner.start();
        }

        eventually(() ->
                !Boolean.TRUE.equals(redis.hasKey(ApiKeyAuthenticator.CACHE_KEY_PREFIX + prefix)));
        eventually(() -> lag() == 0);
    }

    @Test
    void poisonGoesToTheDeadLetterTopicAndThePartitionKeepsFlowing() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String prefix = ApiKeyFormat.generate(ApiKeyMode.TEST).parts().prefix();
        awaitGroupCaughtUp();
        double deadBefore = counter("paystream.consumer.dlt");

        // Same key → same partition: the valid revocation queues behind the poison.
        byte[] garbage = ("poison-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var poison =
                kafka.send(
                                MerchantEventRecords.producerRecord(
                                        merchant,
                                        garbage,
                                        Map.of(
                                                "event_type",
                                                "api_key.revoked",
                                                "event_version",
                                                "1")))
                        .get();
        redis.opsForValue().set(ApiKeyAuthenticator.CACHE_KEY_PREFIX + prefix, "stale ACTIVE");
        kafka.send(producerRecord(revoked(merchant, prefix))).get();

        eventually(() -> lag() == 0);
        assertThat(redis.hasKey(ApiKeyAuthenticator.CACHE_KEY_PREFIX + prefix)).isFalse();
        assertThat(counter("paystream.consumer.dlt") - deadBefore).isEqualTo(1);

        ConsumerRecord<String, byte[]> dead = findDeadLetter(garbage);
        assertThat(dead.key()).isEqualTo(merchant);
        assertThat(dead.partition()).isEqualTo(poison.getRecordMetadata().partition());
        assertThat(header(dead, "event_type")).isEqualTo("api_key.revoked"); // originals kept
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn"))
                .isEqualTo(PoisonEventException.class.getName());
        assertThat(header(dead, "kafka_dlt-original-offset")).isNotNull();
    }

    // --- helpers -------------------------------------------------------------------------------

    private ConfigurableApplicationContext startSecondGateway() {
        return new SpringApplicationBuilder(ApiGatewayApplication.class)
                .profiles("it")
                .run(
                        "--server.port=0",
                        "--REDIS_HOST=" + redisContainer.getHost(),
                        "--spring.data.redis.port=" + redisContainer.getMappedPort(6379),
                        "--KAFKA_BOOTSTRAP_SERVERS=" + kafkaContainer.getBootstrapServers(),
                        "--paystream.gateway.merchant-service-url=" + STUB.url(),
                        "--paystream.gateway.payment-service-url=" + STUB.url(),
                        "--paystream.gateway.ledger-service-url=" + STUB.url(),
                        "--paystream.gateway.notification-service-url=" + STUB.url(),
                        "--paystream.gateway.reporting-service-url=" + STUB.url(),
                        "--paystream.gateway.revocation.enabled=true",
                        "--paystream.gateway.api-key-cache.local-ttl=60s");
    }

    /**
     * The broadcast listener starts at the end of the log, so a revocation sent before it has found
     * that end would be (correctly) ignored. Send throwaway revocations until both instances have
     * processed one.
     */
    private void awaitBroadcastReady(MeterRegistry... instances) throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        Instant deadline = Instant.now().plus(WAIT);
        while (!allProcessed(instances)) {
            assertThat(Instant.now()).as("broadcast listeners ready").isBefore(deadline);
            String warmUp = ApiKeyFormat.generate(ApiKeyMode.TEST).parts().prefix();
            kafka.send(producerRecord(revoked(merchant, warmUp))).get();
            Thread.sleep(250);
        }
    }

    private static boolean allProcessed(MeterRegistry... instances) {
        for (MeterRegistry m : instances) {
            var c = m.find("paystream.consumer.processed").tag("group", "broadcast").counter();
            if (c == null || c.count() == 0) {
                return false;
            }
        }
        return true;
    }

    private int statusOn(int port, String key) {
        try {
            var request =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(
                                            "http://localhost:" + port + "/v1/api-keys"))
                            .header("Authorization", "Bearer " + key)
                            .GET()
                            .build();
            return http.send(request, java.net.http.HttpResponse.BodyHandlers.discarding())
                    .statusCode();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitGroupCaughtUp() {
        eventually(() -> lag() == 0);
    }

    /** End offsets minus the group's committed offsets, over all partitions. */
    private long lag() {
        try (AdminClient client = AdminClient.create(admin.getConfigurationProperties());
                Consumer<String, byte[]> consumer =
                        consumers.createConsumer("lag-" + UUID.randomUUID(), null)) {
            Map<TopicPartition, OffsetAndMetadata> committed =
                    client.listConsumerGroupOffsets(RevocationTopics.GROUP)
                            .partitionsToOffsetAndMetadata()
                            .get();
            Set<TopicPartition> partitions =
                    IntStream.range(0, Topics.MERCHANT_EVENTS.partitions())
                            .mapToObj(p -> new TopicPartition(TOPIC, p))
                            .collect(Collectors.toSet());
            long lag = 0;
            for (var end : consumer.endOffsets(partitions).entrySet()) {
                OffsetAndMetadata c = committed.get(end.getKey());
                lag += end.getValue() - (c == null ? 0 : c.offset());
            }
            return lag;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ConsumerRecord<String, byte[]> findDeadLetter(byte[] value) {
        try (Consumer<String, byte[]> consumer =
                consumers.createConsumer("dlt-reader-" + UUID.randomUUID(), null)) {
            consumer.subscribe(List.of(RevocationTopics.DLT.name()));
            Instant deadline = Instant.now().plus(WAIT);
            List<ConsumerRecord<String, byte[]>> seen = new ArrayList<>();
            while (Instant.now().isBefore(deadline)) {
                for (var r : consumer.poll(Duration.ofMillis(500))) {
                    seen.add(r);
                    if (java.util.Arrays.equals(r.value(), value)) {
                        return r;
                    }
                }
            }
            throw new AssertionError("no dead letter found among " + seen.size() + " records");
        }
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        var h = record.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private double counter(String name) {
        var c = meters.find(name).counter();
        return c == null ? 0 : c.count();
    }

    private static void eventually(BooleanSupplier condition) {
        Instant deadline = Instant.now().plus(WAIT);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("condition not met within " + WAIT);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static String l2Key(ApiKeyFormat.GeneratedKey key) {
        return ApiKeyAuthenticator.CACHE_KEY_PREFIX + key.parts().prefix();
    }

    private static KeyInfo info(String merchant) {
        return new KeyInfo(PublicIds.newId(IdPrefix.API_KEY), merchant, "test", null);
    }
}
