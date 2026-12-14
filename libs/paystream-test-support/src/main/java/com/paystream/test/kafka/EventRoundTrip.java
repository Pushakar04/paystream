package com.paystream.test.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.ContractFiles;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventHeaders;
import com.paystream.events.EventType;
import com.paystream.events.TopicSpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The broker half of the Phase 5 round-trip exit criterion, shared by every producing service.
 *
 * <p>Each check runs through the <b>service's own</b> Spring Kafka beans, built from its {@code
 * application.yml}, against a real broker (Testcontainers). That proves the configuration, not just
 * the codec. Composition rather than a base class: each service's IT already extends its own base
 * (MySQL, Redis, passports).
 */
public final class EventRoundTrip {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final KafkaTemplate<String, byte[]> template;
    private final ConsumerFactory<String, byte[]> consumers;
    private final KafkaAdmin admin;
    private final EventCodec codec = new EventCodec();

    public EventRoundTrip(
            KafkaTemplate<String, byte[]> template,
            ConsumerFactory<String, byte[]> consumers,
            KafkaAdmin admin) {
        this.template = template;
        this.consumers = consumers;
        this.admin = admin;
    }

    /**
     * The topic exists with the partitions, cleanup policy and retention of its {@link TopicSpec}.
     */
    public void assertProvisioned(TopicSpec spec) throws Exception {
        try (AdminClient client = AdminClient.create(admin.getConfigurationProperties())) {
            TopicDescription description =
                    client.describeTopics(List.of(spec.name()))
                            .allTopicNames()
                            .get(30, TimeUnit.SECONDS)
                            .get(spec.name());
            ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, spec.name());
            Config config =
                    client.describeConfigs(List.of(resource))
                            .all()
                            .get(30, TimeUnit.SECONDS)
                            .get(resource);

            assertThat(description.partitions()).hasSize(spec.partitions());
            assertThat(config.get("cleanup.policy").value())
                    .isEqualTo(spec.cleanupPolicy().configValue());
            assertThat(config.get("retention.ms").value()).isEqualTo(spec.retentionMs());
        }
    }

    /** The producer and consumer settings of design §5.1 / §5.2. */
    public static void assertContractedSettings(
            ProducerFactory<?, ?> producers, ConsumerFactory<?, ?> consumers) {
        Map<String, Object> p = producers.getConfigurationProperties();
        assertThat(String.valueOf(p.get(ProducerConfig.ACKS_CONFIG))).isEqualTo("all");
        assertThat(String.valueOf(p.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)))
                .isEqualTo("true");
        assertThat(String.valueOf(p.get(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION)))
                .isEqualTo("5");
        assertThat(String.valueOf(p.get(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG)))
                .contains("ByteArraySerializer");
        Map<String, Object> c = consumers.getConfigurationProperties();
        assertThat(String.valueOf(c.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG)))
                .isEqualTo("false");
        assertThat(String.valueOf(c.get(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG)))
                .isEqualTo("earliest");
        assertThat(String.valueOf(c.get(ConsumerConfig.ISOLATION_LEVEL_CONFIG)))
                .isEqualTo("read_committed");
        assertThat(String.valueOf(c.get(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG)))
                .contains("ByteArrayDeserializer");
    }

    /**
     * Every released golden sample of this topic: encoded as a producer would, sent with its key
     * and headers, read back with the service's consumer settings, decoded, and compared.
     */
    public void assertReleasedSamplesSurvive(TopicSpec spec) throws Exception {
        List<EventEnvelope> sent = new ArrayList<>();
        for (ContractFiles.Sample sample : ContractFiles.samples()) {
            var type = EventType.find(sample.eventType(), sample.version()).orElseThrow();
            if (type.topic() != spec) {
                continue;
            }
            EventEnvelope envelope = decode(sample.bytes());
            assertThat(JSON.readTree(codec.encode(envelope)))
                    .isEqualTo(JSON.readTree(sample.bytes()));
            sent.add(envelope);
        }
        assertThat(sent).as("samples for " + spec.name()).isNotEmpty();

        Map<String, ConsumerRecord<String, byte[]>> received = sendAndReceive(spec, sent);

        for (EventEnvelope envelope : sent) {
            ConsumerRecord<String, byte[]> record = received.get(envelope.eventId());
            assertThat(record.key()).isEqualTo(spec.keyFor(envelope));
            assertThat(decode(record.value())).isEqualTo(envelope);
            assertThat(headers(record)).containsAllEntriesOf(EventHeaders.of(envelope));
        }
    }

    /**
     * Events of one key, sent back to back without waiting, arrive on one partition in the order
     * they were sent. This is what {@code enable.idempotence} with {@code
     * max.in.flight.requests.per.connection <= 5} promises, even with retries.
     */
    public void assertOrderedPerKey(TopicSpec spec, List<EventEnvelope> sameKey) throws Exception {
        assertThat(sameKey.stream().map(spec::keyFor).distinct()).hasSize(1);

        Map<String, ConsumerRecord<String, byte[]>> received = sendAndReceive(spec, sameKey);

        List<ConsumerRecord<String, byte[]>> inArrivalOrder =
                received.values().stream()
                        .sorted(
                                java.util.Comparator.comparingInt(
                                                ConsumerRecord<String, byte[]>::partition)
                                        .thenComparingLong(ConsumerRecord::offset))
                        .toList();
        assertThat(inArrivalOrder.stream().map(ConsumerRecord::partition).distinct()).hasSize(1);
        assertThat(inArrivalOrder.stream().map(r -> decode(r.value()).eventId()).toList())
                .containsExactlyElementsOf(sameKey.stream().map(EventEnvelope::eventId).toList());
    }

    private Map<String, ConsumerRecord<String, byte[]>> sendAndReceive(
            TopicSpec spec, List<EventEnvelope> events) throws Exception {
        for (EventEnvelope e : events) {
            ProducerRecord<String, byte[]> record =
                    new ProducerRecord<>(spec.name(), spec.keyFor(e), codec.encode(e));
            EventHeaders.of(e)
                    .forEach((k, v) -> record.headers().add(k, v.getBytes(StandardCharsets.UTF_8)));
            template.send(
                    record); // asynchronous on purpose: the ordering test needs in-flight batches
        }
        template.flush();

        Set<String> expected =
                events.stream().map(EventEnvelope::eventId).collect(Collectors.toSet());
        Map<String, ConsumerRecord<String, byte[]>> received = new LinkedHashMap<>();
        String group = "round-trip-" + UUID.randomUUID();
        try (Consumer<String, byte[]> consumer = consumers.createConsumer(group, null)) {
            consumer.subscribe(List.of(spec.name()));
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (!received.keySet().containsAll(expected) && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(500))) {
                    String id = decode(r.value()).eventId();
                    if (expected.contains(id)) {
                        received.putIfAbsent(id, r);
                    }
                }
            }
        }
        assertThat(received.keySet()).containsExactlyInAnyOrderElementsOf(expected);
        return received;
    }

    private EventEnvelope decode(byte[] bytes) {
        DecodeResult result = codec.decode(bytes);
        assertThat(result).isInstanceOf(DecodeResult.Decoded.class);
        return ((DecodeResult.Decoded) result).envelope();
    }

    private static Map<String, String> headers(ConsumerRecord<String, byte[]> record) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Header h : record.headers()) {
            out.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
        }
        return out;
    }
}
