package com.paystream.events;

import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import java.util.Optional;

/**
 * Every event type and version that exists, and where it goes.
 *
 * <p>Phase 5 defines only events whose producer behaviour already exists (decision P5-5). A new
 * event, or a new version of one, is a new constant here plus a schema, samples and a lock entry. A
 * new version never replaces the old constant while any producer still publishes it.
 */
public enum EventType {
    PAYMENT_CREATED_V1(
            "payment.created",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCreatedV1.class),
    PAYMENT_CANCELLED_V1(
            "payment.cancelled",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCancelledV1.class),
    PAYMENT_EXPIRED_V1(
            "payment.expired",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentExpiredV1.class),
    MERCHANT_REGISTERED_V1(
            "merchant.registered",
            1,
            AggregateType.MERCHANT,
            Topics.MERCHANT_EVENTS,
            MerchantRegisteredV1.class),
    API_KEY_CREATED_V1(
            "api_key.created",
            1,
            AggregateType.API_KEY,
            Topics.MERCHANT_EVENTS,
            ApiKeyCreatedV1.class),
    API_KEY_REVOKED_V1(
            "api_key.revoked",
            1,
            AggregateType.API_KEY,
            Topics.MERCHANT_EVENTS,
            ApiKeyRevokedV1.class);

    private final String type;
    private final int version;
    private final AggregateType aggregateType;
    private final TopicSpec topic;
    private final Class<? extends EventPayload> payloadClass;

    EventType(
            String type,
            int version,
            AggregateType aggregateType,
            TopicSpec topic,
            Class<? extends EventPayload> payloadClass) {
        this.type = type;
        this.version = version;
        this.aggregateType = aggregateType;
        this.topic = topic;
        this.payloadClass = payloadClass;
    }

    /** The wire name, e.g. {@code payment.created}. */
    public String type() {
        return type;
    }

    public int version() {
        return version;
    }

    public AggregateType aggregateType() {
        return aggregateType;
    }

    public TopicSpec topic() {
        return topic;
    }

    public Class<? extends EventPayload> payloadClass() {
        return payloadClass;
    }

    /** Empty means "a type or version this build doesn't know": skip it, don't fail (§2.6). */
    public static Optional<EventType> find(String type, int version) {
        for (EventType t : values()) {
            if (t.type.equals(type) && t.version == version) {
                return Optional.of(t);
            }
        }
        return Optional.empty();
    }

    @Override
    public String toString() {
        return type + ".v" + version;
    }
}
