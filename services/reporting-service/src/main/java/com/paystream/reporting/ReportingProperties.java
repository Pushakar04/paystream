package com.paystream.reporting;

import com.paystream.reporting.messaging.ReportingTopics;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code paystream.reporting.*} (phase-12 §5.3). */
@ConfigurationProperties("paystream.reporting")
public record ReportingProperties(
        Consumer consumer, @DefaultValue PaymentList list, @DefaultValue Summary summary) {

    public ReportingProperties {
        if (consumer == null) {
            throw new IllegalStateException("paystream.reporting.consumer is missing");
        }
    }

    /**
     * The projection consumer: one group over payment and ledger events.
     *
     * @param groupId {@code reporting-service}; another value only for a second deployment that
     *     rebuilds from Kafka into its own database (phase-12 §2.10, F12-j). The dead-letter topics
     *     follow it ({@code <topic>.<group>.dlt})
     */
    public record Consumer(
            boolean enabled,
            int concurrency,
            Duration retryInitial,
            Duration retryMax,
            @DefaultValue(ReportingTopics.GROUP) String groupId) {

        public Consumer {
            if (concurrency < 1
                    || retryInitial == null
                    || retryMax == null
                    || groupId == null
                    || groupId.isBlank()) {
                throw new IllegalStateException(
                        "paystream.reporting.consumer settings are invalid");
            }
        }
    }

    /** {@code GET /v1/payments}: the largest page a caller may ask for. */
    public record PaymentList(@DefaultValue("100") int maxLimit) {

        public PaymentList {
            if (maxLimit < 1) {
                throw new IllegalStateException("paystream.reporting.list.max-limit must be >= 1");
            }
        }
    }

    /** {@code GET /v1/reports/summary}: the most local days one query may cover. */
    public record Summary(@DefaultValue("93") int maxDays) {

        public Summary {
            if (maxDays < 1) {
                throw new IllegalStateException(
                        "paystream.reporting.summary.max-days must be >= 1");
            }
        }
    }
}
