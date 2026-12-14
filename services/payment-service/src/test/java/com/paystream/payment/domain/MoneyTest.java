package com.paystream.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void minorUnitsAreExactIntegers() {
        // The classic floating-point bug this type exists to avoid:
        assertThat(0.1 + 0.2).isNotEqualTo(0.3);
        Money tenPaise = Money.of(10, Currency.INR);
        Money twentyPaise = Money.of(20, Currency.INR);
        assertThat(tenPaise.plus(twentyPaise)).isEqualTo(Money.of(30, Currency.INR));
    }

    @Test
    void exponentDependsOnTheCurrency() {
        assertThat(Money.of(125000, Currency.INR).format()).isEqualTo("1250.00 INR");
        assertThat(Money.of(1250, Currency.JPY).format()).isEqualTo("1250 JPY");
        assertThat(Money.of(5, Currency.USD).format()).isEqualTo("0.05 USD");
    }

    @Test
    void neverNegative() {
        assertThatThrownBy(() -> Money.of(-1, Currency.INR))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of(5, Currency.INR).minus(Money.of(6, Currency.INR)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Money.of(5, Currency.INR).minus(Money.of(5, Currency.INR)).isZero()).isTrue();
    }

    @Test
    void overflowThrowsInsteadOfWrapping() {
        Money max = Money.of(Long.MAX_VALUE, Currency.INR);
        assertThatThrownBy(() -> max.plus(Money.of(1, Currency.INR)))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void currenciesNeverMix() {
        Money inr = Money.of(100, Currency.INR);
        Money usd = Money.of(100, Currency.USD);
        assertThatThrownBy(() -> inr.plus(usd)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inr.compareTo(usd)).isInstanceOf(IllegalArgumentException.class);
        assertThat(inr).isNotEqualTo(usd);
    }

    @Test
    void currencyCodesAreExact() {
        assertThat(Currency.fromCode("INR")).contains(Currency.INR);
        assertThat(Currency.fromCode("inr")).isEmpty();
        assertThat(Currency.fromCode(" INR")).isEmpty();
        assertThat(Currency.fromCode("XYZ")).isEmpty();
        assertThat(Currency.fromCode(null)).isEmpty();
    }
}
