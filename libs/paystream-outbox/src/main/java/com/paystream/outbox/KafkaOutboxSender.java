package com.paystream.outbox;

import com.paystream.events.EventHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;

/**
 * Sends outbox rows with a producer of its own, derived from the service's Spring Boot producer
 * configuration (Phase 5) plus relay-specific settings (design §2.4, §5.1).
 */
public class KafkaOutboxSender implements OutboxSender, AutoCloseable {

    /** {@code EventCodec.MAX_EVENT_BYTES} (1 MiB) + headers must fit: design §2.2. */
    static final int MAX_REQUEST_SIZE = 2 * 1024 * 1024;

    /** Defaults the service may override through {@code paystream.outbox.producer.*}. */
    static final Map<String, Object> DEFAULTS =
            Map.of(
                    // Kafka down: fail fast instead of freezing the relay thread for 60 s per try.
                    ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000",
                    ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "10000",
                    // must be >= linger.ms + request.timeout.ms (Kafka checks this)
                    ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "30000",
                    ProducerConfig.MAX_REQUEST_SIZE_CONFIG, Integer.toString(MAX_REQUEST_SIZE));

    /** The delivery guarantee itself: applied last, nobody can weaken it. */
    static final Map<String, Object> FORCED =
            Map.of(
                    ProducerConfig.ACKS_CONFIG, "all",
                    ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true",
                    ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, "5",
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);

    private final ProducerFactory<String, byte[]> factory;
    private final KafkaTemplate<String, byte[]> template;
    private final Duration sendTimeout;

    private KafkaOutboxSender(ProducerFactory<String, byte[]> factory, Duration sendTimeout) {
        this.factory = factory;
        this.template = new KafkaTemplate<>(factory);
        this.sendTimeout = sendTimeout;
    }

    /**
     * @param base the service's producer factory (Spring Boot's), used as a template only
     * @param overrides {@code paystream.outbox.producer.*}
     */
    @SuppressWarnings("unchecked")
    public static KafkaOutboxSender create(
            ProducerFactory<?, ?> base, Map<String, String> overrides) {
        Map<String, Object> config = settings(base.getConfigurationProperties(), overrides);
        ProducerFactory<String, byte[]> copy =
                ((ProducerFactory<String, byte[]>) base).copyWithConfigurationOverride(config);
        long deliveryTimeout =
                Long.parseLong(config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG).toString());
        // The relay waits a little longer than the producer itself, so a failure is reported by
        // Kafka (with a reason) rather than by our timeout.
        return new KafkaOutboxSender(copy, Duration.ofMillis(deliveryTimeout).plusSeconds(5));
    }

    static Map<String, Object> settings(Map<String, Object> base, Map<String, String> overrides) {
        Map<String, Object> config = new HashMap<>(DEFAULTS);
        config.putAll(overrides);
        config.putAll(FORCED);
        Object clientId = base.get(ProducerConfig.CLIENT_ID_CONFIG);
        config.put(
                ProducerConfig.CLIENT_ID_CONFIG,
                (clientId == null ? "paystream" : clientId.toString()) + "-outbox");
        return config;
    }

    @Override
    public CompletableFuture<?> send(OutboxRow row) {
        List<Header> headers =
                List.of(
                        header(EventHeaders.EVENT_TYPE, row.eventType()),
                        header(EventHeaders.EVENT_VERSION, Integer.toString(row.eventVersion())),
                        header(EventHeaders.CONTENT_TYPE, EventHeaders.JSON));
        return template.send(
                new ProducerRecord<>(
                        row.topic(), null, row.partitionKey(), row.payload(), headers));
    }

    /** How long the relay waits for a batch's acknowledgements. */
    public Duration sendTimeout() {
        return sendTimeout;
    }

    Map<String, Object> configuration() {
        return factory.getConfigurationProperties();
    }

    @Override
    public void close() {
        factory.reset(); // closes the producer, flushing what is queued
    }

    private static Header header(String name, String value) {
        return new RecordHeader(name, value.getBytes(StandardCharsets.UTF_8));
    }
}
