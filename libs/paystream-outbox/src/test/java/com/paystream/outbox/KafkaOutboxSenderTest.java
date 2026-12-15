package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventCodec;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;

class KafkaOutboxSenderTest {

    @Test
    void theLargestLegalEventFitsInOneRequest() {
        // Design §2.2: otherwise a 1 MiB event passes the codec and is then unpublishable forever.
        int headerAllowance = 64 * 1024;
        assertThat(KafkaOutboxSender.MAX_REQUEST_SIZE)
                .isGreaterThan(EventCodec.MAX_EVENT_BYTES + headerAllowance);
    }

    @Test
    void theDeliveryGuaranteeCannotBeWeakenedByConfig() {
        Map<String, Object> config =
                KafkaOutboxSender.settings(
                        Map.of(ProducerConfig.CLIENT_ID_CONFIG, "payment-service"),
                        Map.of("acks", "1", "enable.idempotence", "false", "max.block.ms", "1000"));

        assertThat(config)
                .containsEntry(ProducerConfig.ACKS_CONFIG, "all")
                .containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true")
                .containsEntry(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class)
                .containsEntry(
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class)
                .containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, "1000") // timeouts may be tuned
                .containsEntry(ProducerConfig.CLIENT_ID_CONFIG, "payment-service-outbox");
    }

    @Test
    void relayTimeoutsAreTighterThanKafkaDefaultsAndConsistent() {
        Map<String, Object> config = KafkaOutboxSender.settings(Map.of(), Map.of());
        long maxBlock = Long.parseLong((String) config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG));
        long request =
                Long.parseLong((String) config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG));
        long delivery =
                Long.parseLong((String) config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG));

        assertThat(maxBlock).isLessThan(60_000); // Kafka default would freeze the relay for 60 s
        assertThat(delivery).isLessThan(120_000).isGreaterThanOrEqualTo(request + 5); // + linger.ms
    }

    @Test
    void theRelayWaitsLongerThanKafkaSoKafkaReportsTheReason() {
        var base =
                new DefaultKafkaProducerFactory<String, byte[]>(
                        Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1"));
        try (KafkaOutboxSender sender =
                KafkaOutboxSender.create(base, Map.of("delivery.timeout.ms", "20000"))) {
            assertThat(sender.sendTimeout().toMillis()).isEqualTo(25_000);
            assertThat(sender.configuration())
                    .containsEntry(
                            ProducerConfig.MAX_REQUEST_SIZE_CONFIG,
                            Integer.toString(KafkaOutboxSender.MAX_REQUEST_SIZE))
                    .containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1");
        }
    }
}
