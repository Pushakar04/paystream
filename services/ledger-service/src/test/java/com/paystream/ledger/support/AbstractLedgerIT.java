package com.paystream.ledger.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.TopicSpec;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.ledger.messaging.LedgerTopics;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.containers.MySqlContainerConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The whole service against MySQL and Kafka, consumer and outbox relay running as in production.
 * Tests play payment-service: they publish payment events and read what the ledger booked and
 * announced. One context (and one pair of containers) for every ledger IT.
 */
@SpringBootTest
@Import({
    MySqlContainerConfig.class,
    KafkaContainerConfig.class,
    AbstractLedgerIT.PaymentEventsTopic.class
})
@ActiveProfiles("it")
public abstract class AbstractLedgerIT {

    protected static final EventCodec CODEC = new EventCodec();

    @Autowired protected KafkaContainer kafka;
    @Autowired protected JdbcTemplate jdbc;

    private static KafkaProducer<String, byte[]> producer;

    /** In production payment-service provisions it; here the test is the producer. */
    @TestConfiguration(proxyBeanMethods = false)
    static class PaymentEventsTopic {
        @Bean
        NewTopic paymentEventsTopic() {
            TopicSpec s = LedgerTopics.SOURCE;
            return new NewTopic(s.name(), s.partitions(), (short) 1);
        }
    }

    @AfterAll
    static void closeProducer() {
        if (producer != null) {
            producer.close();
            producer = null;
        }
    }

    /** {@code payment.captured} as payment-service writes it (aggregate version 4). */
    protected static EventEnvelope captured(String merchant, String payment, long amount) {
        Instant now = Instant.now();
        return EventEnvelope.builder(
                        new PaymentCapturedV1(
                                payment, PaymentStatus.CAPTURED, amount, "INR", amount, now))
                .aggregateVersion(4)
                .merchantId(merchant)
                .livemode(false)
                .occurredAt(now)
                .producer("payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(PublicIds.newId(IdPrefix.EVENT))
                .build();
    }

    protected void publish(EventEnvelope event) {
        publishRaw(event.aggregateId(), CODEC.encode(event));
    }

    protected void publishRaw(String key, byte[] value) {
        try {
            producer().send(new ProducerRecord<>(LedgerTopics.SOURCE.name(), key, value)).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected int entriesFor(String payment) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM journal_entries WHERE reference_id = ?",
                Integer.class,
                bytes(PublicIds.decode(IdPrefix.PAYMENT, payment)));
    }

    protected static byte[] bytes(java.util.UUID id) {
        return com.paystream.ledger.infrastructure.Binary.bytes(id);
    }

    protected static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(what + ": not within 30 s");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** Waits up to 30 s for a decodable record on {@code topic} that matches. */
    protected EventEnvelope awaitOne(TopicSpec topic, Predicate<EventEnvelope> match) {
        List<ConsumerRecord<String, byte[]>> found =
                awaitRecords(
                        topic,
                        r -> {
                            DecodeResult d = CODEC.decode(r.value());
                            return d instanceof DecodeResult.Decoded(var e) && match.test(e);
                        });
        return ((DecodeResult.Decoded) CODEC.decode(found.getFirst().value())).envelope();
    }

    /** Reads every partition from the beginning (no group) until one record matches. */
    protected List<ConsumerRecord<String, byte[]>> awaitRecords(
            TopicSpec topic, Predicate<ConsumerRecord<String, byte[]>> match) {
        Map<String, Object> config =
                Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        kafka.getBootstrapServers(),
                        ConsumerConfig.ISOLATION_LEVEL_CONFIG,
                        "read_committed",
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                        false);
        List<ConsumerRecord<String, byte[]>> matches = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer =
                new KafkaConsumer<>(
                        config, new StringDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> partitions =
                    IntStream.range(0, topic.partitions())
                            .mapToObj(p -> new TopicPartition(topic.name(), p))
                            .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (matches.isEmpty() && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                    if (match.test(r)) {
                        matches.add(r);
                    }
                }
            }
        }
        if (matches.isEmpty()) {
            throw new AssertionError("nothing matching on " + topic.name() + " within 30 s");
        }
        return matches;
    }

    private KafkaProducer<String, byte[]> producer() {
        if (producer == null) {
            producer =
                    new KafkaProducer<>(
                            Map.of(
                                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                                    kafka.getBootstrapServers(),
                                    ProducerConfig.ACKS_CONFIG,
                                    "all"),
                            new StringSerializer(),
                            new ByteArraySerializer());
        }
        return producer;
    }
}
