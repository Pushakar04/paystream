package com.paystream.payment.domain;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * An amount of money: a whole number of <i>minor units</i> (paise, cents, yen) and its currency.
 *
 * <p>Why not {@code double}: binary floating point can't represent 0.1 exactly, so {@code 0.1 + 0.2
 * != 0.3}, and errors compound across millions of payments. Why not {@code BigDecimal}: minor units
 * are already exact integers, and a {@code long} can't be given a scale by accident (is "125000"
 * rupees or paise?). {@link BigDecimal} appears only when formatting for humans.
 *
 * <p>Rules: never negative, never mixed currencies, never silently overflowing ({@link
 * Math#addExact} throws instead of wrapping to a negative number).
 */
public record Money(long minorUnits, Currency currency) implements Comparable<Money> {

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (minorUnits < 0) {
            throw new IllegalArgumentException("Money can't be negative: " + minorUnits);
        }
    }

    public static Money of(long minorUnits, Currency currency) {
        return new Money(minorUnits, currency);
    }

    public static Money zero(Currency currency) {
        return new Money(0, currency);
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(minorUnits, other.minorUnits), currency);
    }

    /**
     * @throws IllegalArgumentException if the result would be negative
     */
    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(minorUnits, other.minorUnits), currency);
    }

    public boolean isZero() {
        return minorUnits == 0;
    }

    public boolean isGreaterThan(Money other) {
        return compareTo(other) > 0;
    }

    @Override
    public int compareTo(Money other) {
        requireSameCurrency(other);
        return Long.compare(minorUnits, other.minorUnits);
    }

    /** For humans and logs only, e.g. {@code 1250.00 INR}; never parse this back. */
    public String format() {
        return BigDecimal.valueOf(minorUnits, currency.exponent()).toPlainString() + " " + currency;
    }

    private void requireSameCurrency(Money other) {
        if (currency != other.currency) {
            throw new IllegalArgumentException(
                    "Currency mismatch: " + currency + " vs " + other.currency);
        }
    }

    @Override
    public String toString() {
        return format();
    }
}
