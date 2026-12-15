package com.paystream.outbox;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.containers.MySqlContainerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

/**
 * MySQL + Kafka, the library's beans, and the relay switched off: each test builds the relays it
 * needs by hand, so nothing runs in the background behind its back.
 */
@SpringBootTest(
        classes = OutboxTestApplication.class,
        properties = "paystream.outbox.enabled=false")
@Import({MySqlContainerConfig.class, KafkaContainerConfig.class})
abstract class AbstractOutboxIT {

    static final String PAYMENT_TOPIC = "paystream.payment.events.v1";

    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired OutboxWriter writer;
    @Autowired OutboxRepository repository;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ProducerFactory<?, ?> producerFactory;
    @Autowired KafkaContainer kafka;

    final EventCodec codec = new EventCodec();
    final List<AutoCloseable> toClose = new ArrayList<>();

    @BeforeEach
    void cleanOutbox() {
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update(
                "UPDATE outbox_relay_lease SET owner = NULL, token = 0,"
                        + " expires_at = '1970-01-01 00:00:01'");
    }

    @org.junit.jupiter.api.AfterEach
    void closeResources() throws Exception {
        for (AutoCloseable c : toClose.reversed()) { // last opened, first closed
            c.close();
        }
        toClose.clear();
    }

    /** Appends the events in ONE business transaction. */
    void write(List<EventEnvelope> events) {
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> events.forEach(writer::append));
    }

    int pending() {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL", Integer.class);
    }

    KafkaOutboxSender sender(Map<String, String> producerOverrides) {
        KafkaOutboxSender sender = KafkaOutboxSender.create(producerFactory, producerOverrides);
        toClose.add(sender);
        return sender;
    }

    /** A relay with its own lease keeper, already leader. */
    OutboxRelay leaderRelay(String owner, OutboxRepository repo, KafkaOutboxSender sender) {
        OutboxProperties props = OutboxProperties.defaults(owner);
        LeaseKeeper keeper = new LeaseKeeper(new RelayLease(dataSource), owner, props.leaseTtl());
        keeper.tick();
        if (!keeper.isLeader()) {
            throw new IllegalStateException(owner + " did not get the lease");
        }
        return new OutboxRelay(
                repo,
                sender,
                keeper,
                new OutboxMetrics(new SimpleMeterRegistry(), keeper),
                props,
                sender.sendTimeout());
    }

    /** Runs rounds until the outbox is empty. */
    static void drain(OutboxRelay relay) {
        for (int i = 0; i < 1000; i++) {
            if (relay.publishOnce().outcome() == OutboxRelay.Outcome.IDLE) {
                return;
            }
        }
        throw new AssertionError("outbox did not drain");
    }

    /**
     * Reads {@code topic} from the beginning with a fresh group until {@code done} holds for the
     * records whose event_id is in {@code eventIds} (other tests' events are ignored).
     */
    List<ConsumerRecord<String, byte[]>> consume(
            String topic,
            Set<String> eventIds,
            Predicate<List<ConsumerRecord<String, byte[]>>> done) {
        Map<String, Object> config =
                Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        kafka.getBootstrapServers(),
                        ConsumerConfig.GROUP_ID_CONFIG,
                        "it-" + UUID.randomUUID(),
                        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                        "earliest",
                        ConsumerConfig.ISOLATION_LEVEL_CONFIG,
                        "read_committed");
        List<ConsumerRecord<String, byte[]>> mine = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer =
                new KafkaConsumer<>(
                        config, new StringDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!done.test(mine) && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                    if (eventIds.contains(eventId(r))) {
                        mine.add(r);
                    }
                }
            }
        }
        return mine;
    }

    EventEnvelope envelope(ConsumerRecord<String, byte[]> record) {
        DecodeResult result = codec.decode(record.value());
        if (result instanceof DecodeResult.Decoded(EventEnvelope envelope)) {
            return envelope;
        }
        throw new AssertionError("not decodable: " + result);
    }

    private String eventId(ConsumerRecord<String, byte[]> record) {
        return codec.decode(record.value()) instanceof DecodeResult.Decoded(EventEnvelope e)
                ? e.eventId()
                : "";
    }
}
