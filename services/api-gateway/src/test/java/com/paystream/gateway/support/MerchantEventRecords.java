package com.paystream.gateway.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventHeaders;
import com.paystream.events.Topics;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.merchant.MerchantStatus;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;

/** merchant.events records as merchant-service's outbox relay publishes them (Phase 6b). */
public final class MerchantEventRecords {

    public static final String TOPIC = Topics.MERCHANT_EVENTS.name();
    private static final EventCodec CODEC = new EventCodec();

    private MerchantEventRecords() {}

    public static EventEnvelope revoked(String merchantId, String prefix) {
        return envelope(
                new ApiKeyRevokedV1(PublicIds.newId(IdPrefix.API_KEY), prefix, Instant.now()),
                2,
                merchantId,
                false);
    }

    public static EventEnvelope created(String merchantId, String prefix) {
        return envelope(
                new ApiKeyCreatedV1(PublicIds.newId(IdPrefix.API_KEY), prefix, Instant.now()),
                1,
                merchantId,
                false);
    }

    public static EventEnvelope registered(String merchantId) {
        return envelope(
                new MerchantRegisteredV1(merchantId, MerchantStatus.ACTIVE, Instant.now()),
                1,
                merchantId,
                null); // a merchant has no mode
    }

    public static byte[] encode(EventEnvelope envelope) {
        return CODEC.encode(envelope);
    }

    /** What the relay sends: key = merchant id, value = codec bytes, type/version headers. */
    public static ProducerRecord<String, byte[]> producerRecord(EventEnvelope envelope) {
        return producerRecord(envelope.merchantId(), encode(envelope), EventHeaders.of(envelope));
    }

    public static ProducerRecord<String, byte[]> producerRecord(
            String key, byte[] value, Map<String, String> headers) {
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(TOPIC, key, value);
        headers.forEach((k, v) -> record.headers().add(k, v.getBytes(StandardCharsets.UTF_8)));
        return record;
    }

    public static ConsumerRecord<String, byte[]> consumerRecord(EventEnvelope envelope) {
        return consumerRecord(encode(envelope), EventHeaders.of(envelope));
    }

    public static ConsumerRecord<String, byte[]> consumerRecord(
            byte[] value, Map<String, String> headers) {
        RecordHeaders h = new RecordHeaders();
        headers.forEach((k, v) -> h.add(k, v.getBytes(StandardCharsets.UTF_8)));
        return new ConsumerRecord<>(
                TOPIC,
                0,
                0L,
                ConsumerRecord.NO_TIMESTAMP,
                org.apache.kafka.common.record.TimestampType.NO_TIMESTAMP_TYPE,
                ConsumerRecord.NULL_SIZE,
                ConsumerRecord.NULL_SIZE,
                "mer_key",
                value,
                h,
                java.util.Optional.empty());
    }

    private static EventEnvelope envelope(
            com.paystream.events.EventPayload data,
            long version,
            String merchantId,
            Boolean livemode) {
        return EventEnvelope.builder(data)
                .aggregateVersion(version)
                .merchantId(merchantId)
                .livemode(livemode)
                .occurredAt(Instant.now())
                .producer("merchant-service")
                .build();
    }
}
