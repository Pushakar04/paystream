package com.paystream.authorization.acquirer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.acquirer.resilience.*} (Phase 11 design §2.2, §2.4, P11-2..P11-6). No load data
 * yet: the values are reasoned, not measured, and Phase 15 revisits them.
 *
 * @param operations the breaker on authorize, capture, void and refund
 * @param status the breaker on inquiries: the bank's status API can fail on its own (P11-2)
 * @param inquiryBulkhead at most this many inquiries in flight per instance, so they can't take
 *     every consumer thread from the operations (P11-5); must be below the consumer concurrency
 * @param connectRetries extra tries of an operation whose connection was refused: nothing was sent,
 *     so it is safe; inquiries are never retried in the call (P11-6)
 */
@ConfigurationProperties("paystream.acquirer.resilience")
public record ResilienceProperties(
        Breaker operations, Breaker status, int inquiryBulkhead, int connectRetries) {

    public ResilienceProperties {
        if (operations == null || status == null) {
            throw new IllegalStateException(
                    "paystream.acquirer.resilience.operations and .status are required");
        }
        if (inquiryBulkhead < 1) {
            throw new IllegalStateException(
                    "paystream.acquirer.resilience.inquiry-bulkhead must be at least 1");
        }
        if (connectRetries < 0 || connectRetries > 2) {
            throw new IllegalStateException(
                    "paystream.acquirer.resilience.connect-retries must be 0..2");
        }
    }

    /**
     * One circuit breaker (count-based window).
     *
     * @param window how many of the latest calls are judged
     * @param minimumCalls no verdict before this many calls
     * @param failureRate open at this percentage of failed calls
     * @param slowCall a call at least this long is slow, even if it succeeded
     * @param slowCallRate open at this percentage of slow calls
     * @param openFor how long calls are refused before probing
     * @param halfOpenCalls probe calls let through after {@code openFor}
     */
    public record Breaker(
            int window,
            int minimumCalls,
            float failureRate,
            Duration slowCall,
            float slowCallRate,
            Duration openFor,
            int halfOpenCalls) {

        public Breaker {
            if (window < 1 || minimumCalls < 1 || minimumCalls > window || halfOpenCalls < 1) {
                throw new IllegalStateException(
                        "breaker window, minimum-calls (<= window) and half-open-calls must be"
                                + " positive");
            }
            if (failureRate <= 0 || failureRate > 100 || slowCallRate <= 0 || slowCallRate > 100) {
                throw new IllegalStateException("breaker rates are percentages in (0, 100]");
            }
            if (slowCall == null || openFor == null) {
                throw new IllegalStateException("breaker slow-call and open-for are required");
            }
        }
    }
}
