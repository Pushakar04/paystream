package com.paystream.events.merchant;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code api_key.created} v1: an API key was created (directly, or as the new key of a rotation).
 *
 * <p>{@code key_prefix} is the public lookup part of the key, not a secret: the secret and its hash
 * never leave merchant-service. Test or live mode is the envelope's {@code livemode}.
 *
 * <p>Schema: {@code paystream-events/schemas/api_key.created/v1/}.
 */
public record ApiKeyCreatedV1(
        @JsonProperty(required = true) String apiKeyId,
        @JsonProperty(required = true) String keyPrefix,
        @JsonProperty(required = true) Instant createdAt)
        implements EventPayload {

    public ApiKeyCreatedV1 {
        Fields.publicId(IdPrefix.API_KEY, apiKeyId, "api_key_id");
        Fields.keyPrefix(keyPrefix, "key_prefix");
        createdAt = Fields.millis(createdAt, "created_at");
    }

    @Override
    public EventType eventType() {
        return EventType.API_KEY_CREATED_V1;
    }

    @Override
    public String aggregateId() {
        return apiKeyId;
    }
}
