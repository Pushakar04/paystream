package com.paystream.recon.support;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.TopicSpec;
import com.paystream.recon.messaging.ReconTopics;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.containers.MySqlContainerConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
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
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The whole service against MySQL and Kafka, consumer and outbox relay running as in production.
 * Tests play the other services (they publish replies, payment and ledger events) and the bank
 * (they write activity files into a temporary directory), then ingest and run directly. Every test
 * starts from empty reconciliation tables and an empty files directory.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import({
    MySqlContainerConfig.class,
    KafkaContainerConfig.class,
    AbstractReconIT.SourceTopics.class
})
@ActiveProfiles("it")
public abstract class AbstractReconIT {

    protected static final EventCodec CODEC = new EventCodec();
    protected static final Path FILES = temporaryDirectory();

    @Autowired protected KafkaContainer kafka;
    @Autowired protected JdbcTemplate jdbc;

    private static KafkaProducer<String, byte[]> producer;

    @DynamicPropertySource
    static void filesDir(DynamicPropertyRegistry registry) {
        registry.add("paystream.recon.files-dir", FILES::toString);
    }

    /** In production their owners provision them; here the tests are the producers. */
    @TestConfiguration(proxyBeanMethods = false)
    static class SourceTopics {
        @Bean
        KafkaAdmin.NewTopics sourceTopics() {
            return new KafkaAdmin.NewTopics(
                    ReconTopics.SOURCES.stream()
                            .map(s -> new NewTopic(s.name(), s.partitions(), (short) 1))
                            .toArray(NewTopic[]::new));
        }
    }

    @BeforeEach
    void emptyReconciliation() throws IOException {
        for (String table :
                List.of(
                        "file_records",
                        "recon_files",
                        "resolutions",
                        "discrepancies",
                        "recon_runs",
                        "our_operations",
                        "money_movements",
                        "ledger_postings",
                        "payments")) {
            jdbc.update("DELETE FROM " + table);
        }
        try (Stream<Path> files = Files.list(FILES)) {
            for (Path f : files.toList()) {
                Files.delete(f);
            }
        }
    }

    @AfterAll
    static void closeProducer() {
        if (producer != null) {
            producer.close();
            producer = null;
        }
    }

    /** Publishes on the event's own topic, keyed by its aggregate, like its real producer. */
    protected void publish(EventEnvelope... events) {
        for (EventEnvelope e : events) {
            try {
                producer()
                        .send(
                                new ProducerRecord<>(
                                        e.type().topic().name(), e.aggregateId(), CODEC.encode(e)))
                        .get();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    protected int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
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

    /** Waits up to 30 s for every decodable record on {@code topic} that matches (at least one). */
    protected List<EventEnvelope> awaitEvents(TopicSpec topic, Predicate<EventEnvelope> match) {
        Map<String, Object> config =
                Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        kafka.getBootstrapServers(),
                        ConsumerConfig.ISOLATION_LEVEL_CONFIG,
                        "read_committed",
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                        false);
        List<EventEnvelope> matches = new ArrayList<>();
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
            long quietUntil = Long.MAX_VALUE;
            while (System.nanoTime() < Math.min(deadline, quietUntil)) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                    if (CODEC.decode(r.value()) instanceof DecodeResult.Decoded(var e)
                            && match.test(e)) {
                        matches.add(e);
                        quietUntil = System.nanoTime() + Duration.ofSeconds(2).toNanos();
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

    private static Path temporaryDirectory() {
        try {
            return Files.createTempDirectory("recon-files");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
