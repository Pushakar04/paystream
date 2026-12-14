package com.paystream.payment.idempotency;

import java.util.Objects;
import java.util.UUID;

/**
 * Whose key this is (design §2.6). Per merchant, not per API key, so a retry still matches after
 * key rotation. Per mode, so a key copied from test traffic into live never replays a test payment.
 * Never global, so merchants can't collide or learn about each other's keys.
 */
public record IdempotencyScope(UUID merchantId, boolean livemode, String key) {

    public IdempotencyScope {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(key, "key");
    }
}
