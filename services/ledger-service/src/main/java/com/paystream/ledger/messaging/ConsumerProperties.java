package com.paystream.ledger.messaging;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code paystream.ledger.consumer.*}. */
@ConfigurationProperties("paystream.ledger.consumer")
public record ConsumerProperties(
        boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {

    public ConsumerProperties {
        if (concurrency < 1 || retryInitial == null || retryMax == null) {
            throw new IllegalStateException("paystream.ledger.consumer settings are invalid");
        }
    }
}
