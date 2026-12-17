package com.paystream.authorization.support;

import com.paystream.authorization.acquirer.AcquirerResilience;
import com.paystream.authorization.infrastructure.CommandTopics;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.TopicSpec;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.containers.MySqlContainerConfig;
import com.paystream.test.faults.FaultProxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The whole service against MySQL, Kafka and the real simulator. Tests play payment-service: they
 * publish commands and read the replies.
 *
 * <p>Phase 11: the service reaches the simulator through {@link #ACQUIRER}, a Toxiproxy proxy that
 * passes everything through unless a fault test breaks it. One proxy for every IT, so there is one
 * Spring context and one consumer group; every test starts with the proxy healed and the breakers
 * closed.
 */
@SpringBootTest
@Import({
    MySqlContainerConfig.class,
    KafkaContainerConfig.class,
    AbstractAuthorizationIT.CommandsTopic.class
})
@ActiveProfiles("it")
public abstract class AbstractAuthorizationIT {

    protected static final SimulatorProcess SIMULATOR = SimulatorProcess.get();
    protected static final FaultProxy ACQUIRER =
            FaultProxy.toHostPort("acquirer", SIMULATOR.port());
    protected static final EventCodec CODEC = new EventCodec();
    protected static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);

    @Autowired protected KafkaContainer kafka;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected AcquirerResilience resilience;

    private final List<AutoCloseable> toClose = new ArrayList<>();
    private KafkaProducer<String, byte[]> producer;

    @DynamicPropertySource
    static void acquirer(DynamicPropertyRegistry registry) {
        registry.add("paystream.acquirer.base-url", ACQUIRER::httpUrl);
        registry.add("paystream.acquirer.api-key", SIMULATOR::apiKey);
    }

    /** In production payment-service provisions it (7c); here the test is the producer. */
    @TestConfiguration(proxyBeanMethods = false)
    static class CommandsTopic {
        @Bean
        NewTopic authorizationCommandsTopic() {
            TopicSpec s = CommandTopics.SOURCE;
            return new NewTopic(s.name(), s.partitions(), (short) 1);
        }
    }

    @BeforeEach
    void healthyBank() {
        ACQUIRER.heal();
        SIMULATOR.statusOutage(false);
        resilience.reset();
    }

    @AfterEach
    void closeClients() throws Exception {
        for (AutoCloseable c : toClose.reversed()) {
            c.close();
        }
        toClose.clear();
        producer = null;
    }

    /** A command envelope as payment-service would write it. */
    protected static EventEnvelope command(EventPayload data) {
        return EventEnvelope.builder(data)
                .aggregateVersion(2)
                .merchantId(MERCHANT)
                .livemode(false)
                .occurredAt(Instant.now())
                .producer("payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(null)
                .build();
    }

    protected void publish(EventEnvelope command) {
        publishRaw(command.aggregateId(), CODEC.encode(command));
    }

    protected void publishRaw(String key, byte[] value) {
        try {
            producer().send(new ProducerRecord<>(CommandTopics.SOURCE.name(), key, value)).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The reply whose causation_id is this command's event_id. */
    protected EventEnvelope replyTo(EventEnvelope command) {
        return awaitOne(CommandTopics.REPLIES, e -> command.eventId().equals(e.causationId()));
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

    /** Reads every partition from the beginning (no group: nothing to join) until one matches. */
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

    protected String attemptStatus(String acquirerRequestId) {
        return jdbc.queryForObject(
                "SELECT status FROM authorization_attempts WHERE acquirer_request_id = ?",
                String.class,
                acquirerRequestId);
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
            toClose.add(producer);
        }
        return producer;
    }
}
