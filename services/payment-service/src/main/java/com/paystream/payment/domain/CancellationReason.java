package com.paystream.payment.domain;

import java.util.Locale;
import java.util.Optional;

/**
 * Why a payment was cancelled. API value: lowercase ({@code requested_by_customer}). The first four
 * are a merchant's; {@link #CAPTURE_FAILED} is Paystream's own (an automatic capture failed, so the
 * authorization is voided: Phase 7 §2.7) and can't be sent by a merchant.
 */
public enum CancellationReason {
    REQUESTED_BY_CUSTOMER,
    DUPLICATE,
    FRAUDULENT,
    ABANDONED,
    CAPTURE_FAILED;

    public static final String API_PATTERN = "requested_by_customer|duplicate|fraudulent|abandoned";

    public String apiValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** A reason a merchant may give; never {@link #CAPTURE_FAILED}. */
    public static Optional<CancellationReason> fromApiValue(String value) {
        for (CancellationReason r : values()) {
            if (r != CAPTURE_FAILED && r.apiValue().equals(value)) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }
}
