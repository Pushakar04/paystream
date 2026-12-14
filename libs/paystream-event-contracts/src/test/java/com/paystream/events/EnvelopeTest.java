package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.merchant.MerchantStatus;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class EnvelopeTest {

    private final EventEnvelope valid = Fixtures.envelope(EventType.PAYMENT_CANCELLED_V1);

    @Test
    void builderDerivesTypeVersionAndAggregateFromThePayload() {
        assertThat(valid.eventType()).isEqualTo("payment.cancelled");
        assertThat(valid.eventVersion()).isEqualTo(1);
        assertThat(valid.aggregateType()).isEqualTo("payment");
        assertThat(valid.aggregateId()).isEqualTo(Fixtures.PAYMENT);
        assertThat(valid.eventId()).startsWith("evt_");
    }

    @Test
    void timestampsAreTruncatedToMilliseconds() {
        assertThat(valid.occurredAt()).isEqualTo(Instant.parse("2026-12-14T10:15:30.123Z"));
    }

    @Test
    void rejectsAnEventIdThatIsNotAnEvtId() {
        String paymentId = PublicIds.newId(IdPrefix.PAYMENT);
        assertThatThrownBy(() -> copy(paymentId, valid.eventType(), valid.aggregateId(), 1, false))
                .hasMessageContaining("event_id");
    }

    @Test
    void rejectsLowerCaseIds() {
        String lower =
                PublicIds.newId(IdPrefix.EVENT)
                        .toLowerCase(java.util.Locale.ROOT)
                        .replace("evt_", "evt_");
        assertThatThrownBy(() -> copy(lower, valid.eventType(), valid.aggregateId(), 1, false))
                .hasMessageContaining("upper case");
    }

    @Test
    void rejectsATypeThatDisagreesWithThePayload() {
        assertThatThrownBy(() ->
                        copy(valid.eventId(), "payment.created", valid.aggregateId(), 1, false))
                .hasMessageContaining("do not match data");
    }

    @Test
    void rejectsAnAggregateIdThatDisagreesWithThePayload() {
        String other = PublicIds.newId(IdPrefix.PAYMENT);
        assertThatThrownBy(() -> copy(valid.eventId(), valid.eventType(), other, 1, false))
                .hasMessageContaining("aggregate_id does not match");
    }

    @Test
    void rejectsANegativeAggregateVersion() {
        assertThatThrownBy(() ->
                        copy(valid.eventId(), valid.eventType(), valid.aggregateId(), -1, false))
                .hasMessageContaining("aggregate_version");
    }

    @Test
    void paymentEventsNeedLivemodeAndMerchantEventsMustNotHaveIt() {
        assertThatThrownBy(() ->
                        copy(valid.eventId(), valid.eventType(), valid.aggregateId(), 1, null))
                .hasMessageContaining("livemode is required");

        var merchant =
                new MerchantRegisteredV1(Fixtures.MERCHANT, MerchantStatus.ACTIVE, Fixtures.NOW);
        assertThatThrownBy(() ->
                        EventEnvelope.builder(merchant)
                                .aggregateVersion(0)
                                .merchantId(Fixtures.MERCHANT)
                                .livemode(false)
                                .occurredAt(Fixtures.NOW)
                                .producer("merchant-service")
                                .build())
                .hasMessageContaining("livemode must be null");
    }

    @Test
    void merchantEventsMustBeAboutTheirOwnMerchant() {
        var merchant =
                new MerchantRegisteredV1(Fixtures.MERCHANT, MerchantStatus.ACTIVE, Fixtures.NOW);
        assertThatThrownBy(() ->
                        EventEnvelope.builder(merchant)
                                .aggregateVersion(0)
                                .merchantId(PublicIds.newId(IdPrefix.MERCHANT))
                                .occurredAt(Fixtures.NOW)
                                .producer("merchant-service")
                                .build())
                .hasMessageContaining("merchant_id must equal aggregate_id");
    }

    @Test
    void rejectsBadProducerCorrelationAndCausationIds() {
        assertThatThrownBy(() -> builder().producer("Payment Service").build())
                .hasMessageContaining("producer");
        assertThatThrownBy(() -> builder().correlationId("has spaces").build())
                .hasMessageContaining("correlation_id");
        assertThatThrownBy(() -> builder().causationId(PublicIds.newId(IdPrefix.PAYMENT)).build())
                .hasMessageContaining("causation_id");
    }

    @Test
    void correlationAndCausationMayBeNull() {
        EventEnvelope e = builder().correlationId(null).causationId(null).build();
        assertThat(e.correlationId()).isNull();
        assertThat(e.causationId()).isNull();
    }

    @Test
    void theAggregateVersionMustBeSetExplicitly() {
        assertThatThrownBy(() ->
                        EventEnvelope.builder(Fixtures.payload(EventType.PAYMENT_EXPIRED_V1))
                                .merchantId(Fixtures.MERCHANT)
                                .livemode(true)
                                .occurredAt(Fixtures.NOW)
                                .producer("payment-service")
                                .build())
                .hasMessageContaining("aggregate_version");
    }

    private static EventEnvelope.Builder builder() {
        return EventEnvelope.builder(Fixtures.payload(EventType.PAYMENT_CANCELLED_V1))
                .aggregateVersion(1)
                .merchantId(Fixtures.MERCHANT)
                .livemode(true)
                .occurredAt(Fixtures.NOW)
                .producer("payment-service");
    }

    private EventEnvelope copy(
            String eventId, String eventType, String aggregateId, long version, Boolean livemode) {
        return new EventEnvelope(
                eventId,
                eventType,
                1,
                "payment",
                aggregateId,
                version,
                valid.merchantId(),
                livemode,
                valid.occurredAt(),
                valid.producer(),
                valid.correlationId(),
                null,
                valid.data());
    }
}
