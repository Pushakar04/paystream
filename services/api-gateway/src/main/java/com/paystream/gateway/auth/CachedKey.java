package com.paystream.gateway.auth;

import java.time.Instant;

/**
 * What the gateway remembers about one API key, so most requests need no network call.
 *
 * <p>{@link Valid} holds the facts merchant-service confirmed. {@link Invalid} is a remembered
 * rejection (the "negative cache").
 */
public sealed interface CachedKey {

    record Valid(String prefix, String keyId, String merchantId, String mode, Instant expiresAt)
            implements CachedKey {

        /** A rotated key in its grace period stops at {@code expiresAt}, cache or no cache. */
        public boolean isUsable(Instant now) {
            return expiresAt == null || expiresAt.isAfter(now);
        }
    }

    record Invalid() implements CachedKey {}

    Invalid INVALID = new Invalid();
}
