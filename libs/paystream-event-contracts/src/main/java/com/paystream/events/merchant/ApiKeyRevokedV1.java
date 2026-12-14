package com.paystream.events.merchant;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code api_key.revoked} v1: an API key stopped working (revoked, or the old key of a rotation
 * reached its expiry). The gateway evicts it from its caches by {@code key_prefix}.
 *
 * <p>Schema: {@code paystream-events/schemas/api_key.revoked/v1/}.
 */
public record ApiKeyRevokedV1(
        @JsonProperty(required = true) String apiKeyId,
        @JsonProperty(required = true) String keyPrefix,
        @JsonProperty(required = true) Instant revokedAt)
        implements EventPayload {

    public ApiKeyRevokedV1 {
        Fields.publicId(IdPrefix.API_KEY, apiKeyId, "api_key_id");
        Fields.keyPrefix(keyPrefix, "key_prefix");
        revokedAt = Fields.millis(revokedAt, "revoked_at");
    }

    @Override
    public EventType eventType() {
        return EventType.API_KEY_REVOKED_V1;
    }

    @Override
    public String aggregateId() {
        return apiKeyId;
    }
}
