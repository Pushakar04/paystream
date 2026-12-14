package com.paystream.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.merchant.MerchantStatus;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentStatus;
import java.time.Instant;

/**
 * One valid event per type, built the way a producer would build it (records + builder), not from
 * the sample files. Encoding these and validating against the schemas proves the Java side writes
 * what the contract says.
 */
final class Fixtures {

    static final Instant NOW = Instant.parse("2026-12-14T10:15:30.123456Z"); // micros on purpose
    static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);
    static final String PAYMENT = PublicIds.newId(IdPrefix.PAYMENT);
    static final String API_KEY = PublicIds.newId(IdPrefix.API_KEY);

    private Fixtures() {}

    static EventPayload payload(EventType type) {
        return switch (type) {
            case PAYMENT_CREATED_V1 ->
                    new PaymentCreatedV1(
                            PAYMENT,
                            PaymentStatus.CREATED,
                            125_000,
                            "INR",
                            CaptureMethod.AUTOMATIC,
                            PaymentMethodType.CARD,
                            NOW.plusSeconds(86_400),
                            NOW);
            case PAYMENT_CANCELLED_V1 ->
                    new PaymentCancelledV1(
                            PAYMENT,
                            PaymentStatus.CANCELLED,
                            125_000,
                            "INR",
                            CancellationReason.DUPLICATE,
                            NOW);
            case PAYMENT_EXPIRED_V1 ->
                    new PaymentExpiredV1(PAYMENT, PaymentStatus.EXPIRED, 4_500, "JPY", NOW);
            case MERCHANT_REGISTERED_V1 ->
                    new MerchantRegisteredV1(MERCHANT, MerchantStatus.ACTIVE, NOW);
            case API_KEY_CREATED_V1 -> new ApiKeyCreatedV1(API_KEY, "7QX2M9KD4HZT", NOW);
            case API_KEY_REVOKED_V1 -> new ApiKeyRevokedV1(API_KEY, "7QX2M9KD4HZT", NOW);
        };
    }

    static EventEnvelope envelope(EventType type) {
        return envelope(payload(type));
    }

    static EventEnvelope envelope(EventPayload payload) {
        boolean merchantEvent = payload.eventType().aggregateType() == AggregateType.MERCHANT;
        return EventEnvelope.builder(payload)
                .aggregateVersion(3)
                .merchantId(merchantEvent ? payload.aggregateId() : MERCHANT)
                .livemode(merchantEvent ? null : Boolean.FALSE)
                .occurredAt(NOW)
                .producer(merchantEvent ? "merchant-service" : "payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(null)
                .build();
    }
}
