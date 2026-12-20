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
 * @param neverSentBackoff Phase 11 (P11-4): the wait before each new try of a capture or refund the
 *     acquirer never received ({@code acquirer_unreachable}); the last value repeats
 * @param refundRetryFor a never-sent refund is tried again for this long after it was created, then
 *     FAILED as before (a capture is tried again while its authorization holds)
 * @param inquiryNotSent Phase 14 (P14-11): how an inquiry that authorization-service never sent is
 *     asked again; null means the defaults (5 s, 30)
 */
@ConfigurationProperties("paystream.saga")
public record SagaProperties(
        Duration overdueAfter,
        List<Duration> inquiryBackoff,
        List<Duration> voidBackoff,
        Duration authorizationValidity,
        List<Duration> neverSentBackoff,
        Duration refundRetryFor,
        InquiryNotSent inquiryNotSent,
        Scheduler scheduler,
        Consumer consumer) {

    public SagaProperties {
        if (overdueAfter == null || authorizationValidity == null || refundRetryFor == null) {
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
        if (neverSentBackoff == null || neverSentBackoff.isEmpty()) {
            throw new IllegalStateException(
                    "paystream.saga.never-sent-backoff needs at least one value");
        }
        if (inquiryNotSent == null) {
            inquiryNotSent = new InquiryNotSent(null, null);
        }
        inquiryBackoff = List.copyOf(inquiryBackoff);
        neverSentBackoff = List.copyOf(neverSentBackoff);
        voidBackoff = List.copyOf(voidBackoff);
    }

    /**
     * An inquiry refused inside authorization-service (breaker open, bulkhead full, status API
     * unreachable: reason {@code acquirer_unreachable}) never reached the bank, so it says nothing
     * about the payment. It is asked again after {@code delay} with ±50 % jitter (the refused ones
     * typically fell due together), spending no step of the backoff, at most {@code limit} times
     * per inquiry phase; past that it counts as a try, so the payment still ends STUCK.
     */
    public record InquiryNotSent(Duration delay, Integer limit) {
        public InquiryNotSent {
            delay = delay == null ? Duration.ofSeconds(5) : delay;
            limit = limit == null ? 30 : limit;
            if (delay.isNegative() || delay.isZero() || limit < 0) {
                throw new IllegalStateException(
                        "paystream.saga.inquiry-not-sent needs a positive delay and limit >= 0");
            }
        }
    }

    /**
     * @param batchSize at most this many sagas acted on per run and instance
     */
    public record Scheduler(boolean enabled, Duration interval, int batchSize) {}

    public record Consumer(
            boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {}
}
