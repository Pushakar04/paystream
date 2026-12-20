package com.paystream.authorization.infrastructure;

import com.paystream.authorization.acquirer.ResilienceProperties;

/**
 * The consumer's thread budget (P11-5, P15-13). Each command thread holds its thread for the whole
 * bank call, so the number of threads is the number of bank calls in flight: capacity is about
 * {@code concurrency / call time} (Little's law; Phase 15 §12.4 measured 4 threads as too few for
 * T1). Inquiries are capped by the bulkhead so they can never take every thread from the
 * operations; this check refuses a configuration where they could.
 */
final class ThreadBudget {

    private ThreadBudget() {}

    static void check(ConsumerProperties consumer, ResilienceProperties resilience) {
        if (resilience.inquiryBulkhead() >= consumer.concurrency()) {
            throw new IllegalStateException(
                    "paystream.acquirer.resilience.inquiry-bulkhead ("
                            + resilience.inquiryBulkhead()
                            + ") must be below paystream.authorization.consumer.concurrency ("
                            + consumer.concurrency()
                            + "): otherwise inquiries can take every consumer thread (P11-5)");
        }
    }
}
