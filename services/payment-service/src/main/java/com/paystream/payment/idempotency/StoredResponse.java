package com.paystream.payment.idempotency;

import java.util.Objects;
import java.util.UUID;

/**
 * What a committed request answered, kept so a retry gets the same answer (design §2.8). The body
 * is the original response, not the resource's current state.
 *
 * @param body JSON text
 */
public record StoredResponse(int status, String body, String resourceType, UUID resourceId) {

    public StoredResponse {
        if (status < 200 || status > 299) {
            // Design §2.4: only committed successes are recorded; failures roll back and re-run.
            throw new IllegalArgumentException("only 2xx responses are stored, got " + status);
        }
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(resourceType, "resourceType");
        Objects.requireNonNull(resourceId, "resourceId");
    }
}
