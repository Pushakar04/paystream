package com.paystream.payment.application;

import com.paystream.payment.domain.Currency;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * {@code paystream.payments.*}. Startup fails on a currency the {@link Currency} enum doesn't know,
 * or a non-positive limit: a typo in config must not silently disable a currency.
 */
@ConfigurationProperties("paystream.payments")
public record PaymentProperties(
        Map<String, CurrencyLimit> currencies,
        Duration expireAfter,
        DataSize maxRequestBody,
        Sweeper sweeper) {

    public PaymentProperties {
        if (currencies == null || currencies.isEmpty()) {
            throw new IllegalStateException("paystream.payments.currencies must list currencies");
        }
        currencies.forEach((code, limit) -> {
            if (Currency.fromCode(code).isEmpty()) {
                throw new IllegalStateException("Unknown currency in config: " + code);
            }
            if (limit == null || limit.maxAmount() <= 0) {
                throw new IllegalStateException("max-amount must be positive for " + code);
            }
        });
        currencies = Map.copyOf(currencies);
    }

    /**
     * @param maxAmount in minor units
     */
    public record CurrencyLimit(long maxAmount) {}

    public record Sweeper(
            boolean enabled, Duration interval, int batchSize, int maxBatchesPerRun) {}

    public boolean accepts(Currency currency) {
        return currencies.containsKey(currency.name());
    }

    public long maxAmount(Currency currency) {
        return currencies.get(currency.name()).maxAmount();
    }
}
