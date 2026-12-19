package com.paystream.reporting.support;

import static com.paystream.reporting.infrastructure.Binary.bytes;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.TopicSpec;
import com.paystream.reporting.messaging.ReportingTopics;
import com.paystream.reporting.projection.PaymentRow;
import com.paystream.reporting.projection.ProjectionStore;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.passport.TestPassports;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole service against Kafka and MySQL, the consumer running as in production. MySQL comes
 * from the subclass: {@link AbstractReportingIT} (the usual container) or a fault test (through
 * Toxiproxy). Tests play payment-service and ledger-service: they publish events on the real
 * topics, keyed by payment, and read the archive and the read models. Every test starts from empty
 * tables. HTTP runs on a random port with gateway passports from {@link TestPassports}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({KafkaContainerConfig.class, AbstractReportingKafkaIT.SourceTopics.class})
@ActiveProfiles("it")
public abstract class AbstractReportingKafkaIT {

    protected static final EventCodec CODEC = new EventCodec();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired protected KafkaContainer kafka;
    @Autowired protected JdbcTemplate jdbc;
    @LocalServerPort protected int port;

    @DynamicPropertySource
    static void passportKey(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
    }

    private static KafkaProducer<String, byte[]> producer;

    /** In production their owners provision them; here the tests are the producers. */
    @TestConfiguration(proxyBeanMethods = false)
    static class SourceTopics {
        @Bean
        KafkaAdmin.NewTopics sourceTopics() {
            return new KafkaAdmin.NewTopics(
                    ReportingTopics.SOURCES.stream()
                            .map(s -> new NewTopic(s.name(), s.partitions(), (short) 1))
                            .toArray(NewTopic[]::new));
        }
    }

    @BeforeEach
    void emptyTables() {
        for (String table : List.of("event_log", "payment_read_model", "merchant_stats_15m")) {
            jdbc.update("DELETE FROM " + table);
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
        publish(List.of(events));
    }

    protected void publish(List<EventEnvelope> events) {
        for (EventEnvelope e : events) {
            publishRaw(e.type().topic(), e.aggregateId(), CODEC.encode(e));
        }
    }

    protected void publishRaw(TopicSpec topic, String key, byte[] value) {
        try {
            producer().send(new ProducerRecord<>(topic.name(), key, value)).get();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    protected PaymentRow row(String payment) {
        List<PaymentRow> rows =
                jdbc.query(
                        "SELECT * FROM payment_read_model WHERE payment_id = ?",
                        (rs, n) -> ProjectionStore.row(rs),
                        bytes(PublicIds.decode(IdPrefix.PAYMENT, payment)));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    protected int archived(String payment) {
        return count(
                "SELECT COUNT(*) FROM event_log WHERE aggregate_id = ?",
                bytes(PublicIds.decode(IdPrefix.PAYMENT, payment)));
    }

    protected int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    protected long sum(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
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

    /** Reads every partition of {@code topic} from the beginning until one record matches. */
    protected ConsumerRecord<String, byte[]> awaitRecord(
            String topic, int partitions, Predicate<ConsumerRecord<String, byte[]>> match) {
        Map<String, Object> config =
                Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        kafka.getBootstrapServers(),
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                        false);
        try (KafkaConsumer<String, byte[]> consumer =
                new KafkaConsumer<>(
                        config, new StringDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> all =
                    IntStream.range(0, partitions)
                            .mapToObj(p -> new TopicPartition(topic, p))
                            .toList();
            consumer.assign(all);
            consumer.seekToBeginning(all);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
            while (found.isEmpty() && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200))
                        .forEach(r -> {
                            if (match.test(r)) {
                                found.add(r);
                            }
                        });
            }
            if (found.isEmpty()) {
                throw new AssertionError("nothing matching on " + topic + " within 30 s");
            }
            return found.getFirst();
        }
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

    /** GET with a passport (or none); the body parsed when there is one. */
    protected Response get(String path, String passport) {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (passport != null) {
            b.header("Authorization", "Bearer " + passport);
        }
        try {
            HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(
                    r.statusCode(), r.body().isBlank() ? null : JSON.readTree(r.body()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public record Response(int status, JsonNode body) {
        public String code() {
            return body == null ? null : body.path("code").asString(null);
        }
    }
}
