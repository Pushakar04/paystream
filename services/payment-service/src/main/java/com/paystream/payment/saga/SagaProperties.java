package com.paystream.payment.saga;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.saga.*} (design §5.4).
 *
 * @param overdueAfter a command without a reply after this is overdue (alert, never resent)
 * @param inquiryBackoff the wait before each inquiry; when the last one is still unknown, STUCK
 * @param voidBackoff the wait before each void retry; the last value repeats forever (P7-6)
 * @param authorizationValidity how long an authorization holds (P7-11)
 */
@ConfigurationProperties("paystream.saga")
public record SagaProperties(
        Duration overdueAfter,
        List<Duration> inquiryBackoff,
        List<Duration> voidBackoff,
        Duration authorizationValidity,
        Scheduler scheduler,
        Consumer consumer) {

    public SagaProperties {
        if (overdueAfter == null || authorizationValidity == null) {
            throw new IllegalStateException("paystream.saga durations are required");
        }
        if (inquiryBackoff == null || inquiryBackoff.isEmpty()) {
            throw new IllegalStateException(
                    "paystream.saga.inquiry-backoff needs at least one value");
        }
        if (voidBackoff == null || voidBackoff.isEmpty()) {
            throw new IllegalStateException("paystream.saga.void-backoff needs at least one value");
        }
        if (scheduler == null || consumer == null) {
            throw new IllegalStateException("paystream.saga.scheduler and .consumer are required");
        }
        inquiryBackoff = List.copyOf(inquiryBackoff);
        voidBackoff = List.copyOf(voidBackoff);
    }

    /**
     * @param batchSize at most this many sagas acted on per run and instance
     */
    public record Scheduler(boolean enabled, Duration interval, int batchSize) {}

    public record Consumer(
            boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {}
}
