package com.paystream.gateway.auth.revocation;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventHeaders;
import com.paystream.events.EventType;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

/**
 * Reads one record from {@code paystream.merchant.events.v1} and answers a single question: does it
 * revoke a key, and which prefix? (Phase 6, §2.7.)
 *
 * <ul>
 *   <li>The {@code event_type} header says another type: skipped without decoding (most messages on
 *       this topic are {@code merchant.registered} and {@code api_key.created}).
 *   <li>Decodes to {@code api_key.revoked}: its {@code key_prefix}.
 *   <li>A type or version this build doesn't know: skipped (tolerant reader, P5-3).
 *   <li>Doesn't decode at all: {@link PoisonEventException}.
 * </ul>
 */
public class RevocationEvents {

    private static final String REVOKED = EventType.API_KEY_REVOKED_V1.type();

    private final EventCodec codec;
    private final MeterRegistry meters;

    public RevocationEvents(EventCodec codec, MeterRegistry meters) {
        this.codec = codec;
        this.meters = meters;
    }

    /**
     * @param group the {@code group} metric tag: who is reading
     * @return the revoked key's prefix, or empty if this record is not a revocation
     * @throws PoisonEventException if the record can't be decoded
     */
    public Optional<String> revokedPrefix(ConsumerRecord<String, byte[]> record, String group) {
        Header typeHeader = record.headers().lastHeader(EventHeaders.EVENT_TYPE);
        if (typeHeader != null
                && !REVOKED.equals(new String(typeHeader.value(), StandardCharsets.UTF_8))) {
            return skipped(group, "not_for_us");
        }
        return switch (codec.decode(record.value())) {
            case DecodeResult.Decoded d when d.envelope().data() instanceof ApiKeyRevokedV1 r -> {
                meters.counter(
                                "paystream.consumer.processed",
                                "group",
                                group,
                                "event_type",
                                REVOKED)
                        .increment();
                yield Optional.of(r.keyPrefix());
            }
            case DecodeResult.Decoded d -> skipped(group, "not_for_us");
            case DecodeResult.Unknown u -> skipped(group, "unknown_type");
            case DecodeResult.Malformed m -> throw new PoisonEventException(m.reason());
        };
    }

    private Optional<String> skipped(String group, String reason) {
        meters.counter("paystream.consumer.skipped", "group", group, "reason", reason).increment();
        return Optional.empty();
    }
}
