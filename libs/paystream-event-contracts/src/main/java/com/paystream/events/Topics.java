package com.paystream.events;

import java.time.Duration;
import java.util.List;

/**
 * The topics that exist in Phase 5: only those whose producers exist (decisions P5-5, P5-8).
 *
 * <p>Partition counts are the blueprint's "portfolio" sizing (§9.1), not a measured throughput
 * figure. {@code TopicsTest} pins them, so changing one is a deliberate, reviewed act.
 */
public final class Topics {

    /**
     * All payment (and, later, refund) events, keyed by payment so one payment's events stay
     * ordered.
     */
    public static final TopicSpec PAYMENT_EVENTS =
            new TopicSpec(
                    "paystream.payment.events.v1",
                    12,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    /**
     * Merchant and API-key events, keyed by merchant. Plain deletion, <b>not</b> compaction:
     * compaction keeps only the last message per merchant, so an {@code api_key.revoked} followed
     * by an {@code api_key.created} would lose the revocation (§2.7, decision P5-7).
     */
    public static final TopicSpec MERCHANT_EVENTS =
            new TopicSpec(
                    "paystream.merchant.events.v1",
                    3,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.MERCHANT_ID);

    private Topics() {}

    public static List<TopicSpec> all() {
        return List.of(PAYMENT_EVENTS, MERCHANT_EVENTS);
    }
}
