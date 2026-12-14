package com.paystream.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import java.time.Instant;
import java.util.Objects;

/**
 * One event exactly as it travels: the Kafka record value (blueprint §9.2 + decision P5-4).
 *
 * <p>The components are the wire fields in wire order. {@code event_type}, {@code event_version},
 * {@code aggregate_type} and {@code aggregate_id} are stored as on the wire but must agree with
 * {@link #data()}; the constructor rejects an envelope where they don't, so a payment event can't
 * claim to be about a merchant.
 *
 * <p>Build one with {@link #builder(EventPayload)}, which derives those four fields from the
 * payload.
 *
 * @param aggregateVersion the aggregate's version after the change; consumers that keep state
 *     ignore an event whose version is ≤ the one they already applied
 * @param livemode {@code null} exactly when the aggregate isn't mode-specific (merchants)
 * @param correlationId the request that started the chain; {@code null} for events no request
 *     caused (the expiry sweeper)
 * @param causationId the {@code evt_} this event reacted to; {@code null} when a request caused it
 */
public record EventEnvelope(
        String eventId,
        String eventType,
        int eventVersion,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        String merchantId,
        Boolean livemode,
        Instant occurredAt,
        String producer,
        String correlationId,
        String causationId,
        EventPayload data) {

    public EventEnvelope {
        Fields.publicId(IdPrefix.EVENT, eventId, "event_id");
        Fields.required(data, "data");
        EventType type = Fields.required(data.eventType(), "data event type");
        if (!type.type().equals(eventType) || type.version() != eventVersion) {
            throw new IllegalArgumentException(
                    "event_type/event_version "
                            + eventType
                            + ".v"
                            + eventVersion
                            + " do not match data ("
                            + type
                            + ")");
        }
        if (!type.aggregateType().wireName().equals(aggregateType)) {
            throw new IllegalArgumentException(
                    "aggregate_type must be '" + type.aggregateType().wireName() + "' for " + type);
        }
        Fields.publicId(type.aggregateType().idPrefix(), aggregateId, "aggregate_id");
        if (!aggregateId.equals(data.aggregateId())) {
            throw new IllegalArgumentException("aggregate_id does not match data");
        }
        if (aggregateVersion < 0) {
            throw new IllegalArgumentException("aggregate_version must be >= 0");
        }
        Fields.publicId(IdPrefix.MERCHANT, merchantId, "merchant_id");
        if (type.aggregateType() == AggregateType.MERCHANT && !merchantId.equals(aggregateId)) {
            throw new IllegalArgumentException(
                    "merchant events: merchant_id must equal aggregate_id");
        }
        if (type.aggregateType().modeSpecific() != (livemode != null)) {
            throw new IllegalArgumentException(
                    type.aggregateType().modeSpecific()
                            ? "livemode is required for " + type
                            : "livemode must be null for " + type);
        }
        occurredAt = Fields.millis(occurredAt, "occurred_at");
        Fields.producer(producer, "producer");
        Fields.correlationId(correlationId, "correlation_id");
        Fields.nullablePublicId(IdPrefix.EVENT, causationId, "causation_id");
    }

    /** The event type and version, as the registry constant. */
    public EventType type() {
        return data.eventType();
    }

    public static Builder builder(EventPayload data) {
        return new Builder(data);
    }

    /** Fills the fields derived from the payload; the rest must be set by the producer. */
    public static final class Builder {
        private final EventPayload data;
        private String eventId = PublicIds.newId(IdPrefix.EVENT);
        private long aggregateVersion = -1;
        private String merchantId;
        private Boolean livemode;
        private Instant occurredAt;
        private String producer;
        private String correlationId;
        private String causationId;

        private Builder(EventPayload data) {
            this.data = Objects.requireNonNull(data, "data");
        }

        /** Only for tests and samples: a fixed ID instead of a new UUIDv7. */
        public Builder eventId(String eventId) {
            this.eventId = eventId;
            return this;
        }

        public Builder aggregateVersion(long aggregateVersion) {
            this.aggregateVersion = aggregateVersion;
            return this;
        }

        public Builder merchantId(String merchantId) {
            this.merchantId = merchantId;
            return this;
        }

        public Builder livemode(Boolean livemode) {
            this.livemode = livemode;
            return this;
        }

        public Builder occurredAt(Instant occurredAt) {
            this.occurredAt = occurredAt;
            return this;
        }

        public Builder producer(String producer) {
            this.producer = producer;
            return this;
        }

        public Builder correlationId(String correlationId) {
            this.correlationId = correlationId;
            return this;
        }

        public Builder causationId(String causationId) {
            this.causationId = causationId;
            return this;
        }

        public EventEnvelope build() {
            EventType type = data.eventType();
            return new EventEnvelope(
                    eventId,
                    type.type(),
                    type.version(),
                    type.aggregateType().wireName(),
                    data.aggregateId(),
                    aggregateVersion,
                    merchantId,
                    livemode,
                    occurredAt,
                    producer,
                    correlationId,
                    causationId,
                    data);
        }
    }
}
