package com.paystream.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.Topics;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.outbox.OutboxTable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.test.context.TestPropertySource;

/** The real service, its real relay and a real broker: an API call ends up on the topic. */
@Import(KafkaContainerConfig.class)
@TestPropertySource(
        properties = {
            "paystream.kafka.provision-topics=true",
            "paystream.outbox.enabled=true",
            "paystream.outbox.lease-attempt-interval=200ms",
            "paystream.outbox.lease-ttl=2s"
        })
class OutboxPublishingIT extends AbstractPaymentIT {

    @Autowired ConsumerFactory<String, byte[]> consumers;

    @Test
    void createAndCancelArriveOnThePaymentTopicInOrder() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        cancel(id, m.testKey(), Map.of("cancellation_reason", "duplicate"));

        List<EventEnvelope> received = new ArrayList<>();
        try (Consumer<String, byte[]> consumer =
                consumers.createConsumer(
                        "it-" + id,
                        null,
                        null,
                        propertiesOf(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"))) {
            consumer.subscribe(List.of(Topics.PAYMENT_EVENTS.name()));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (received.size() < 2 && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                    if (r.key().equals(id)) {
                        received.add(OutboxTable.decode(r.value()));
                    }
                }
            }
        }

        assertThat(received)
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.PAYMENT_CREATED_V1, EventType.PAYMENT_CANCELLED_V1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL",
                                Integer.class))
                .isZero();
    }

    private static java.util.Properties propertiesOf(String key, String value) {
        java.util.Properties p = new java.util.Properties();
        p.put(key, value);
        return p;
    }
}
