package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class OutboxWriterIT extends AbstractOutboxIT {

    @Test
    void aCommittedEventIsStoredAsTheExactCodecBytes() {
        EventEnvelope event = TestEvents.paymentCreated("pay_x", 1);

        write(List.of(event));

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM outbox_events");
        assertThat((byte[]) row.get("payload")).isEqualTo(codec.encode(event)); // §2.2
        assertThat((byte[]) row.get("event_id"))
                .isEqualTo(
                        OutboxRepository.bytes(PublicIds.decode(IdPrefix.EVENT, event.eventId())));
        assertThat((byte[]) row.get("aggregate_id"))
                .isEqualTo(
                        OutboxRepository.bytes(
                                PublicIds.decode(IdPrefix.PAYMENT, event.aggregateId())));
        assertThat(row)
                .containsEntry("event_type", "payment.created")
                .containsEntry("aggregate_type", "payment")
                .containsEntry("topic", PAYMENT_TOPIC)
                .containsEntry(
                        "partition_key", event.aggregateId()) // payments are keyed by payment id
                .containsEntry("published_at", null)
                .containsEntry("last_error", null);
        assertThat(((Number) row.get("event_version")).intValue()).isEqualTo(1);
        assertThat(((Number) row.get("aggregate_version")).longValue()).isEqualTo(1);
        assertThat(((Number) row.get("publish_attempts")).intValue()).isZero();
        assertThat(row.get("created_at")).isNotNull();
    }

    @Test
    void merchantTopicEventsAreKeyedByMerchant() {
        EventEnvelope event = TestEvents.apiKeyRevoked();

        write(List.of(event));

        assertThat(jdbc.queryForMap("SELECT topic, partition_key FROM outbox_events"))
                .containsEntry("topic", "paystream.merchant.events.v1")
                .containsEntry("partition_key", TestEvents.MERCHANT);
    }

    @Test
    void aRolledBackTransactionLeavesNoEvent() {
        assertThatThrownBy(() ->
                        new TransactionTemplate(transactionManager)
                                .executeWithoutResult(status -> {
                                    writer.append(TestEvents.paymentCreated("pay_x", 1));
                                    throw new IllegalStateException("business rule failed");
                                }))
                .hasMessage("business rule failed");

        assertThat(pending()).isZero();
    }

    @Test
    void outsideATransactionNothingIsWritten() {
        assertThatThrownBy(() -> writer.append(TestEvents.paymentCreated("pay_x", 1)))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(pending()).isZero();
    }

    @Test
    void theSameEventCannotBeWrittenTwice() {
        EventEnvelope event = TestEvents.paymentCreated("pay_x", 1);
        write(List.of(event));

        assertThatThrownBy(() -> write(List.of(event))).isInstanceOf(DuplicateKeyException.class);
        assertThat(pending()).isEqualTo(1);
    }
}
