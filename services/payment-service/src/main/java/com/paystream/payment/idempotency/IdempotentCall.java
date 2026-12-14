package com.paystream.payment.idempotency;

import java.util.Objects;

/**
 * One HTTP request as the idempotency layer sees it: the client's key, and a fingerprint of what
 * was asked. {@code method} and {@code path} are kept for support; only the fingerprint is
 * compared.
 */
public record IdempotentCall(String key, String method, String path, String fingerprint) {

    public IdempotentCall {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(fingerprint, "fingerprint");
    }
}
