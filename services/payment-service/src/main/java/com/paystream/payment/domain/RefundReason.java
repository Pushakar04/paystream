package com.paystream.payment.domain;

import java.util.Locale;
import java.util.Optional;

/** Why a merchant refunds. API value: lowercase ({@code requested_by_customer}). Optional. */
public enum RefundReason {
    REQUESTED_BY_CUSTOMER,
    DUPLICATE,
    FRAUDULENT;

    public static final String API_PATTERN = "requested_by_customer|duplicate|fraudulent";

    public String apiValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<RefundReason> fromApiValue(String value) {
        for (RefundReason r : values()) {
            if (r.apiValue().equals(value)) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }
}
