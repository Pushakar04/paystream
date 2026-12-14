package com.paystream.events.merchant;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code merchant.registered} v1: a merchant signed up.
 *
 * <p>No business name or email (decision P5-6): a consumer that needs them asks merchant-service. A
 * merchant exists in both modes, so the envelope's {@code livemode} is {@code null}.
 *
 * <p>Schema: {@code paystream-events/schemas/merchant.registered/v1/}.
 */
public record MerchantRegisteredV1(
        @JsonProperty(required = true) String merchantId,
        @JsonProperty(required = true) MerchantStatus status,
        @JsonProperty(required = true) Instant registeredAt)
        implements EventPayload {

    public MerchantRegisteredV1 {
        Fields.publicId(IdPrefix.MERCHANT, merchantId, "merchant_id");
        Fields.required(status, "status");
        registeredAt = Fields.millis(registeredAt, "registered_at");
    }

    @Override
    public EventType eventType() {
        return EventType.MERCHANT_REGISTERED_V1;
    }

    @Override
    public String aggregateId() {
        return merchantId;
    }
}
