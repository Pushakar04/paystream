package com.paystream.payment.domain;

import java.util.Optional;

/**
 * Currencies Paystream can represent, with their ISO 4217 minor-unit exponent: how many decimal
 * places one major unit has. ₹1.00 = 100 paise (exponent 2); ¥1 has no smaller unit (exponent 0).
 *
 * <p>Our own enum instead of {@link java.util.Currency}: the JDK knows ~300 currencies, and every
 * one we "support" needs a decision about limits, acquirers and settlement. Which of these a
 * merchant may use is configuration (Phase 3 design §2.5).
 */
public enum Currency {
    INR(2),
    USD(2),
    EUR(2),
    GBP(2),
    JPY(0);

    private final int exponent;

    Currency(int exponent) {
        this.exponent = exponent;
    }

    public int exponent() {
        return exponent;
    }

    /** Exact, uppercase ISO code only: "inr" or " INR" are not currencies. */
    public static Optional<Currency> fromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        for (Currency c : values()) {
            if (c.name().equals(code)) {
                return Optional.of(c);
            }
        }
        return Optional.empty();
    }
}
