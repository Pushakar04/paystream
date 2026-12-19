package com.paystream.reporting;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code paystream.reporting.*} (phase-12 §5.3). */
@ConfigurationProperties("paystream.reporting")
public record ReportingProperties(Consumer consumer) {

    public ReportingProperties {
        if (consumer == null) {
            throw new IllegalStateException("paystream.reporting.consumer is missing");
        }
    }

    /** The projection consumer: one group over payment and ledger events. */
    public record Consumer(
            boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {

        public Consumer {
            if (concurrency < 1 || retryInitial == null || retryMax == null) {
                throw new IllegalStateException(
                        "paystream.reporting.consumer settings are invalid");
            }
        }
    }
}
