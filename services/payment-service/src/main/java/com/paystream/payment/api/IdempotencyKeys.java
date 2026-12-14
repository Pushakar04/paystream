package com.paystream.payment.api;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.util.regex.Pattern;

/**
 * The {@code Idempotency-Key} header contract (blueprint §7.1): required on every mutating payment
 * call, 1-64 characters of {@code [A-Za-z0-9_-]}.
 *
 * <p><b>Phase 3: validated, not yet enforced.</b> Retries are not deduplicated until Phase 4. That
 * is safe only because nothing in Phase 3 can move money (design §2.6); Phase 4 must ship before
 * {@code confirm} does.
 */
final class IdempotencyKeys {

    static final String HEADER = "Idempotency-Key";
    private static final Pattern FORMAT = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private IdempotencyKeys() {}

    static String require(String value) {
        if (value == null || value.isEmpty()) {
            throw new PaystreamException(
                    ErrorCode.IDEMPOTENCY_KEY_MISSING,
                    "Send an Idempotency-Key header (1-64 chars of A-Z a-z 0-9 _ -).");
        }
        if (!FORMAT.matcher(value).matches()) {
            throw new PaystreamException(
                    ErrorCode.IDEMPOTENCY_KEY_INVALID,
                    "Idempotency-Key must be 1-64 chars of A-Z a-z 0-9 _ -.");
        }
        return value;
    }
}
