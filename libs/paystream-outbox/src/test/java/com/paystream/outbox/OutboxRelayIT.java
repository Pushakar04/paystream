package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.events.EventHeaders;
import com.paystream.events.Topics;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.errors.TopicExistsException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The relay against a real broker: order, at-least-once, Kafka down (design §2.4, §6.3). */
class OutboxRelayIT extends AbstractOutboxIT {

    @BeforeEach
    void createTopic() throws Exception {
        try (Admin admin =
                Admin.create(
                        Map.of(
                                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                                kafka.getBootstrapServers()))) {
            admin.createTopics(
                            List.of(
                                    new NewTopic(
                                            PAYMENT_TOPIC,
                                            Topics.PAYMENT_EVENTS.partitions(),
                                            (short) 1)))
                    .all()
                    .get();
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw e;
            }
        }
    }

    private static Set<String> ids(List<EventEnvelope> events) {
        return events.stream().map(EventEnvelope::eventId).collect(Collectors.toSet());
    }

    @Test
    void everyAggregatesEventsArriveInVersionOrder() {
        // 50 payments × 20 versions, written interleaved in 20 transactions of 50 events.
        List<String> payments =
                IntStream.range(0, 50)
                        .mapToObj(i -> TestEvents.paymentCreated("pay_x", 1).aggregateId())
                        .toList();
        List<EventEnvelope> all = new ArrayList<>();
        for (int version = 1; version <= 20; version++) {
            List<EventEnvelope> tx = new ArrayList<>();
            for (String p : payments) {
                tx.add(TestEvents.paymentCreated(p, version));
            }
            Collections.shuffle(tx); // order inside a transaction doesn't matter across aggregates
            write(tx);
            all.addAll(tx);
        }
        OutboxRelay relay = leaderRelay("relay-1", repository, sender(Map.of()));

        drain(relay);
        List<ConsumerRecord<String, byte[]>> records =
                consume(PAYMENT_TOPIC, ids(all), r -> r.size() >= all.size());

        assertThat(records).hasSize(1000);
        assertThat(pending()).isZero();
        Map<String, List<Long>> versionsByKey = new LinkedHashMap<>();
        for (ConsumerRecord<String, byte[]> r : records) {
            EventEnvelope e = envelope(r);
            assertThat(r.key()).isEqualTo(e.aggregateId());
            versionsByKey
                    .computeIfAbsent(r.key(), k -> new ArrayList<>())
                    .add(e.aggregateVersion());
        }
        List<Long> expected = IntStream.rangeClosed(1, 20).mapToObj(i -> (long) i).toList();
        assertThat(versionsByKey)
                .hasSize(50)
                .allSatisfy((key, versions) -> assertThat(versions).isEqualTo(expected));
    }

    @Test
    void theBrokerGetsTheStoredBytesAndTheContractHeaders() {
        EventEnvelope event = TestEvents.paymentCreated("pay_x", 3);
        write(List.of(event));

        drain(leaderRelay("relay-1", repository, sender(Map.of())));
        ConsumerRecord<String, byte[]> record =
                consume(PAYMENT_TOPIC, ids(List.of(event)), r -> !r.isEmpty()).get(0);

        assertThat(record.value()).isEqualTo(codec.encode(event));
        Map<String, String> headers = new HashMap<>();
        record.headers()
                .forEach(h -> headers.put(h.key(), new String(h.value(), StandardCharsets.UTF_8)));
        assertThat(headers).isEqualTo(EventHeaders.of(event));
    }

    @Test
    void aCrashAfterSendingButBeforeMarkingRepublishesAndLosesNothing() {
        List<EventEnvelope> events =
                IntStream.range(0, 10)
                        .mapToObj(i -> TestEvents.paymentCreated("pay_x", 1))
                        .toList();
        write(events);
        // The "process" dies between Kafka's ack and the UPDATE: here, the mark throws once.
        OutboxRepository dyingOnce =
                new OutboxRepository(dataSource) {
                    boolean died;

                    @Override
                    public OptionalInt markPublished(List<Long> ids, Fence fence) {
                        if (!died && !ids.isEmpty()) {
                            died = true;
                            throw new IllegalStateException("kill -9");
                        }
                        return super.markPublished(ids, fence);
                    }
                };
        OutboxRelay crashing = leaderRelay("relay-1", dyingOnce, sender(Map.of()));
        try {
            crashing.publishOnce();
        } catch (IllegalStateException expected) {
            // the crash
        }
        assertThat(pending()).isEqualTo(10);

        drain(crashing); // the restarted relay

        List<ConsumerRecord<String, byte[]>> records =
                consume(PAYMENT_TOPIC, ids(events), r -> r.size() >= 20);
        Map<String, Long> copies =
                records.stream()
                        .collect(
                                Collectors.groupingBy(
                                        r -> envelope(r).eventId(), Collectors.counting()));
        assertThat(copies)
                .hasSize(10)
                .allSatisfy((id, n) ->
                        assertThat(n).isEqualTo(2L)); // at least once: duplicates, no loss
        assertThat(pending()).isZero();
    }

    @Test
    void whileKafkaIsDownRowsWaitAndThenDrainInOrder() {
        String payment = TestEvents.paymentCreated("pay_x", 1).aggregateId();
        List<EventEnvelope> events =
                IntStream.rangeClosed(1, 20)
                        .mapToObj(v -> TestEvents.paymentCreated(payment, v))
                        .toList();
        // short timeouts so the test doesn't wait 30 s for Kafka to give up
        KafkaOutboxSender sender =
                sender(
                        Map.of(
                                "max.block.ms",
                                "2000",
                                "request.timeout.ms",
                                "1000",
                                "delivery.timeout.ms",
                                "2500"));
        OutboxRelay relay = leaderRelay("relay-1", repository, sender);
        String id = kafka.getContainerId();

        kafka.getDockerClient().pauseContainerCmd(id).exec();
        try {
            write(events); // the business transaction doesn't care that Kafka is down
            OutboxRelay.BatchResult result = relay.publishOnce();

            assertThat(result.outcome()).isEqualTo(OutboxRelay.Outcome.FAILED);
            assertThat(result.published()).isZero();
            assertThat(pending()).isEqualTo(20);
            Map<String, Object> first =
                    jdbc.queryForMap(
                            "SELECT publish_attempts, last_error FROM outbox_events ORDER BY id"
                                    + " LIMIT 1");
            assertThat(((Number) first.get("publish_attempts")).intValue()).isEqualTo(1);
            assertThat((String) first.get("last_error")).isNotBlank();
        } finally {
            kafka.getDockerClient().unpauseContainerCmd(id).exec();
        }

        drain(relay);

        List<ConsumerRecord<String, byte[]>> records =
                consume(PAYMENT_TOPIC, ids(events), r -> distinct(r) >= 20);
        // A request the paused broker received may still be applied after resume: duplicates are
        // allowed, but the FIRST time each version appears must be in order.
        List<Long> firstSeen =
                records.stream().map(r -> envelope(r).aggregateVersion()).distinct().toList();
        assertThat(firstSeen)
                .isEqualTo(IntStream.rangeClosed(1, 20).mapToObj(i -> (long) i).toList());
        assertThat(pending()).isZero();
    }

    private long distinct(List<ConsumerRecord<String, byte[]>> records) {
        return records.stream().map(r -> envelope(r).eventId()).distinct().count();
    }
}
