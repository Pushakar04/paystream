package com.paystream.merchant.application.events;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.merchant.MerchantStatus;
import com.paystream.merchant.domain.ApiKey;
import com.paystream.merchant.domain.Merchant;
import java.time.Instant;

/**
 * Turns merchants and API keys into their events (Phase 6 design §2.3). Plain functions.
 *
 * <p>{@code merchant_db} has no {@code @Version} columns. The lifecycles are short enough that the
 * version is the state's position, which is deterministic and only goes up:
 *
 * <ul>
 *   <li>merchant: registered = 1 (a real version column arrives with {@code merchant.suspended});
 *   <li>API key: created = 1, revoked = 2 (REVOKED is terminal).
 * </ul>
 */
public final class MerchantEvents {

    static final String PRODUCER = "merchant-service";
    static final long MERCHANT_REGISTERED_VERSION = 1;
    static final long API_KEY_CREATED_VERSION = 1;
    static final long API_KEY_REVOKED_VERSION = 2;

    private MerchantEvents() {}

    /** A merchant exists in both modes: {@code livemode} is null. */
    public static EventEnvelope registered(Merchant m, String correlationId) {
        return envelope(
                new MerchantRegisteredV1(
                        m.publicId(),
                        MerchantStatus.valueOf(m.getStatus().name()),
                        m.getCreatedAt()),
                MERCHANT_REGISTERED_VERSION,
                m.publicId(),
                null,
                m.getCreatedAt(),
                correlationId);
    }

    public static EventEnvelope apiKeyCreated(ApiKey k, String correlationId) {
        return envelope(
                new ApiKeyCreatedV1(k.publicId(), k.getKeyPrefix(), k.getCreatedAt()),
                API_KEY_CREATED_VERSION,
                merchantId(k),
                k.getMode() == ApiKeyMode.LIVE,
                k.getCreatedAt(),
                correlationId);
    }

    public static EventEnvelope apiKeyRevoked(ApiKey k, String correlationId) {
        return envelope(
                new ApiKeyRevokedV1(k.publicId(), k.getKeyPrefix(), k.getRevokedAt()),
                API_KEY_REVOKED_VERSION,
                merchantId(k),
                k.getMode() == ApiKeyMode.LIVE,
                k.getRevokedAt(),
                correlationId);
    }

    private static String merchantId(ApiKey k) {
        return PublicIds.encode(IdPrefix.MERCHANT, k.getMerchantId());
    }

    private static EventEnvelope envelope(
            EventPayload data,
            long version,
            String merchantId,
            Boolean livemode,
            Instant occurredAt,
            String correlationId) {
        return EventEnvelope.builder(data)
                .aggregateVersion(version)
                .merchantId(merchantId)
                .livemode(livemode)
                .occurredAt(occurredAt)
                .producer(PRODUCER)
                .correlationId(correlationId)
                .build();
    }
}
