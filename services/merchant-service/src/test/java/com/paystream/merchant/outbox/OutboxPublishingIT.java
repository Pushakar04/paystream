package com.paystream.merchant.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.Topics;
import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.outbox.OutboxTable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.test.context.TestPropertySource;

/** Real service, real relay, real broker: a revocation reaches the merchant topic. */
@Import(KafkaContainerConfig.class)
@TestPropertySource(
        properties = {
            "paystream.kafka.provision-topics=true",
            "paystream.outbox.enabled=true",
            "paystream.outbox.lease-attempt-interval=200ms",
            "paystream.outbox.lease-ttl=2s"
        })
class OutboxPublishingIT extends AbstractIntegrationTest {

    @Autowired ConsumerFactory<String, byte[]> consumers;

    @Test
    void aRevocationReachesTheMerchantTopicKeyedByMerchant() {
        Tenant t = registerTenant();
        String keyId =
                post("/v1/api-keys", t.ownerPassport(), Map.of("name", "k", "mode", "test"))
                        .body()
                        .path("id")
                        .asString();
        assertThat(delete("/v1/api-keys/" + keyId, t.ownerPassport()).status()).isEqualTo(204);

        List<EventEnvelope> received = new ArrayList<>();
        Properties earliest = new Properties();
        earliest.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (Consumer<String, byte[]> consumer =
                consumers.createConsumer("it-" + keyId, null, null, earliest)) {
            consumer.subscribe(List.of(Topics.MERCHANT_EVENTS.name()));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (received.size() < 3 && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                    if (r.key().equals(t.merchantId())) {
                        received.add(OutboxTable.decode(r.value()));
                    }
                }
            }
        }

        // one merchant = one key = one partition: the three arrive in the order they happened
        assertThat(received)
                .extracting(EventEnvelope::type)
                .containsExactly(
                        EventType.MERCHANT_REGISTERED_V1,
                        EventType.API_KEY_CREATED_V1,
                        EventType.API_KEY_REVOKED_V1);
    }
}
