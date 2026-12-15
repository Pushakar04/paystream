package com.paystream.outbox;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentStatus;
import java.time.Instant;

/** Valid envelopes for tests. {@code paymentId} "pay_x" means "a fresh id". */
final class TestEvents {

    static final Instant NOW = Instant.parse("2026-12-15T10:15:30.123Z");
    static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);

    private TestEvents() {}

    static EventEnvelope paymentCreated(String paymentId, long version) {
        String id = "pay_x".equals(paymentId) ? PublicIds.newId(IdPrefix.PAYMENT) : paymentId;
        return EventEnvelope.builder(
                        new PaymentCreatedV1(
                                id,
                                PaymentStatus.CREATED,
                                125_000,
                                "INR",
                                CaptureMethod.AUTOMATIC,
                                PaymentMethodType.CARD,
                                NOW.plusSeconds(86_400),
                                NOW))
                .aggregateVersion(version)
                .merchantId(MERCHANT)
                .livemode(false)
                .occurredAt(NOW)
                .producer("payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .build();
    }

    static EventEnvelope apiKeyRevoked() {
        return EventEnvelope.builder(
                        new ApiKeyRevokedV1(PublicIds.newId(IdPrefix.API_KEY), "7QX2M9KD4HZT", NOW))
                .aggregateVersion(2)
                .merchantId(MERCHANT)
                .livemode(true)
                .occurredAt(NOW)
                .producer("merchant-service")
                .build();
    }
}
