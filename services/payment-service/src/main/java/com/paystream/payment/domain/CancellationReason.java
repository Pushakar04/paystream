package com.paystream.payment.domain;

import java.util.Locale;
import java.util.Optional;

/** Why a merchant cancelled a payment. API value: lowercase ({@code requested_by_customer}). */
public enum CancellationReason {
    REQUESTED_BY_CUSTOMER,
    DUPLICATE,
    FRAUDULENT,
    ABANDONED;

    public static final String API_PATTERN = "requested_by_customer|duplicate|fraudulent|abandoned";

    public String apiValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<CancellationReason> fromApiValue(String value) {
        for (CancellationReason r : values()) {
            if (r.apiValue().equals(value)) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }
}
