package com.paystream.authorization.infrastructure;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code paystream.authorization.consumer.*}. */
@ConfigurationProperties("paystream.authorization.consumer")
public record ConsumerProperties(
        boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {

    public ConsumerProperties {
        if (concurrency < 1 || retryInitial == null || retryMax == null) {
            throw new IllegalStateException(
                    "paystream.authorization.consumer settings are invalid");
        }
    }
}
