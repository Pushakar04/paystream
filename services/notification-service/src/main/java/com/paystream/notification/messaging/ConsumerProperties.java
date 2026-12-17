package com.paystream.notification.messaging;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code paystream.webhooks.consumer.*}: the payment-events consumer. */
@ConfigurationProperties("paystream.webhooks.consumer")
public record ConsumerProperties(
        boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {

    public ConsumerProperties {
        if (concurrency < 1 || retryInitial == null || retryMax == null) {
            throw new IllegalStateException("paystream.webhooks.consumer settings are invalid");
        }
    }
}
